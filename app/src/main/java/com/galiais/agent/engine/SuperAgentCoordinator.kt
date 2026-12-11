package com.galiais.agent.engine

import androidx.compose.runtime.Immutable

import com.galiais.agent.newId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** 工单阶段模型（借鉴 dsh-superagent 003-execution.md：严格区分「需人介入」与「静默后台执行」）。 */
enum class TicketStage(val id: String, val label: String, val needsAttention: Boolean, val priority: Int) {
    AWAITING_ANSWER("awaiting_answer", "待审批 / 待回答", true, 0),
    AWAITING_REVIEW("awaiting_review", "待验收", true, 1),
    BLOCKED_FAILED("blocked_failed", "阻塞 / 失败", true, 2),
    WORKING("working", "后台执行中", false, 3),
    QUEUED("queued", "排队等待槽位", false, 4),
    MERGED("merged", "已合并", false, 5),
    DISCARDED("discarded", "已丢弃", false, 6);

    companion object {
        fun of(id: String?): TicketStage = entries.firstOrNull { it.id == id } ?: QUEUED
    }
}

/** 单个并行 Worker 工单（支持独立 Git Worktree 隔离、按角色路由模型、Diff 统计与一键合并/丢弃）。 */
@Immutable
data class WorkTicket(
    val id: String,
    val title: String,
    val task: String,
    val role: String = RoleRouteConfig.ROLE_WORKER,
    val engineId: String = "codex",
    val providerId: String? = null,
    val model: String? = null,
    val effort: String? = null,
    val repoCwd: String,
    val repoRoot: String = repoCwd,
    val worktreePath: String = repoCwd,
    val targetCwd: String = repoCwd,
    val branch: String? = null,
    val baseBranch: String? = null,
    val baseCommit: String? = null,
    val isolated: Boolean = false,
    val wantWorktree: Boolean = true,
    val cleanupPending: Boolean = false,
    val childConversation: ConversationKey? = null,
    val parentConversation: ConversationKey? = null,
    val stage: TicketStage = TicketStage.QUEUED,
    val summary: String = "",
    val error: String? = null,
    val diffText: String = "",
    val diffWarning: String? = null,
    val filesChanged: List<String> = emptyList(),
    val addedLines: Int = 0,
    val removedLines: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val autoReview: Boolean = false,
    val reviewStatus: String? = null,
    val reviewSummary: String? = null,
    val reviewerConversation: ConversationKey? = null,
    val reviewerRouteKey: String? = null,
    val dependsOnTicketId: String? = null,
    val pendingFollowUp: String? = null,
) {
    val active: Boolean get() = stage !in setOf(TicketStage.MERGED, TicketStage.DISCARDED)

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("task", task)
        .put("role", role)
        .put("engineId", engineId)
        .put("providerId", providerId ?: JSONObject.NULL)
        .put("model", model ?: JSONObject.NULL)
        .put("effort", effort ?: JSONObject.NULL)
        .put("repoCwd", repoCwd)
        .put("repoRoot", repoRoot)
        .put("worktreePath", worktreePath)
        .put("targetCwd", targetCwd)
        .put("branch", branch ?: JSONObject.NULL)
        .put("baseBranch", baseBranch ?: JSONObject.NULL)
        .put("baseCommit", baseCommit ?: JSONObject.NULL)
        .put("isolated", isolated)
        .put("wantWorktree", wantWorktree)
        .put("cleanupPending", cleanupPending)
        .put("childEngine", childConversation?.engine?.id ?: JSONObject.NULL)
        .put("childId", childConversation?.id ?: JSONObject.NULL)
        .put("parentEngine", parentConversation?.engine?.id ?: JSONObject.NULL)
        .put("parentId", parentConversation?.id ?: JSONObject.NULL)
        .put("stage", stage.id)
        .put("summary", summary)
        .put("error", error ?: JSONObject.NULL)
        .put("diffWarning", diffWarning ?: JSONObject.NULL)
        .put("filesChanged", JSONArray(filesChanged))
        .put("addedLines", addedLines)
        .put("removedLines", removedLines)
        .put("createdAt", createdAt)
        .put("updatedAt", updatedAt)
        .put("autoReview", autoReview)
        .put("reviewStatus", reviewStatus ?: JSONObject.NULL)
        .put("reviewSummary", reviewSummary ?: JSONObject.NULL)
        .put("reviewerEngine", reviewerConversation?.engine?.id ?: JSONObject.NULL)
        .put("reviewerId", reviewerConversation?.id ?: JSONObject.NULL)
        .put("reviewerRouteKey", reviewerRouteKey ?: JSONObject.NULL)
        .put("dependsOnTicketId", dependsOnTicketId ?: JSONObject.NULL)
        .put("pendingFollowUp", pendingFollowUp ?: JSONObject.NULL)

    companion object {
        const val REVIEW_RUNNING = "running"
        const val REVIEW_APPROVED = "approved"
        const val REVIEW_CHANGES_REQUESTED = "changes_requested"
        const val REVIEW_COMMENT = "comment"
        const val REVIEW_FAILED = "failed"

        fun fromJson(obj: JSONObject): WorkTicket {
            val childEng = obj.str("childEngine")
            val childId = obj.str("childId")
            val parentEng = obj.str("parentEngine")
            val parentId = obj.str("parentId")
            val reviewerEng = obj.str("reviewerEngine")
            val reviewerId = obj.str("reviewerId")
            val rawStage = TicketStage.of(obj.str("stage"))
            // 重启恢复时曾处于执行中的工单标记为阻塞以便人工确认续跑
            val restoredStage = if (rawStage in setOf(TicketStage.WORKING, TicketStage.QUEUED, TicketStage.AWAITING_ANSWER)) TicketStage.BLOCKED_FAILED else rawStage
            val rawReviewStatus = obj.str("reviewStatus")
            val restoredReviewStatus = if (rawReviewStatus == REVIEW_RUNNING) REVIEW_FAILED else rawReviewStatus
            return WorkTicket(
                id = obj.getString("id"),
                title = obj.optString("title", "未命名工单"),
                task = obj.optString("task"),
                role = obj.optString("role", RoleRouteConfig.ROLE_WORKER),
                engineId = obj.optString("engineId", "codex"),
                providerId = obj.str("providerId"),
                model = obj.str("model"),
                effort = obj.str("effort"),
                repoCwd = obj.optString("repoCwd", DEFAULT_WORKSPACE),
                repoRoot = obj.optString("repoRoot", obj.optString("repoCwd", DEFAULT_WORKSPACE)),
                worktreePath = obj.optString("worktreePath", obj.optString("repoCwd", DEFAULT_WORKSPACE)),
                targetCwd = obj.optString("targetCwd", obj.optString("worktreePath", DEFAULT_WORKSPACE)),
                branch = obj.str("branch"),
                baseBranch = obj.str("baseBranch"),
                baseCommit = obj.str("baseCommit"),
                isolated = obj.optBoolean("isolated"),
                wantWorktree = obj.optBoolean("wantWorktree", true),
                cleanupPending = obj.optBoolean("cleanupPending"),
                childConversation = if (childEng != null && childId != null) ConversationKey(EngineKind.of(childEng), childId) else null,
                parentConversation = if (parentEng != null && parentId != null) ConversationKey(EngineKind.of(parentEng), parentId) else null,
                stage = restoredStage,
                summary = obj.optString("summary"),
                error = obj.str("error") ?: if (restoredStage != rawStage) "运行环境已重启，可点击继续执行" else null,
                diffWarning = obj.str("diffWarning"),
                filesChanged = obj.arr("filesChanged").strings(),
                addedLines = obj.optInt("addedLines"),
                removedLines = obj.optInt("removedLines"),
                createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
                autoReview = obj.optBoolean("autoReview", false),
                reviewStatus = restoredReviewStatus,
                reviewSummary = obj.str("reviewSummary") ?: if (rawReviewStatus == REVIEW_RUNNING) "运行环境已重启，可重新发起审查" else null,
                reviewerConversation = if (reviewerEng != null && reviewerId != null) ConversationKey(EngineKind.of(reviewerEng), reviewerId) else null,
                reviewerRouteKey = obj.str("reviewerRouteKey"),
                dependsOnTicketId = obj.str("dependsOnTicketId"),
                pendingFollowUp = obj.str("pendingFollowUp"),
            )
        }
    }
}

@Immutable
data class WorkspaceGitProbe(
    val probeStatus: String = STATUS_UNKNOWN,
    val isRepo: Boolean = false,
    val hasHead: Boolean = false,
    val canIsolate: Boolean = false,
    val dirty: Boolean = false,
    val dirtyCount: Int = 0,
    val dirtyUnknown: Boolean = false,
    val branch: String = "",
    val repoRoot: String = "",
    val reason: String = "",
) {
    val isolationDefinitelyUnsupported: Boolean
        get() = probeStatus == STATUS_NOT_REPO || (probeStatus == STATUS_OK && !canIsolate)

    companion object {
        const val STATUS_OK = "ok"
        const val STATUS_NOT_REPO = "not_repo"
        const val STATUS_UNKNOWN = "unknown"
    }
}

@Immutable
data class PlannedSubtask(
    val id: String = newId().take(8),
    val title: String,
    val task: String,
    val role: String = RoleRouteConfig.ROLE_WORKER,
    val dependsOnIndex: Int? = null,
    val enabled: Boolean = true,
)

@Immutable
data class OrchestrationPlan(
    val goal: String,
    val repoCwd: String,
    val summary: String,
    val tasks: List<PlannedSubtask>,
    val plannerEngineId: String,
    val plannerConversation: ConversationKey? = null,
    val createdAt: Long = System.currentTimeMillis(),
)

@Immutable
data class PlanningUiState(
    val running: Boolean = false,
    val goal: String = "",
    val plan: OrchestrationPlan? = null,
    val error: String? = null,
)

internal fun parseOrchestrationPlan(rawReply: String, fallbackGoal: String): Pair<String, List<PlannedSubtask>> {
    val text = rawReply.trim()
    val candidates = buildList {
        Regex("```(?:json)?\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE).findAll(text).forEach { add(it.groupValues[1].trim()) }
        val firstObj = text.indexOf('{')
        val lastObj = text.lastIndexOf('}')
        if (firstObj >= 0 && lastObj > firstObj) add(text.substring(firstObj, lastObj + 1))
        val firstArr = text.indexOf('[')
        val lastArr = text.lastIndexOf(']')
        if (firstArr >= 0 && lastArr > firstArr) add(text.substring(firstArr, lastArr + 1))
    }
    for (candidate in candidates) {
        val parsed = runCatching {
            var summary = ""
            val arr: JSONArray? = if (candidate.startsWith("[")) {
                JSONArray(candidate)
            } else {
                val obj = JSONObject(candidate)
                summary = obj.cleanStr("summary") ?: obj.cleanStr("overview") ?: ""
                obj.optJSONArray("tasks") ?: obj.optJSONArray("tickets") ?: obj.optJSONArray("subtasks")
            }
            if (arr == null || arr.length() == 0) return@runCatching null
            val out = mutableListOf<PlannedSubtask>()
            for (i in 0 until minOf(arr.length(), 6)) {
                val item = arr.optJSONObject(i) ?: continue
                val task = item.cleanStr("task") ?: item.cleanStr("description") ?: item.cleanStr("prompt") ?: continue
                val title = item.cleanStr("title") ?: item.cleanStr("name") ?: task.lineSequence().first().take(32)
                val rawRole = item.cleanStr("role")?.lowercase()
                val role = when (rawRole) {
                    RoleRouteConfig.ROLE_REVIEWER, "review" -> RoleRouteConfig.ROLE_REVIEWER
                    RoleRouteConfig.ROLE_ORCHESTRATOR, "plan", "planner" -> RoleRouteConfig.ROLE_ORCHESTRATOR
                    else -> RoleRouteConfig.ROLE_WORKER
                }
                val rawDep = if (item.has("dependsOn") && !item.isNull("dependsOn")) item.optInt("dependsOn", -1)
                else if (item.has("dependsOnIndex") && !item.isNull("dependsOnIndex")) item.optInt("dependsOnIndex", -1)
                else -1
                val dep = rawDep.takeIf { it in 0 until out.size }
                out += PlannedSubtask(title = title.take(48), task = task, role = role, dependsOnIndex = dep)
            }
            if (out.isEmpty()) null else (summary.ifBlank { "已拆解为 ${out.size} 个子任务" } to out)
        }.getOrNull()
        if (parsed != null) return parsed
    }

    // 回退解析编号清单（例如 1. **标题**：说明）
    val bulletTasks = Regex("^\\s*(?:\\d+[.)、]|[-*])\\s+(.+)$", RegexOption.MULTILINE)
        .findAll(text)
        .map { it.groupValues[1].trim() }
        .filter { it.length >= 6 }
        .take(6)
        .map { line ->
            val cleaned = line.replace("**", "").trim()
            val sep = listOf("：", ":", " - ", " — ").firstNotNullOfOrNull { s ->
                val idx = cleaned.indexOf(s)
                if (idx in 2..36) idx to s.length else null
            }
            if (sep != null) {
                val t = cleaned.substring(0, sep.first).trim()
                val body = cleaned.substring(sep.first + sep.second).trim()
                PlannedSubtask(title = t.take(48), task = body.ifBlank { cleaned })
            } else {
                PlannedSubtask(title = cleaned.take(32), task = cleaned)
            }
        }
        .toList()
    if (bulletTasks.size >= 2) {
        return "已根据规划内容整理为 ${bulletTasks.size} 个子任务" to bulletTasks
    }

    val cleanGoal = fallbackGoal.trim()
    val fallbackTitle = cleanGoal.lineSequence().firstOrNull { it.isNotBlank() }?.take(36) ?: "实现任务"
    return "未能识别多任务结构，已保留为单工单执行" to listOf(
        PlannedSubtask(title = fallbackTitle, task = cleanGoal.ifBlank { text.take(400) }),
    )
}

internal fun parseReviewVerdict(rawReply: String): Pair<String, String> {
    val text = rawReply.trim()
    if (text.isEmpty()) return WorkTicket.REVIEW_COMMENT to "审查已完成，未返回详细意见。"
    val approveExact = setOf("APPROVE", "APPROVED", "PASS", "PASSED", "LGTM")
    val changesExact = setOf("CHANGES_REQUESTED", "REQUEST_CHANGES", "REJECT", "REJECTED", "DISAPPROVED", "NOT_APPROVED", "FAIL", "FAILED")
    val jsonCandidate = Regex("```(?:json)?\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
        .find(text)?.groupValues?.getOrNull(1)?.trim()
        ?: text.takeIf { it.startsWith("{") && it.endsWith("}") }
    if (jsonCandidate != null) {
        val parsed = runCatching {
            val obj = JSONObject(jsonCandidate)
            val v = obj.cleanStr("verdict")?.trim()?.uppercase()?.replace(Regex("[\\s-]+"), "_") ?: ""
            val s = obj.cleanStr("summary") ?: obj.cleanStr("comments") ?: ""
            if (v.isBlank()) null else {
                val status = when {
                    v in approveExact -> WorkTicket.REVIEW_APPROVED
                    v in changesExact -> WorkTicket.REVIEW_CHANGES_REQUESTED
                    else -> WorkTicket.REVIEW_COMMENT
                }
                status to s.ifBlank { text.take(1200) }
            }
        }.getOrNull()
        if (parsed != null) return parsed
    }

    val firstLine = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    val upperHead = firstLine.uppercase()
    val lineChangesRe = Regex("^\\s*VERDICT\\s*[:：]\\s*(?:CHANGES_REQUESTED|REQUEST_CHANGES|REJECT|REJECTED|DISAPPROVED|NOT[_\\s]+APPROVED|FAIL|FAILED)\\b", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
    val lineApproveRe = Regex("^\\s*VERDICT\\s*[:：]\\s*(?:APPROVE|APPROVED|PASS|PASSED)\\b", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
    val lineCommentRe = Regex("^\\s*VERDICT\\s*[:：]\\s*COMMENT\\b", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
    val status = when {
        Regex("^\\s*(?:VERDICT\\s*[:：]\\s*)?(?:CHANGES_REQUESTED|REQUEST_CHANGES|REJECT|REJECTED|DISAPPROVED|NOT[_\\s]+APPROVED|FAIL|FAILED)\\b").containsMatchIn(upperHead) ||
            Regex("\\b(?:NOT\\s+APPROVED|DISAPPROVED)\\b").containsMatchIn(upperHead) ||
            firstLine.contains("不通过") || firstLine.contains("未通过") ||
            firstLine.contains("建议返工") || firstLine.contains("需要修改") || firstLine.contains("存在阻塞") ->
            WorkTicket.REVIEW_CHANGES_REQUESTED
        Regex("^\\s*(?:VERDICT\\s*[:：]\\s*)?(?:APPROVE|APPROVED|PASS|PASSED)\\b").containsMatchIn(upperHead) ||
            firstLine.contains("审查通过") || firstLine.contains("结论：通过") ->
            WorkTicket.REVIEW_APPROVED
        Regex("^\\s*(?:VERDICT\\s*[:：]\\s*)?COMMENT\\b").containsMatchIn(upperHead) ->
            WorkTicket.REVIEW_COMMENT
        lineChangesRe.containsMatchIn(text) -> WorkTicket.REVIEW_CHANGES_REQUESTED
        lineApproveRe.containsMatchIn(text) -> WorkTicket.REVIEW_APPROVED
        lineCommentRe.containsMatchIn(text) -> WorkTicket.REVIEW_COMMENT
        else -> WorkTicket.REVIEW_COMMENT
    }
    val cleanedBody = text.replaceFirst(Regex("^\\s*VERDICT\\s*[:：]\\s*[A-Z_\\s]+\\n?", RegexOption.IGNORE_CASE), "").trim()
    return status to cleanedBody.ifBlank { firstLine }.take(1400)
}

fun roleDisplayName(role: String): String = when (role) {
    RoleRouteConfig.ROLE_ORCHESTRATOR -> "总控规划"
    RoleRouteConfig.ROLE_REVIEWER -> "代码审查"
    else -> "实现工匠"
}

fun reviewStatusLabel(status: String?): String = when (status) {
    WorkTicket.REVIEW_RUNNING -> "代码审查中"
    WorkTicket.REVIEW_APPROVED -> "审查通过"
    WorkTicket.REVIEW_CHANGES_REQUESTED -> "建议返工"
    WorkTicket.REVIEW_COMMENT -> "审查备注"
    WorkTicket.REVIEW_FAILED -> "审查失败"
    else -> ""
}

/**
 * Mobile Super-Agent 多工单并行编排器：
 * - 按角色路由引擎/模型（总控规划 / 实现工匠 / 代码审查）
 * - 支持多工单在独立 Git Worktree 中并行执行（并发上限由设置控制，默认 2 槽）
 * - 实时感知子会话审批/提问状态，自动置顶到首页「需要你处理」注意力收件箱
 * - 验收闭环：Diff 预览 → 一键压缩合并到主分支并清理 Worktree，或直接丢弃
 */
class SuperAgentCoordinator internal constructor(
    private val host: SuperAgentHost,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) {
    constructor(repo: ConversationRepository, runtime: RuntimeClient, settings: AppSettings) :
        this(RepositorySuperAgentHost(repo, runtime, settings))

    private val worktreePreparation = Mutex()
    private val ticketsFlow = MutableStateFlow<List<WorkTicket>>(emptyList())
    val tickets: StateFlow<List<WorkTicket>> = ticketsFlow.asStateFlow()

    private val runningJobs = mutableMapOf<String, Job>()
    private val reviewJobs = mutableMapOf<String, Job>()
    private var planningJob: Job? = null
    private var planningConversation: ConversationKey? = null
    private val pendingPrompts = mutableMapOf<String, String>()
    private val stopRequested = mutableSetOf<String>()
    private val deletedTicketIds = mutableSetOf<String>()
    private val ticketPersistence = Mutex()
    private var schedulingPaused = true
    private val busyTicketsFlow = MutableStateFlow<Set<String>>(emptySet())
    val busyTickets: StateFlow<Set<String>> = busyTicketsFlow.asStateFlow()
    private val planningFlow = MutableStateFlow(PlanningUiState())
    val planning: StateFlow<PlanningUiState> = planningFlow.asStateFlow()

    init {
        // 实时监听待处理审批/提问：若某个工单的子会话正在等用户审批，立即将其阶段切换为 AWAITING_ANSWER
        scope.launch {
            host.requests.collect { reqs ->
                val waitingKeys = reqs.mapNotNull { it.conversation }.toSet()
                val current = ticketsFlow.value
                var changed = false
                val updated = current.map { t ->
                    val child = t.childConversation
                    when {
                        child != null && child in waitingKeys && t.stage == TicketStage.WORKING -> {
                            changed = true; t.copy(stage = TicketStage.AWAITING_ANSWER, updatedAt = System.currentTimeMillis())
                        }
                        child != null && child !in waitingKeys && t.stage == TicketStage.AWAITING_ANSWER -> {
                            changed = true; t.copy(stage = TicketStage.WORKING, updatedAt = System.currentTimeMillis())
                        }
                        else -> t
                    }
                }
                if (changed) ticketsFlow.value = updated
            }
        }
        scope.launch {
            host.snapshot.collect { if (it.ready) drainQueue() }
        }
        scope.launch { host.settingsState.collect { drainQueue() } }
    }

    suspend fun loadPersisted() {
        try {
            if (!host.hubAvailable) return
            val res = host.hubRequest("tickets/list", JSONObject(), timeoutMs = 10_000)
            val list = res.arr("tickets").objects().mapNotNull { runCatching { WorkTicket.fromJson(it) }.getOrNull() }
            val knownIds = ticketsFlow.value.map { it.id }.toSet()
            ticketsFlow.value = list.filterNot { it.id in knownIds } + ticketsFlow.value
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            host.warn("读取持久化工单失败", e)
        } finally {
            schedulingPaused = false
            drainQueue()
        }
    }

    fun resetActiveJobs() {
        schedulingPaused = true
        pendingPrompts.clear()
        runningJobs.values.toList().forEach { it.cancel() }
        reviewJobs.values.toList().forEach { it.cancel() }
        reviewJobs.clear()
        planningJob?.cancel()
        planningJob = null
        planningConversation = null
        if (planningFlow.value.running) {
            planningFlow.value = planningFlow.value.copy(running = false, error = "运行环境已停止，请就绪后重试")
        }
        ticketsFlow.value.filter { it.stage == TicketStage.QUEUED }.forEach {
            upsert(it.copy(stage = TicketStage.BLOCKED_FAILED, error = "运行环境已停止，请就绪后重试", updatedAt = System.currentTimeMillis()))
        }
        ticketsFlow.value.filter { it.reviewStatus == WorkTicket.REVIEW_RUNNING }.forEach {
            upsert(it.copy(reviewStatus = WorkTicket.REVIEW_FAILED, reviewSummary = "运行环境已停止，可重新发起审查", updatedAt = System.currentTimeMillis()))
        }
    }

    private fun readOnlyCreateOptions(
        engine: EngineKind,
        route: RoleRouteConfig,
        parent: ConversationKey? = null,
    ): CreateOptions = if (engine.isCodexFamily) {
        CreateOptions(
            providerId = route.providerId,
            model = route.model,
            permissionMode = "untrusted",
            collaborationMode = "plan",
            sandboxMode = "read-only",
            parent = parent,
            allowDelegation = false,
        )
    } else {
        CreateOptions(
            providerId = route.providerId,
            model = route.model,
            permissionMode = "plan",
            parent = parent,
            allowDelegation = false,
        )
    }

    /** 探测工作目录的 Git 状态，提前告知编排面板是否支持 Worktree 隔离及主工作区是否干净。 */
    suspend fun probeWorkspace(repoCwd: String): WorkspaceGitProbe {
        if (!host.snapshot.value.ready || !host.hubAvailable) {
            return WorkspaceGitProbe(probeStatus = WorkspaceGitProbe.STATUS_UNKNOWN, reason = "运行环境未就绪")
        }
        return try {
            val res = host.hubRequest("worktree/probe", jsonOf("repoCwd" to repoCwd), timeoutMs = 10_000)
            val isRepo = res.optBoolean("isRepo")
            val status = res.cleanStr("status") ?: if (isRepo) WorkspaceGitProbe.STATUS_OK else WorkspaceGitProbe.STATUS_NOT_REPO
            WorkspaceGitProbe(
                probeStatus = status,
                isRepo = isRepo,
                hasHead = res.optBoolean("hasHead"),
                canIsolate = res.optBoolean("canIsolate"),
                dirty = res.optBoolean("dirty"),
                dirtyCount = res.optInt("dirtyCount"),
                dirtyUnknown = res.optBoolean("dirtyUnknown"),
                branch = res.cleanStr("branch") ?: "",
                repoRoot = res.cleanStr("repoRoot") ?: "",
                reason = res.cleanStr("reason") ?: "",
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            WorkspaceGitProbe(
                probeStatus = WorkspaceGitProbe.STATUS_UNKNOWN,
                reason = e.message ?: "目录检测失败，派发时将重新校验",
            )
        }
    }

    /** 由「总控规划」角色 Agent 分析目标并自动拆解为可并行/串行执行的子工单草稿。 */
    fun planGoal(goal: String, repoCwd: String) {
        val cleanGoal = goal.trim()
        if (cleanGoal.isEmpty()) {
            planningFlow.value = planningFlow.value.copy(error = "请先输入编排目标")
            return
        }
        if (!host.snapshot.value.ready) {
            planningFlow.value = planningFlow.value.copy(error = "请先启动运行环境，再开始总控规划")
            return
        }
        val st = host.settingsState.value
        val route = st.roleRoutes[RoleRouteConfig.ROLE_ORCHESTRATOR]
            ?: st.roleRoutes[RoleRouteConfig.ROLE_WORKER]
            ?: RoleRouteConfig(engineId = "codex")
        val engine = EngineKind.of(route.engineId)
        if (engine.isClaudeFamily && repoCwd !in st.trustedProjects) {
            planningFlow.value = planningFlow.value.copy(error = "请先确认信任此项目，再使用 Claude 总控规划")
            return
        }
        planningJob?.cancel()
        planningFlow.value = PlanningUiState(running = true, goal = cleanGoal)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var shouldAutoReview = false
            try {
                val conv = host.create(
                    engine = engine,
                    cwd = repoCwd,
                    options = readOnlyCreateOptions(engine, route),
                )
                planningConversation = conv
                host.title(conv, "[总控规划] ${cleanGoal.take(28)}")
                route.effort?.let { eff -> runCatching { host.setEffort(conv, eff) } }
                val reply = host.runTask(conv, buildOrchestratorPlanPrompt(cleanGoal, repoCwd))
                val (summary, tasks) = parseOrchestrationPlan(reply, cleanGoal)
                planningFlow.value = PlanningUiState(
                    running = false,
                    goal = cleanGoal,
                    plan = OrchestrationPlan(
                        goal = cleanGoal,
                        repoCwd = repoCwd,
                        summary = summary,
                        tasks = tasks,
                        plannerEngineId = route.engineId,
                        plannerConversation = conv,
                    ),
                )
                host.notify("总控已拆解 ${tasks.size} 个子任务，请确认派发")
            } catch (cancel: CancellationException) {
                if (planningJob === coroutineContext[Job] && planningFlow.value.running) {
                    planningFlow.value = planningFlow.value.copy(running = false, error = "已取消总控规划")
                }
                throw cancel
            } catch (e: Exception) {
                val msg = e.message ?: "总控规划失败"
                if (planningJob === coroutineContext[Job]) {
                    planningFlow.value = planningFlow.value.copy(running = false, error = msg)
                }
                host.notify("总控规划失败：$msg")
            } finally {
                if (planningJob === coroutineContext[Job]) {
                    planningJob = null
                    planningConversation = null
                }
            }
        }
        planningJob = job
        job.start()
    }

    fun cancelPlanning() {
        val conv = planningConversation
        val job = planningJob
        planningJob = null
        planningConversation = null
        if (conv != null) {
            scope.launch { runCatching { host.interrupt(conv) } }
        }
        job?.cancel()
        if (planningFlow.value.running) {
            planningFlow.value = planningFlow.value.copy(running = false, error = "已取消总控规划")
        }
    }

    fun clearPlan() {
        if (!planningFlow.value.running) {
            planningFlow.value = PlanningUiState()
        }
    }

    /** 将总控拆解的子任务按依赖关系批量派发为独立工单。 */
    fun dispatchPlannedBatch(
        repoCwd: String,
        tasks: List<PlannedSubtask>,
        isolatedWorktree: Boolean = true,
        autoReview: Boolean = false,
        parentConversation: ConversationKey? = null,
    ): List<WorkTicket> {
        planningFlow.value.plan?.let { activePlan ->
            val normPlan = activePlan.repoCwd.trim().trimEnd('/').ifEmpty { "/" }
            val normTarget = repoCwd.trim().trimEnd('/').ifEmpty { "/" }
            require(normPlan == normTarget) {
                "当前工作目录与总控规划目录不一致，请切回规划目录或重新规划"
            }
        }
        // 派发前严格校验依赖完整性，禁止静默丢弃被取消勾选的前置依赖
        tasks.forEachIndexed { index, subtask ->
            if (!subtask.enabled || subtask.task.isBlank()) return@forEachIndexed
            val depIdx = subtask.dependsOnIndex ?: return@forEachIndexed
            val depTask = tasks.getOrNull(depIdx)
            require(depIdx in 0 until index && depTask != null && depTask.enabled && depTask.task.isNotBlank()) {
                "子任务「${subtask.title}」依赖的前置任务未启用，请一并勾选或重新规划"
            }
        }
        val activeIdxMap = mutableMapOf<Int, String>()
        val created = mutableListOf<WorkTicket>()
        tasks.forEachIndexed { index, subtask ->
            if (!subtask.enabled || subtask.task.isBlank()) return@forEachIndexed
            val depTicketId = subtask.dependsOnIndex?.let {
                activeIdxMap[it] ?: error("前置依赖工单尚未创建")
            }
            val ticket = dispatchTicket(
                title = subtask.title,
                task = subtask.task,
                repoCwd = repoCwd,
                role = subtask.role,
                isolatedWorktree = isolatedWorktree,
                parentConversation = parentConversation,
                autoReview = autoReview,
                dependsOnTicketId = depTicketId,
            )
            activeIdxMap[index] = ticket.id
            created += ticket
        }
        if (created.isNotEmpty()) clearPlan()
        return created
    }

    private fun buildOrchestratorPlanPrompt(goal: String, repoCwd: String): String = buildString {
        appendLine("你是 Solbraid Super-Agent 的「总控规划」架构师，当前工作目录：`$repoCwd`。")
        appendLine("请只读分析项目结构，将用户目标拆解为 1~5 个边界清晰、尽量可并行执行且减少文件冲突的子工单。切勿直接修改代码文件。")
        appendLine("请只输出一个 JSON 代码块，结构严格如下：")
        appendLine("```json")
        appendLine("""{"summary":"一句话总体方案","tasks":[{"title":"简短标题","task":"明确改动范围、目标与验证方式","role":"worker","dependsOn":null}]}""")
        appendLine("```")
        appendLine("说明：role 可选 worker 或 reviewer；若某任务依赖前面某项完成，dependsOn 填该项在 tasks 中的 0 起始下标，否则填 null。")
        appendLine()
        appendLine("用户目标：")
        append(goal)
    }

    /** 派发单个工单（自动按角色路由模型、进入队列并在有空槽时启动独立 Worktree 执行）。 */
    fun dispatchTicket(
        title: String,
        task: String,
        repoCwd: String,
        role: String = RoleRouteConfig.ROLE_WORKER,
        engineOverride: EngineKind? = null,
        isolatedWorktree: Boolean = true,
        parentConversation: ConversationKey? = null,
        autoReview: Boolean = false,
        dependsOnTicketId: String? = null,
    ): WorkTicket {
        require(task.isNotBlank()) { "请输入工单任务" }
        require(repoCwd.isNotBlank()) { "请选择工单目录" }
        val st = host.settingsState.value
        val route = st.roleRoutes[role] ?: RoleRouteConfig(engineId = "codex")
        val engineId = engineOverride?.id ?: route.engineId
        val shortId = newId().take(8)
        val cleanTitle = title.trim().ifBlank { task.lineSequence().firstOrNull { it.isNotBlank() }?.take(36) ?: "工单 #$shortId" }
        val ticket = WorkTicket(
            id = shortId,
            title = cleanTitle,
            task = task.trim(),
            role = role,
            engineId = engineId,
            providerId = if (engineOverride != null && engineOverride.id != route.engineId) null else route.providerId,
            model = if (engineOverride != null && engineOverride.id != route.engineId) null else route.model,
            effort = if (engineOverride != null && engineOverride.id != route.engineId) null else route.effort,
            repoCwd = repoCwd,
            wantWorktree = isolatedWorktree,
            parentConversation = parentConversation,
            stage = TicketStage.QUEUED,
            autoReview = autoReview,
            dependsOnTicketId = dependsOnTicketId?.takeIf { it.isNotBlank() },
        )
        upsert(ticket)
        host.notify("已创建工单：${ticket.title}")
        drainQueue()
        return ticket
    }

    /** 一次批量派发多个并行工单（各自在独立 Git Worktree 中运行，受最大并发槽位约束）。 */
    fun dispatchBatch(
        repoCwd: String,
        specs: List<Triple<String, String, String>>,
        isolatedWorktree: Boolean = true,
        autoReview: Boolean = false,
    ): List<WorkTicket> {
        val created = specs.filter { it.second.isNotBlank() }.map { (title, task, role) ->
            dispatchTicket(
                title = title,
                task = task,
                repoCwd = repoCwd,
                role = role,
                isolatedWorktree = isolatedWorktree,
                autoReview = autoReview,
            )
        }
        return created
    }

    private fun drainQueue() {
        if (schedulingPaused || !host.snapshot.value.ready) return
        val byId = ticketsFlow.value.associateBy { it.id }
        // 若前置依赖工单已被丢弃或记录缺失，及时提醒并阻塞下游工单，绝不静默跳过依赖
        ticketsFlow.value
            .filter { it.stage == TicketStage.QUEUED && it.dependsOnTicketId != null }
            .forEach { t ->
                val dep = byId[t.dependsOnTicketId]
                if (dep == null) {
                    upsert(t.copy(stage = TicketStage.BLOCKED_FAILED, error = "前置依赖工单记录不存在，请确认后重试", updatedAt = System.currentTimeMillis()))
                } else if (dep.stage == TicketStage.DISCARDED) {
                    upsert(t.copy(stage = TicketStage.BLOCKED_FAILED, error = "前置工单「${dep.title}」已丢弃，请确认后重试", updatedAt = System.currentTimeMillis()))
                }
            }
        val maxSlots = host.settingsState.value.maxParallelWorkers.coerceIn(1, 3)
        val activeCount = runningJobs.size
        val freeSlots = (maxSlots - activeCount).coerceAtLeast(0)
        if (freeSlots == 0) return
        val freshById = ticketsFlow.value.associateBy { it.id }
        val queued = ticketsFlow.value.filter { t ->
            if (t.stage != TicketStage.QUEUED || t.id in runningJobs || t.id in busyTicketsFlow.value) return@filter false
            val depId = t.dependsOnTicketId ?: return@filter true
            val dep = freshById[depId] ?: return@filter false
            // 隔离工单会从主仓库 HEAD 切出独立 Worktree，必须等前置工单真正 MERGED 到主分支后才能释放；
            // 非隔离工单直接在原目录串行，前置进入待验收或已合并均可释放。
            if (t.wantWorktree) dep.stage == TicketStage.MERGED
            else dep.stage == TicketStage.AWAITING_REVIEW || dep.stage == TicketStage.MERGED
        }.sortedBy { it.createdAt }.take(freeSlots)
        for (ticket in queued) {
            launchWorker(ticket, pendingPrompts.remove(ticket.id) ?: ticket.pendingFollowUp)
        }
    }

    private fun launchWorker(initial: WorkTicket, followUp: String? = null) {
        if (initial.id in runningJobs || ticketsFlow.value.firstOrNull { it.id == initial.id }?.stage != TicketStage.QUEUED) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var shouldAutoReview = false
            try {
                var current = initial.copy(stage = TicketStage.WORKING, error = null, updatedAt = System.currentTimeMillis())
                upsert(current)

                val engine = EngineKind.of(current.engineId)
                if (engine.isClaudeFamily) {
                    check(current.repoCwd in host.settingsState.value.trustedProjects) { "请先确认信任此项目，再执行 Claude 工单" }
                }

                if (current.wantWorktree && !current.isolated) {
                    check(current.childConversation == null) { "该旧工单未隔离，请检查原目录后重新派发" }
                    check(host.hubAvailable) { "Agent 服务未就绪，无法创建隔离工单" }
                    worktreePreparation.withLock {
                        checkWorkerMayRun(current.id)
                        withContext(NonCancellable) {
                            val wt = host.hubRequest("worktree/prepare", jsonOf("repoCwd" to current.repoCwd, "ticketId" to current.id), timeoutMs = 100_000)
                            check(wt.optBoolean("isolated")) { wt.str("warning") ?: "未能创建隔离目录，工单已停止" }
                            fun requiredPath(name: String): String = checkNotNull(wt.str(name)?.takeIf { it.isNotBlank() }) { "隔离结果缺少 $name，工单已停止" }
                            current = current.copy(
                                isolated = true,
                                repoRoot = requiredPath("repoRoot"),
                                worktreePath = requiredPath("worktreePath"),
                                targetCwd = requiredPath("targetCwd"),
                                branch = requiredPath("branch"),
                                baseBranch = requiredPath("baseBranch"),
                                baseCommit = requiredPath("baseCommit"),
                                updatedAt = System.currentTimeMillis(),
                            )
                            upsert(current)
                        }
                    }
                }
                checkWorkerMayRun(current.id)

                // 2. 创建或复用 Worker 独立会话
                if (engine.isClaudeFamily) {
                    check(current.repoCwd in host.settingsState.value.trustedProjects) { "此项目的信任已撤销，工单已停止" }
                    if (current.isolated) host.trust(current.targetCwd)
                }
                val childKey = current.childConversation ?: run {
                    val created = host.create(
                        engine = engine,
                        cwd = current.targetCwd,
                        options = CreateOptions(
                            providerId = current.providerId,
                            model = current.model,
                            parent = current.parentConversation,
                            allowDelegation = false,
                        ),
                    )
                    host.title(created, "[${roleDisplayName(current.role)}] ${current.title}")
                    current = current.copy(childConversation = created, updatedAt = System.currentTimeMillis())
                    upsert(current)
                    created
                }
                current.effort?.let { eff -> host.setEffort(childKey, eff) }
                checkWorkerMayRun(current.id)

                // 3. 发送工单指令并等待本轮执行完成
                val prompt = followUp ?: current.pendingFollowUp ?: buildWorkerPrompt(current)
                val reply = host.runTask(childKey, prompt)
                checkWorkerMayRun(current.id)

                // 4. 采集 Worktree 增量 Diff 与增删统计，转入「待验收」
                val diffInfo = captureDiff(current)
                checkWorkerMayRun(current.id)
                val summary = reply.trim().lineSequence().firstOrNull { it.isNotBlank() }?.take(160)
                    ?: if (diffInfo.files.isNotEmpty()) "已完成，修改了 ${diffInfo.files.size} 个文件" else "已完成，请查看工单详情"
                current = current.copy(
                    stage = TicketStage.AWAITING_REVIEW,
                    summary = summary,
                    error = null,
                    pendingFollowUp = null,
                    diffText = diffInfo.diff,
                    diffWarning = diffInfo.warning,
                    filesChanged = diffInfo.files,
                    addedLines = diffInfo.added,
                    removedLines = diffInfo.removed,
                    updatedAt = System.currentTimeMillis(),
                )
                upsert(current)
                host.notify("工单待验收：${current.title}")
                shouldAutoReview = current.autoReview && current.role != RoleRouteConfig.ROLE_REVIEWER
            } catch (cancel: CancellationException) {
                val cur = ticketsFlow.value.firstOrNull { it.id == initial.id }
                if (cur != null && cur.stage in setOf(TicketStage.WORKING, TicketStage.AWAITING_ANSWER)) {
                    upsert(cur.copy(stage = TicketStage.BLOCKED_FAILED, error = "已取消执行", updatedAt = System.currentTimeMillis()))
                }
                throw cancel
            } catch (e: Exception) {
                val cur = ticketsFlow.value.firstOrNull { it.id == initial.id } ?: initial
                upsert(cur.copy(stage = TicketStage.BLOCKED_FAILED, error = e.message ?: "工单执行失败", updatedAt = System.currentTimeMillis()))
                host.notify("工单阻塞：${cur.title}")
            } finally {
                if (runningJobs[initial.id] === coroutineContext[Job]) {
                    runningJobs.remove(initial.id)
                    stopRequested.remove(initial.id)
                }
                drainQueue()
                if (shouldAutoReview) launchReviewJob(initial.id)
            }
        }
        runningJobs[initial.id] = job
        job.start()
    }

    private fun checkWorkerMayRun(ticketId: String) {
        if (ticketId in stopRequested || schedulingPaused || !host.snapshot.value.ready) throw CancellationException("工单已停止")
    }

    private fun buildWorkerPrompt(ticket: WorkTicket): String = buildString {
        appendLine("你正在作为 Solbraid「${roleDisplayName(ticket.role)}」执行独立工单：${ticket.title}")
        if (ticket.isolated && ticket.branch != null) {
            appendLine("你运行在隔离的 Git Worktree 分支 `${ticket.branch}` 中，可放心完成修改与验证，但不要自行切换主分支或推送远程。")
        }
        val dep = ticket.dependsOnTicketId?.let { id -> ticketsFlow.value.firstOrNull { it.id == id } }
        if (dep != null) {
            appendLine("前置依赖工单「${dep.title}」已完成（阶段：${dep.stage.label}）。")
            if (dep.summary.isNotBlank()) appendLine("前置工单摘要：${dep.summary}")
            if (dep.filesChanged.isNotEmpty()) appendLine("前置涉及文件：${dep.filesChanged.take(12).joinToString("、")}")
        }
        appendLine("请直接聚焦任务完成改动与必要验证，完成后给出简洁的结果摘要（改了什么、验证了什么、是否存在未解决阻塞）。")
        appendLine()
        append(ticket.task)
    }

    @Immutable
    private data class DiffSnapshot(val diff: String, val files: List<String>, val added: Int, val removed: Int, val warning: String?)

    private suspend fun captureDiff(ticket: WorkTicket): DiffSnapshot {
        return try {
            check(host.hubAvailable) { "运行环境未连接" }
            val res = host.hubRequest(if (ticket.isolated) "worktree/diff" else "workspace/diff", jsonOf("worktreePath" to ticket.worktreePath, "cwd" to ticket.targetCwd, "baseCommit" to ticket.baseCommit), timeoutMs = 25_000)
            DiffSnapshot(
                diff = res.optString("diff"),
                files = res.arr("files").strings(),
                added = res.optInt("added"),
                removed = res.optInt("removed"),
                warning = res.str("warning"),
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            DiffSnapshot(ticket.diffText, ticket.filesChanged, ticket.addedLines, ticket.removedLines,
                "变更读取失败：${error.message ?: error.javaClass.simpleName}。请在工作区核对后再合并。")
        }
    }

    suspend fun refreshTicketDiff(ticketId: String): WorkTicket? {
        val cur = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: return null
        val diffInfo = captureDiff(cur)
        val latest = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: return null
        if (ticketId in busyTicketsFlow.value || latest.stage != cur.stage) return latest
        val next = latest.copy(
            diffText = diffInfo.diff,
            diffWarning = diffInfo.warning,
            filesChanged = diffInfo.files,
            addedLines = diffInfo.added,
            removedLines = diffInfo.removed,
            updatedAt = System.currentTimeMillis(),
        )
        upsert(next)
        return next
    }

    private suspend fun ticketOperation(
        ticketId: String,
        label: String,
        action: suspend (WorkTicket) -> Pair<Boolean, String>,
    ): Pair<Boolean, String> = scope.async {
        val cur = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: return@async false to "工单不存在"
        if (ticketId in busyTicketsFlow.value) return@async false to "工单正在处理，请稍后重试"
        busyTicketsFlow.value += ticketId
        try {
            action(cur)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            val message = "${label}失败：${e.message ?: "未知错误"}"
            ticketsFlow.value.firstOrNull { it.id == ticketId }?.let {
                upsert(it.copy(error = message, updatedAt = System.currentTimeMillis()))
            }
            host.notify(message)
            false to message
        } finally {
            busyTicketsFlow.value -= ticketId
            drainQueue()
        }
    }.await()

    suspend fun mergeTicket(ticketId: String, squash: Boolean = true): Pair<Boolean, String> =
        ticketOperation(ticketId, "合并") { cur ->
            check(cur.stage == TicketStage.AWAITING_REVIEW) { "工单尚未完成，不能合并" }
            check(cur.reviewStatus != WorkTicket.REVIEW_RUNNING && cur.id !in reviewJobs) { "正在执行交叉代码审查，请等待完成或先停止" }
            check(cur.id !in runningJobs && cur.childConversation?.let { host.state(it)?.running } != true) { "工单会话仍在执行，请先停止" }
            if (!cur.isolated) {
                check(!cur.wantWorktree) { "该工单未完成隔离，不能标记为合并成功" }
                upsert(cur.copy(stage = TicketStage.MERGED, error = null, updatedAt = System.currentTimeMillis()))
                host.notify("已标记工单完成：${cur.title}")
                return@ticketOperation true to "该工单直接在当前目录完成，已归档"
            }
            check(host.snapshot.value.ready && host.hubAvailable) { "运行环境未就绪" }
            val res = try {
                host.hubRequest(
                    "worktree/merge",
                    jsonOf(
                        "repoRoot" to cur.repoRoot,
                        "worktreePath" to cur.worktreePath,
                        "branch" to cur.branch,
                        "baseBranch" to cur.baseBranch,
                        "baseCommit" to cur.baseCommit,
                        "squash" to squash,
                        "commitMessage" to "Solbraid(${cur.id}): ${cur.title}",
                    ),
                    timeoutMs = 240_000,
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                throw IllegalStateException("请检查主工作区与工单分支后重试，操作结果尚未确认。${e.message ?: ""}", e)
            }
            val ok = res.optBoolean("ok")
            val msg = res.optString("message", if (ok) "合并成功" else "合并失败")
            if (ok) {
                if (cur.isolated && cur.targetCwd != cur.repoCwd) host.untrust(cur.targetCwd)
                val cleanupPending = res.optBoolean("cleanupPending")
                upsert(cur.copy(stage = TicketStage.MERGED, cleanupPending = cleanupPending, error = if (cleanupPending) msg else null, updatedAt = System.currentTimeMillis()))
                host.notify(if (cleanupPending) msg else "已合并工单：${cur.title}")
            } else {
                val conflicts = res.arr("conflicts").strings()
                val detail = if (conflicts.isNotEmpty()) "$msg（冲突文件：${conflicts.joinToString("、")}）" else msg
                upsert(cur.copy(error = detail, updatedAt = System.currentTimeMillis()))
                host.notify(detail)
            }
            ok to msg
        }

    private suspend fun discardWorktree(ticket: WorkTicket) {
        if (!ticket.isolated) return
        check(host.snapshot.value.ready && host.hubAvailable) { "请先启动运行环境，再清理隔离目录" }
        val res = host.hubRequest(
            "worktree/discard",
            jsonOf("repoRoot" to ticket.repoRoot, "worktreePath" to ticket.worktreePath, "branch" to ticket.branch),
            timeoutMs = 120_000,
        )
        check(res.optBoolean("ok")) { res.str("message") ?: "隔离目录清理失败，已保留工单记录" }
    }

    suspend fun discardTicket(ticketId: String): Pair<Boolean, String> = ticketOperation(ticketId, "丢弃") {
        stopWorker(ticketId)
        val cur = ticketsFlow.value.first { it.id == ticketId }
        discardWorktree(cur)
        if (cur.isolated && cur.targetCwd != cur.repoCwd) host.untrust(cur.targetCwd)
        upsert(cur.copy(stage = TicketStage.DISCARDED, cleanupPending = false, error = null, updatedAt = System.currentTimeMillis()))
        host.notify("已丢弃工单：${cur.title}")
        true to "已丢弃工单"
    }

    fun retryTicket(ticketId: String, followUp: String? = null) {
        val cur = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: return
        if (cur.id in runningJobs || cur.id in busyTicketsFlow.value || cur.stage != TicketStage.BLOCKED_FAILED) return
        if (cur.childConversation?.let { host.state(it)?.running } == true) {
            host.notify("工单会话仍在执行，请先停止后重试")
            return
        }
        if (!host.snapshot.value.ready) {
            host.notify("请先启动运行环境，再重试工单")
            return
        }
        val nextFollowUp = followUp ?: cur.pendingFollowUp
        if (nextFollowUp != null) pendingPrompts[ticketId] = nextFollowUp else pendingPrompts.remove(ticketId)
        upsert(cur.copy(stage = TicketStage.QUEUED, error = null, pendingFollowUp = nextFollowUp, updatedAt = System.currentTimeMillis()))
        drainQueue()
    }

    /** 在待验收或失败工单的原 Worktree 与原会话中追加修改指令，形成「审查 → 返工 → 验收」闭环。 */
    fun reviseTicket(ticketId: String, feedback: String): Pair<Boolean, String> {
        val clean = feedback.trim()
        if (clean.isEmpty()) return false to "请输入返工要求"
        val cur = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: return false to "工单不存在"
        if (cur.stage !in setOf(TicketStage.AWAITING_REVIEW, TicketStage.BLOCKED_FAILED)) {
            return false to "当前工单状态不支持发起返工"
        }
        if (cur.id in runningJobs || cur.id in busyTicketsFlow.value || cur.reviewStatus == WorkTicket.REVIEW_RUNNING) {
            return false to "工单正在处理中，请稍后重试"
        }
        if (cur.childConversation?.let { host.state(it)?.running } == true) {
            return false to "工单会话仍在执行，请先停止"
        }
        if (!host.snapshot.value.ready) {
            return false to "请先启动运行环境，再发起返工"
        }
        val prompt = buildString {
            appendLine("请基于你在当前工单中的既有改动继续修改并重新验证，不要回退无关改动。")
            appendLine("本次返工要求：")
            appendLine(clean)
            appendLine()
            append("完成后请简要总结本次修复了什么以及验证结果。")
        }
        pendingPrompts[ticketId] = prompt
        upsert(
            cur.copy(
                stage = TicketStage.QUEUED,
                error = null,
                reviewStatus = null,
                reviewSummary = null,
                pendingFollowUp = prompt,
                updatedAt = System.currentTimeMillis(),
            ),
        )
        host.notify("已安排工单返工：${cur.title}")
        drainQueue()
        return true to "已重新派发工单返工"
    }

    /** 启动「代码审查」角色 Agent 对待验收工单的真实 Diff 执行交叉审查。 */
    fun launchReviewJob(ticketId: String): Job? {
        val cur = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: return null
        if (cur.stage != TicketStage.AWAITING_REVIEW || ticketId in reviewJobs || ticketId in busyTicketsFlow.value) return null
        if (!host.snapshot.value.ready) return null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            runReviewInternal(ticketId)
        }
        reviewJobs[ticketId] = job
        job.start()
        return job
    }

    suspend fun reviewTicket(ticketId: String): Pair<Boolean, String> {
        val cur = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: return false to "工单不存在"
        if (cur.stage != TicketStage.AWAITING_REVIEW) return false to "仅待验收工单可发起代码审查"
        if (ticketId in reviewJobs || cur.reviewStatus == WorkTicket.REVIEW_RUNNING) return false to "正在审查中，请稍候"
        if (!host.snapshot.value.ready) return false to "请先启动运行环境，再发起代码审查"
        val result = scope.async(start = CoroutineStart.LAZY) {
            runReviewInternal(ticketId)
        }
        reviewJobs[ticketId] = result
        result.start()
        return result.await()
    }

    private suspend fun runReviewInternal(ticketId: String): Pair<Boolean, String> {
        val initial = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: return false to "工单不存在"
        try {
            val st = host.settingsState.value
            val route = st.roleRoutes[RoleRouteConfig.ROLE_REVIEWER] ?: RoleRouteConfig(engineId = "codex")
            val engine = EngineKind.of(route.engineId)
            val desiredRouteKey = "${route.engineId}|${route.providerId.orEmpty()}|${route.model.orEmpty()}"
            if (engine.isClaudeFamily) {
                check(initial.repoCwd in st.trustedProjects) { "请先确认信任此项目，再使用 Claude 代码审查" }
                if (initial.isolated) host.trust(initial.targetCwd)
            }
            var ticket = initial
            if (ticket.diffText.isBlank()) {
                ticket = refreshTicketDiff(ticketId) ?: ticket
            }
            upsert(ticket.copy(reviewStatus = WorkTicket.REVIEW_RUNNING, reviewSummary = "正在由 ${engine.label} 执行代码审查…", updatedAt = System.currentTimeMillis()))
            val reusableReviewer = ticket.reviewerConversation?.takeIf { existing ->
                existing.engine.id == route.engineId &&
                    (ticket.reviewerRouteKey == null || ticket.reviewerRouteKey == desiredRouteKey)
            }
            val reviewerKey = reusableReviewer ?: run {
                val created = host.create(
                    engine = engine,
                    cwd = ticket.targetCwd,
                    options = readOnlyCreateOptions(engine, route, ticket.parentConversation),
                )
                host.title(created, "[代码审查] ${ticket.title}")
                ticketsFlow.value.firstOrNull { it.id == ticketId }?.let {
                    upsert(it.copy(reviewerConversation = created, reviewerRouteKey = desiredRouteKey, updatedAt = System.currentTimeMillis()))
                }
                created
            }
            route.effort?.let { eff -> runCatching { host.setEffort(reviewerKey, eff) } }
            val reply = host.runTask(reviewerKey, buildReviewerPrompt(ticket))
            val (verdict, summary) = parseReviewVerdict(reply)
            val latest = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: return true to summary
            if (latest.stage == TicketStage.AWAITING_REVIEW) {
                upsert(
                    latest.copy(
                        reviewStatus = verdict,
                        reviewSummary = summary,
                        reviewerConversation = reviewerKey,
                        reviewerRouteKey = desiredRouteKey,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
                val notice = when (verdict) {
                    WorkTicket.REVIEW_APPROVED -> "审查通过：${latest.title}"
                    WorkTicket.REVIEW_CHANGES_REQUESTED -> "审查建议返工：${latest.title}"
                    else -> "审查完成：${latest.title}"
                }
                host.notify(notice)
            }
            return true to summary
        } catch (cancel: CancellationException) {
            ticketsFlow.value.firstOrNull { it.id == ticketId }?.let { cur ->
                if (cur.reviewStatus == WorkTicket.REVIEW_RUNNING) {
                    upsert(cur.copy(reviewStatus = WorkTicket.REVIEW_FAILED, reviewSummary = "已取消代码审查", updatedAt = System.currentTimeMillis()))
                }
            }
            throw cancel
        } catch (e: Exception) {
            val msg = e.message ?: "代码审查失败"
            ticketsFlow.value.firstOrNull { it.id == ticketId }?.let { cur ->
                upsert(cur.copy(reviewStatus = WorkTicket.REVIEW_FAILED, reviewSummary = msg, updatedAt = System.currentTimeMillis()))
            }
            host.notify("代码审查失败：$msg")
            return false to msg
        } finally {
            if (reviewJobs[ticketId] === kotlin.coroutines.coroutineContext[Job]) {
                reviewJobs.remove(ticketId)
            }
        }
    }

    private fun buildReviewerPrompt(ticket: WorkTicket): String = buildString {
        appendLine("你是 Solbraid Super-Agent 的「代码审查」工程师，请对以下工单改动进行严格但务实的交叉审查，切勿修改工作区文件。")
        appendLine("工单标题：${ticket.title}")
        appendLine("原始任务：${ticket.task}")
        if (ticket.summary.isNotBlank()) appendLine("实现摘要：${ticket.summary}")
        if (ticket.filesChanged.isNotEmpty()) {
            appendLine("改动文件（+${ticket.addedLines} / -${ticket.removedLines}）：${ticket.filesChanged.joinToString("、")}")
        }
        ticket.diffWarning?.takeIf { it.isNotBlank() }?.let { appendLine("变更采集提示：$it") }
        val diff = ticket.diffText.trim()
        if (diff.isNotEmpty()) {
            appendLine()
            appendLine("Git Diff：")
            appendLine("```diff")
            appendLine(diff.take(24_000))
            if (diff.length > 24_000) appendLine("... (diff 已截断，共 ${diff.length} 字符，必要时可在当前目录只读查看对应文件)")
            appendLine("```")
        } else {
            appendLine("当前未采集到 Diff 文本，请在工作目录 `${ticket.targetCwd}` 中只读检查改动并核对是否完成任务目标。")
        }
        appendLine()
        appendLine("请按以下格式输出审查结论：")
        appendLine("第一行固定输出：VERDICT: APPROVE 或 VERDICT: CHANGES_REQUESTED 或 VERDICT: COMMENT")
        appendLine("随后分条列出核心结论、潜在缺陷、边界遗漏或返工建议（尽量简明直接）。")
    }

    /** 批量清理已合并或已丢弃的完结工单记录。 */
    suspend fun clearFinishedTickets(): Pair<Int, Int> {
        val finished = ticketsFlow.value.filter { !it.active }
        var removed = 0
        var failed = 0
        for (ticket in finished) {
            val (ok, _) = removeTicket(ticket.id)
            if (ok) removed++ else failed++
        }
        if (removed > 0) host.notify("已清理 $removed 条已完结工单")
        return removed to failed
    }

    private suspend fun stopWorker(ticketId: String) {
        pendingPrompts.remove(ticketId)
        stopRequested += ticketId
        reviewJobs.remove(ticketId)?.let { rJob ->
            ticketsFlow.value.firstOrNull { it.id == ticketId }?.reviewerConversation?.let { rKey ->
                runCatching { host.interrupt(rKey) }
            }
            rJob.cancel()
        }
        try {
            val stopped = withTimeoutOrNull(110_000) {
                val job = runningJobs[ticketId]
                val waitStart = System.currentTimeMillis()
                // 若子会话已运行则先中断并等待确认；若仍处于前置准备阶段或子会话未在运行则短等后直接取消协程，避免卡死 110 秒。
                while (job?.isActive == true) {
                    val child = ticketsFlow.value.firstOrNull { it.id == ticketId }?.childConversation
                    if (child != null && host.state(child)?.running == true) {
                        interruptAndWait(child)
                        job.cancelAndJoin()
                    } else if (System.currentTimeMillis() - waitStart >= 1_500) {
                        job.cancelAndJoin()
                    } else {
                        delay(100)
                    }
                }
                val cur = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: return@withTimeoutOrNull true
                cur.childConversation?.let { child ->
                    val state = host.state(child)
                    // 重启后未打开或已删除的子会话不会处于运行态，允许直接继续丢弃/清除，避免变成不可删除的僵尸工单
                    if (state != null && state.loaded && state.running) {
                        interruptAndWait(child)
                    } else if (state?.running == true) {
                        runCatching { host.interrupt(child) }
                    }
                }
                if (cur.stage in setOf(TicketStage.WORKING, TicketStage.QUEUED, TicketStage.AWAITING_ANSWER)) {
                    upsert(cur.copy(stage = TicketStage.BLOCKED_FAILED, error = "已由用户中断", updatedAt = System.currentTimeMillis()))
                }
                true
            }
            check(stopped == true) { "尚未确认工单停止，已保留目录，请检查会话后重试" }
        } finally {
            if (ticketId !in runningJobs) stopRequested.remove(ticketId)
        }
    }

    private suspend fun interruptAndWait(child: ConversationKey) {
        check(host.snapshot.value.ready) { "运行环境已断开，无法确认工单停止" }
        host.interrupt(child)
        val stopped = withTimeoutOrNull(15_000) {
            host.conversations.first { states -> states[child]?.let { it.loaded && !it.running } == true }
        }
        check(stopped != null && host.snapshot.value.ready) { "尚未收到工单停止结果，已保留目录" }
    }

    suspend fun cancelTicket(ticketId: String): Pair<Boolean, String> = ticketOperation(ticketId, "中断") {
        stopWorker(ticketId)
        true to "已停止工单"
    }

    suspend fun removeTicket(ticketId: String): Pair<Boolean, String> = ticketOperation(ticketId, "清除记录") { cur ->
        check(host.snapshot.value.ready && host.hubAvailable) { "请先启动运行环境，再清除工单记录" }
        val waitingDependents = ticketsFlow.value.filter { it.id != ticketId && it.stage == TicketStage.QUEUED && it.dependsOnTicketId == ticketId }
        if (waitingDependents.isNotEmpty() && cur.stage != TicketStage.MERGED) {
            error("仍有 ${waitingDependents.size} 条排队中的下游工单依赖此工单，请先合并或处理下游工单")
        }
        if (cur.active || cur.cleanupPending) {
            stopWorker(ticketId)
            val latest = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: cur
            discardWorktree(latest)
            if (latest.isolated && latest.targetCwd != latest.repoCwd) host.untrust(latest.targetCwd)
        }
        // 前置工单已合并后清理记录时，解除已满足的下游依赖引用，避免后续误判依赖缺失
        if (cur.stage == TicketStage.MERGED && waitingDependents.isNotEmpty()) {
            waitingDependents.forEach { depChild ->
                upsert(depChild.copy(dependsOnTicketId = null, updatedAt = System.currentTimeMillis()))
            }
        }
        ticketPersistence.withLock {
            host.hubRequest("tickets/delete", jsonOf("ticketId" to ticketId), timeoutMs = 10_000)
            deletedTicketIds += ticketId
        }
        ticketsFlow.value = ticketsFlow.value.filterNot { it.id == ticketId }
        true to "已清除工单记录"
    }

    private fun upsert(ticket: WorkTicket) {
        if (ticket.id in deletedTicketIds) return
        val next = (ticketsFlow.value.filterNot { it.id == ticket.id } + ticket)
            .sortedWith(compareBy<WorkTicket> { it.stage.priority }.thenByDescending { it.updatedAt })
        ticketsFlow.value = next
        if (host.hubAvailable) {
            scope.launch {
                try {
                    ticketPersistence.withLock {
                        if (ticket.id in deletedTicketIds) return@withLock
                        host.hubRequest("tickets/save", jsonOf("ticket" to ticket.toJson()), timeoutMs = 10_000)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (e: Exception) {
                    host.warn("保存工单状态失败", e)
                    host.notify("工单状态保存失败：${e.message ?: "请检查运行环境"}")
                }
            }
        }
    }
}
