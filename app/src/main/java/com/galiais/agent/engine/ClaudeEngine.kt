package com.galiais.agent.engine

import com.galiais.agent.newId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

const val DELEGATE_TO_CODEX = "delegate_to_codex"

/** 官方 Claude Agent SDK（经 Linux 环境内 claude-host.mjs）适配器。 */
class ClaudeEngine(
    private val repo: ConversationRepository,
    override val kind: EngineKind = EngineKind.CLAUDE,
) : EngineAdapter {
    private val runtime get() = repo.runtime
    private val settings get() = repo.settings
    /** 已在 claude-host 中打开（有活动 SDK 查询）的会话。 */
    private val connected = mutableSetOf<String>()
    private val newSessions = mutableSetOf<String>()
    /** 仅存在于本机内存、尚未向 claude-host 落盘过任何消息的全新懒初始化会话（首次发送可跳过 session/hasTranscript 探测）。 */
    private val brandNewLocalSessions = mutableSetOf<String>()
    private val awaitingFirstResult = mutableSetOf<String>()
    private val modelCatalogs = mutableMapOf<String?, List<ModelOption>>()
    /** 每个会话当前流式输出的 API 消息 id，用于把 stream_event 与最终 assistant 消息对齐。 */
    private val streaming = mutableMapOf<String, String>()
    private val pendingSubmits = mutableMapOf<ConversationKey, PendingSubmit>()
    private val turnWaiters = mutableMapOf<String, CompletableDeferred<String>>()
    private val dialogRequests = mutableSetOf<String>()
    private val commandStartedAt = mutableMapOf<String, Long>()
    private val sessionCumulativeTokens = mutableMapOf<String, Long>()
    private val msgStartedAt = mutableMapOf<String, Long>()
    private val msgFirstTokenAt = mutableMapOf<String, Long>()
    private val msgLastTokenAt = mutableMapOf<String, Long>()
    /** 按单条 API message.id 暂存其精确流式耗时（durMs, ttftMs, genMs），供 assistant 逐请求入账使用。 */
    private val msgTimingById = mutableMapOf<String, Triple<Long, Long, Long>>()
    /** 记录本轮已逐条入账的 assistant message.id，避免同一消息多次下发或 result 汇总重复记账。 */
    private val turnBilledMsgIds = mutableMapOf<String, MutableSet<String>>()
    private val turnTtftSum = mutableMapOf<String, Long>()
    private val turnTtftCount = mutableMapOf<String, Int>()
    private val turnGenMsSum = mutableMapOf<String, Long>()
    private val claudeTasks = mutableMapOf<String, ClaudePlanTracker>()
    private val latestPlanFile = mutableMapOf<String, Pair<String, String>>()
    private val committedAssistantMsgIds = mutableMapOf<String, MutableSet<String>>()
    /** 追踪每个流式 API 消息里通过 content_block_start(tool_use) 提前插入的未确认工具卡（apiMsgId -> blockIdx -> toolUseId）。 */
    private val streamToolIdsByBlock = mutableMapOf<String, MutableMap<String, MutableMap<Int, String>>>()
    /** 追踪本轮已开始流式传输但尚未收到正式 assistant 落盘确认的 API 消息 ID（防止 message_stop 清空 streaming 后漏回滚）。 */
    private val uncommittedStreamMsgIds = mutableMapOf<String, MutableSet<String>>()
    /** 追踪 SDK 消息 uuid 对应的主时间线条目 ID，供原生 supersedes / retracted_message_uuids / tombstone 精准撤回。 */
    private val claudeUuidToItemIds = mutableMapOf<String, LinkedHashMap<String, MutableSet<String>>>()
    private val networkRetryCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val networkRetryJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private val userInterruptedSessions = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** 按会话记录每个 task_id 最新处理过的字典序 run_id，忽略恢复期迟到旧帧。 */
    private val lastRunIdByTask = mutableMapOf<String, MutableMap<String, String>>()
    /** 按会话记录每个 task_id 是否真正运行在后台（区分 Claude 2.1.336 前景 local_bash 的 task_started/task_notification）。 */
    private val taskBackgroundedById = mutableMapOf<String, MutableMap<String, Boolean>>()
    /** 按会话记录每个 task_id 对应的 tool_use_id，用于 task_updated / task_notification 同步收敛原始 CommandRun/ToolCall 状态。 */
    private val taskToolUseIdByTask = mutableMapOf<String, MutableMap<String, String>>()
    /** 按会话记录 Agent/Task 的 tool_use_id -> 真实 Claude subagent agentId（来自 tool_use_result / task 事件）。 */
    private val subagentIdByToolUse = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentHashMap<String, String>>()

    private fun recordSubagentLink(sessionId: String, toolUseId: String?, agentId: String?) {
        val tid = toolUseId?.trim().orEmpty()
        val aid = agentId?.trim().orEmpty()
        if (tid.isNotBlank() && aid.isNotBlank() && aid != tid) {
            subagentIdByToolUse.getOrPut(sessionId) { java.util.concurrent.ConcurrentHashMap() }[tid] = aid
        }
    }

    private fun extractClaudeToolUseResultAgentId(message: JSONObject): String? {
        val tur = message.optJSONObject("tool_use_result") ?: return null
        return listOf("agentId", "agent_id", "subagentId", "subagent_id")
            .firstNotNullOfOrNull { tur.str(it)?.takeIf(String::isNotBlank) }
    }

    fun resolvedSubagentId(key: ConversationKey, toolUseId: String?): String? {
        val tid = toolUseId?.trim().orEmpty()
        if (tid.isBlank()) return null
        return subagentIdByToolUse[key.id]?.get(tid)
    }
    /** 按会话记录已入账的累计 total_cost_usd，避免兜底路径将跨轮累计费用重复记账。 */
    private val lastBilledCumulativeCostUsd = mutableMapOf<String, Double>()
    /** 记录单 MCP 服务器权限覆写（conversationId/"*" -> serverName -> mode），重开面板不丢失选中态。 */
    private val mcpPermissionOverrides = java.util.concurrent.ConcurrentHashMap<String, MutableMap<String, String?>>()

    fun mcpPermissionOverride(serverName: String, key: ConversationKey? = null): String? {
        val k = key?.id ?: "*"
        return mcpPermissionOverrides[k]?.get(serverName) ?: mcpPermissionOverrides["*"]?.get(serverName)
    }

    private fun isSessionApiKeyPayg(key: ConversationKey): Boolean {
        val src = repo.state(key)?.claudeApiKeySource?.trim()?.lowercase()
        if (!src.isNullOrBlank()) {
            return src in setOf("anthropic_api_key", "apikeyhelper", "/login managed key")
        }
        return settings.state.value.hasClaudeKey && !settings.state.value.hasClaudeOauthToken
    }

    private fun key(sessionId: String) = ConversationKey(kind, sessionId)
    private suspend fun call(method: String, params: JSONObject? = null) = runtime.requestObject(kind, method, params)

    override suspend fun list(): List<ConversationSummary> = listSessions(includeArchived = false)

    suspend fun listArchived(): List<ConversationSummary> = listSessions(includeArchived = true).filter { it.archived }

    private fun sessionTitle(info: JSONObject): String? =
        info.str("customTitle")?.takeIf(String::isNotBlank)
            ?: info.str("summary")?.takeIf(String::isNotBlank)
            ?: info.str("firstPrompt")?.lineSequence()?.firstOrNull(String::isNotBlank)?.trim()?.take(80)

    private fun refreshTitle(key: ConversationKey) {
        val previous = repo.state(key)?.summary ?: return
        repo.scope.launch {
            try {
                val info = call("session/info", jsonOf("sessionId" to key.id, "cwd" to previous.cwd)).obj("info") ?: return@launch
                val title = sessionTitle(info) ?: return@launch
                if (repo.state(key)?.summary?.title == previous.title)
                    repo.update(key) { it.copy(summary = it.summary.copy(title = title,
                        preview = info.str("firstPrompt")?.takeIf(String::isNotBlank) ?: it.summary.preview)) }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (e: Exception) { android.util.Log.w("GALIAIS", "读取 Claude Code 会话标题失败", e) }
        }
    }

    private suspend fun listSessions(includeArchived: Boolean): List<ConversationSummary> {
        val summaries = linkedMapOf<ConversationKey, ConversationSummary>()
        var offset = 0
        while (true) {
            val resp = call("session/list", jsonOf("limit" to 100, "offset" to offset))
            if (offset == 0 && resp.has("activeSessions")) {
                val activeList = resp.arr("activeSessions").objects()
                val activeIds = mutableSetOf<String>()
                val busyIds = mutableSetOf<String>()
                for (a in activeList) {
                    val sid = a.str("sessionId") ?: continue
                    activeIds += sid
                    if (a.optBoolean("busy", false)) busyIds += sid
                }
                connected.clear()
                connected += activeIds
                for (sid in busyIds) {
                    val k = key(sid)
                    if (repo.state(k) != null) repo.update(k) { it.copy(running = true) }
                }
            }
            val page = resp.arr("sessions").objects()
            for (info in page) {
                val archived = info.optBoolean("archived", false)
                if (!includeArchived && archived) continue
                val item = ConversationSummary(
                    key = key(info.getString("sessionId")),
                    title = sessionTitle(info) ?: "未命名会话",
                    preview = info.optString("firstPrompt"),
                    cwd = info.str("cwd"),
                    updatedAt = normalizeTime(info.optLong("lastModified")),
                    archived = archived,
                    tag = info.str("tag"),
                    gitBranch = info.str("gitBranch"),
                )
                summaries[item.key] = item
            }
            if (page.size < 100) return summaries.values.toList()
            offset += page.size
        }
    }

    private data class ClaudeHistory(
        val page: ConversationHistoryPage,
        val plan: List<PlanStep>,
        val explanation: String?,
        val planFile: Pair<String, String>?,
        val model: String?,
        val permissionMode: String?,
        val usage: TokenUsage?,
        val taskTracker: ClaudePlanTracker,
    )

    override suspend fun load(key: ConversationKey) {
        val before = repo.state(key)
        refreshTitle(key)
        val history = readHistoryPage(key, null)
        val savedProvider = settings.claudeSessionProvider(key.id)
        val selectedOptions = settings.conversationOptions(key)
        val current = repo.state(key)
        val livePlan = current?.plan !== before?.plan
        if (!livePlan) {
            history.taskTracker.inheritPending(claudeTasks[key.id])
            claudeTasks[key.id] = history.taskTracker
            if (history.planFile != null) latestPlanFile[key.id] = history.planFile else latestPlanFile.remove(key.id)
        }
        repo.update(key, restoringHistory = true) { base ->
            val updated = base.copy(
                items = base.mergeHistoryItems(before, history.page.items),
                historyCursor = history.page.nextCursor,
                plan = if (livePlan) base.plan else history.plan,
                planExplanation = if (livePlan) base.planExplanation else history.explanation,
                loaded = true, running = base.running && key.id in connected,
                providerId = savedProvider,
                model = if (base.model != before?.model) base.model else history.model ?: base.model,
                permissionMode = if (base.permissionMode != before?.permissionMode) base.permissionMode else history.permissionMode ?: base.permissionMode,
                tokenUsage = if (base.tokenUsage !== before?.tokenUsage) base.tokenUsage else history.usage ?: base.tokenUsage,
            )
            selectedOptions?.applyTo(updated) ?: updated
        }
        repo.scope.launch {
            runCatching {
                val cur = repo.state(key)
                val restored = repo.hub.querySessionTelemetry("claude", key.id, cur?.model, savedProvider)
                if (restored != null) {
                    repo.update(key) { st ->
                        if (st.tokenUsage == null) st.copy(tokenUsage = restored) else st
                    }
                }
            }
        }
    }

    override suspend fun loadEarlier(key: ConversationKey, cursor: String) = readHistoryPage(key, cursor).page

    private suspend fun readHistoryPage(key: ConversationKey, cursor: String?): ClaudeHistory {
        val current = repo.state(key)
        val response = runtime.historyRequest(key, current?.summary?.cwd, cursor)
        val defaultPermMode = settings.state.value.claudePermissionMode
        val initModel = current?.model
        val initPermMode = current?.permissionMode
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            val prior = response.arr("priorState").objects()
            val messages = response.getJSONArray("messages").objects()
            val retractedUuids = collectClaudeRetractedMessageUuids(messages)
            val items = ArrayList<TimelineItem>(messages.size)
            val idToIdx = HashMap<String, Int>(messages.size * 2)
            var showItem = false
            fun upsertLocal(item: TimelineItem) {
                if (!showItem) return
                val prevIdx = idToIdx[item.id]
                if (prevIdx != null) items[prevIdx] = item.preserveToolDetails(items[prevIdx], preserveStatus = true)
                else {
                    idToIdx[item.id] = items.size
                    items.add(item)
                }
            }
            val historyTaskTools = mutableMapOf<String, String>()
            val tasks = ClaudePlanTracker()
            var planExplanation: String? = null
            var localLatestPlan: Pair<String, String>? = null
            var curModel = initModel
            var curPermMode = initPermMode
            var curTokenUsage: TokenUsage? = null

            for ((index, message) in (prior + messages).withIndex()) {
                showItem = index >= prior.size
                val isSubagentMsg = !message.isNull("parent_tool_use_id") && message.has("parent_tool_use_id")
                if (isSubagentMsg) continue
                val msgUuid = message.str("uuid")
                if (showItem && !msgUuid.isNullOrBlank() && msgUuid in retractedUuids) continue
                when (message.optString("type")) {
                    "system" -> when (message.optString("subtype")) {
                        "init" -> {
                            message.str("model")?.let { curModel = it }
                            message.str("permissionMode")?.takeIf { it in CLAUDE_PERMISSION_MODES }?.let { curPermMode = it }
                        }
                        "status" -> {
                            message.str("permissionMode")?.takeIf { it in CLAUDE_PERMISSION_MODES }?.let { curPermMode = it }
                        }
                        "task_started", "task_progress", "task_updated", "task_notification" -> {
                            val taskId = message.str("task_id") ?: message.str("taskId") ?: message.str("id") ?: continue
                            val patch = message.optJSONObject("patch")
                            val toolId = (message.str("tool_use_id") ?: patch?.str("tool_use_id"))
                                ?.also { historyTaskTools[taskId] = it } ?: historyTaskTools[taskId] ?: continue
                            val idx = idToIdx[toolId] ?: continue
                            val status = claudeTaskStatus(patch?.str("status") ?: message.str("status"))
                            if (message.str("subtype") == "task_notification" || status == ItemStatus.DECLINED) {
                                items[idx] = items[idx].settleClaudeTask(status, message.claudeExitCode(), null)
                            }
                        }
                        "compact_boundary" -> {
                            val meta = message.optJSONObject("compact_metadata")
                            val triggerLabel = if (meta?.optString("trigger") == "auto") "上下文已自动压缩" else "上下文已压缩"
                            val pre = meta?.optLong("pre_tokens", 0L) ?: 0L
                            val post = meta?.optLong("post_tokens", 0L) ?: 0L
                            fun fmtK(n: Long) = if (n >= 1000L) "%.1fk".format(n / 1000.0) else n.toString()
                            val label = when {
                                pre > 0L && post > 0L -> "$triggerLabel（${fmtK(pre)} → ${fmtK(post)} tokens）"
                                pre > 0L -> "$triggerLabel（压缩前 ${fmtK(pre)} tokens）"
                                else -> triggerLabel
                            }
                            upsertLocal(TimelineItem.Notice(message.optString("uuid", newId()), label))
                            if (post > 0L) {
                                curTokenUsage = TokenUsage(
                                    totalTokens = post,
                                    inputTokens = post,
                                    cachedInputTokens = 0L,
                                    outputTokens = 0L,
                                    contextWindow = curTokenUsage?.contextWindow ?: inferModelContextWindow(curModel),
                                    sessionTotalTokens = curTokenUsage?.sessionTotalTokens,
                                )
                            }
                        }
                    }
                    "assistant" -> {
                        val body = message.optJSONObject("message") ?: continue
                        body.optJSONObject("usage")?.let { u ->
                            val inputTok = u.optLong("input_tokens")
                            val cacheRead = u.optLong("cache_read_input_tokens")
                            val cacheWrite = u.optLong("cache_creation_input_tokens")
                            val outTok = u.optLong("output_tokens")
                            val totalIn = inputTok + cacheRead + cacheWrite
                            if (totalIn + outTok > 0L) {
                                curTokenUsage = TokenUsage(
                                    totalTokens = totalIn + outTok,
                                    inputTokens = totalIn,
                                    cachedInputTokens = cacheRead,
                                    cacheWriteTokens = cacheWrite,
                                    outputTokens = outTok,
                                    contextWindow = curTokenUsage?.contextWindow ?: inferModelContextWindow(curModel),
                                    sessionTotalTokens = curTokenUsage?.sessionTotalTokens,
                                )
                            }
                        }
                        val messageId = body.optString("id", message.optString("uuid"))
                        val isApiErr = isClaudeApiErrorMessage(message)
                        body.arr("content").objects().forEachIndexed { index, block ->
                            val id = "$messageId:$index"
                            when (block.optString("type")) {
                                "text" -> {
                                    val txt = block.optString("text")
                                    if (isApiErr) {
                                        if (txt.isNotBlank()) upsertLocal(TimelineItem.Notice(id, txt, error = true))
                                    } else {
                                        upsertLocal(TimelineItem.AgentMessage(id, txt))
                                    }
                                }
                                "thinking" -> block.str("thinking")?.takeIf { it.isNotBlank() }?.let { thinkingText ->
                                    upsertLocal(TimelineItem.Reasoning(id = id, text = thinkingText, streaming = false))
                                }
                                "tool_use" -> {
                                    val tName = block.optString("name")
                                    val tInput = block.optJSONObject("input")
                                    val toolUseId = block.optString("id")
                                    when {
                                        tName in CLAUDE_PLAN_TOOLS && tInput != null -> {
                                            tasks.toolUse(toolUseId, tName, tInput)
                                        }
                                        tName == "EnterPlanMode" -> curPermMode = "plan"
                                        tName == "ExitPlanMode" -> {
                                            val planMd = tInput?.str("plan") ?: localLatestPlan?.second
                                            val planPath = tInput?.str("planFilePath") ?: localLatestPlan?.first
                                            if (!planMd.isNullOrBlank()) {
                                                upsertLocal(TimelineItem.Plan(
                                                    id = "claude-plan-${toolUseId.ifBlank { id }}",
                                                    text = planMd,
                                                    title = extractPlanTitle(planMd, planPath),
                                                    filePath = planPath,
                                                    status = ItemStatus.COMPLETED,
                                                ))
                                            }
                                            curPermMode = defaultPermMode
                                        }
                                        tName in setOf("Write", "Edit") && tInput != null -> {
                                            val path = tInput.str("file_path") ?: tInput.str("path")
                                            if (!path.isNullOrBlank() && isClaudePlanFile(path)) {
                                                val updatedContent = tInput.str("content") ?: run {
                                                    val oldStr = tInput.str("old_string")
                                                    val newStr = tInput.str("new_string")
                                                    val prev = localLatestPlan?.takeIf { it.first == path }?.second
                                                    when {
                                                        prev != null && oldStr != null && newStr != null ->
                                                            if (tInput.optBoolean("replace_all", false)) prev.replace(oldStr, newStr) else prev.replaceFirst(oldStr, newStr)
                                                        !newStr.isNullOrBlank() && prev == null -> newStr
                                                        else -> null
                                                    }
                                                }
                                                if (!updatedContent.isNullOrBlank()) {
                                                    localLatestPlan = path to updatedContent
                                                    upsertLocal(TimelineItem.Plan(
                                                        id = "claude-plan-file-${path.hashCode()}",
                                                        text = updatedContent,
                                                        title = extractPlanTitle(updatedContent, path),
                                                        filePath = path,
                                                        status = ItemStatus.COMPLETED,
                                                        requestFeedback = false,
                                                        artifactType = "implementation_plan",
                                                    ))
                                                }
                                            }
                                        }
                                    }
                                    if (tName == "mcp__galiais__$DELEGATE_TO_CODEX" || tName == "mcp__galiais__delegate_to_agent" || tName == "mcp__galiais__delegate_start") {
                                        val targetId = tInput?.str("agent_id")?.takeIf { it.isNotBlank() } ?: "codex"
                                        upsertLocal(TimelineItem.Delegation(
                                            id = toolUseId,
                                            target = EngineKind.of(targetId),
                                            task = tInput?.optString("task") ?: "",
                                            child = null,
                                            result = null,
                                            status = ItemStatus.COMPLETED,
                                            description = tInput?.str("description"),
                                            model = tInput?.str("model"),
                                            effort = tInput?.str("effort"),
                                            resumed = !tInput?.str("resume_session_id").isNullOrBlank(),
                                        ))
                                    } else if (tName !in CLAUDE_PLAN_TOOLS) {
                                        upsertLocal(toolItem(block, live = false))
                                    }
                                }
                            }
                        }
                    }
                    "user" -> {
                        val body = message.optJSONObject("message") ?: continue
                        val content = body.opt("content")
                        val resultAgentId = extractClaudeToolUseResultAgentId(message)
                        claudeUserMessage(message)?.takeUnless { isSyntheticNetworkContinuationPrompt(it.text) }
                            ?.let { upsertLocal(repo.restoreHistoryMessage(key, it)) }
                        val blocks = (content as? JSONArray)?.objects() ?: continue
                        for (result in blocks.filter { it.optString("type") == "tool_result" }) {
                            val output = blockText(result.opt("content"))
                            val status = if (result.optBoolean("is_error")) ItemStatus.FAILED else ItemStatus.COMPLETED
                            val toolUseId = result.optString("tool_use_id")
                            if (resultAgentId != null) recordSubagentLink(key.id, toolUseId, resultAgentId)
                            if (tasks.toolResult(toolUseId, output, result.optBoolean("is_error"))) {
                                planExplanation = if (tasks.steps.isEmpty()) null else "Claude Code 任务清单"
                            }
                            val existingIdx = idToIdx[toolUseId] ?: continue
                            val existing = items[existingIdx]
                            items[existingIdx] = when (existing) {
                                is TimelineItem.CommandRun -> existing.copy(output = output.takeLast(200_000), status = existing.status.afterClaudeResult(status), exitCode = result.str("exit_code")?.toIntOrNull() ?: existing.exitCode)
                                is TimelineItem.FileEdit -> existing.copy(status = status)
                                is TimelineItem.ToolCall -> existing.copy(result = output.take(20_000), status = existing.status.afterClaudeResult(status))
                                is TimelineItem.Delegation -> existing.copy(result = output.take(20_000), status = status)
                                else -> existing
                            }
                        }
                    }
                    "result" -> {
                        val resUsage = message.optJSONObject("usage")
                        val modelUsageObj = message.optJSONObject("modelUsage")
                        var reportedWindow: Long? = null
                        if (modelUsageObj != null) {
                            val keys = modelUsageObj.keys()
                            while (keys.hasNext()) {
                                val entry = modelUsageObj.optJSONObject(keys.next()) ?: continue
                                val cw = entry.optLong("contextWindow", 0L)
                                if (cw > 0L) reportedWindow = if (reportedWindow == null) cw else maxOf(reportedWindow, cw)
                            }
                        }
                        val turnIn = resUsage?.let { it.optLong("input_tokens") + it.optLong("cache_read_input_tokens") + it.optLong("cache_creation_input_tokens") } ?: 0L
                        val turnOut = resUsage?.optLong("output_tokens") ?: 0L
                        val turnSum = turnIn + turnOut
                        if (reportedWindow != null || turnSum > 0L) {
                            val win = reportedWindow ?: curTokenUsage?.contextWindow ?: inferModelContextWindow(curModel)
                            curTokenUsage = curTokenUsage?.copy(contextWindow = win) ?: if (turnSum > 0L) {
                                TokenUsage(
                                    totalTokens = turnSum,
                                    inputTokens = turnIn,
                                    cachedInputTokens = resUsage?.optLong("cache_read_input_tokens") ?: 0L,
                                    cacheWriteTokens = resUsage?.optLong("cache_creation_input_tokens") ?: 0L,
                                    outputTokens = turnOut,
                                    contextWindow = win,
                                )
                            } else null
                        }
                    }
                }
            }
            ClaudeHistory(
                ConversationHistoryPage(deduplicateTurnReasoningAndReplies(items, allTurns = true), response.str("nextCursor")),
                tasks.steps,
                planExplanation, localLatestPlan, curModel, curPermMode, curTokenUsage, tasks,
            )
        }
    }
    private fun normalizeDir(path: String): String = path.trim().trimEnd('/').ifEmpty { "/" }

    private fun sessionOptions(
        cwd: String,
        providerId: String?,
        model: String?,
        effort: String? = null,
        permissionMode: String? = null,
        reasoningSummary: String? = null,
        fastMode: Boolean? = null,
        webSearch: String? = null,
        additionalDirectories: List<String> = emptyList(),
        ultracode: Boolean = false,
    ): JSONObject {
        val normCwd = normalizeDir(cwd)
        require(settings.state.value.trustedProjects.any { normalizeDir(it) == normCwd }) { "尚未信任此项目，不能加载它的 Claude Code 配置" }
        val state = settings.state.value
        val resolvedMode = permissionMode ?: state.claudePermissionMode
        val effectiveSummary = reasoningSummary ?: state.defaultReasoningSummaryFor(kind)
        val thinkingDisplay: String? = when (effectiveSummary) {
            "none" -> "omitted"
            "detailed" -> "summarized"
            "highlights" -> "highlights"
            else -> null
        }
        val extraDirsArr = JSONArray(additionalDirectories)
        // The custom provider's upstream may not search by itself; the host then searches and returns pages to the model.
        val webSearchConfig = if (providerId != null && state.webSearchEnabled && state.webSearchApi != "none") {
            jsonOf(
                "api" to state.webSearchApi,
                "url" to state.webSearchUrl,
                "key" to settings.webSearchApiKey(),
            )
        } else null
        if (providerId != null) {
            val provider = state.provider(providerId) ?: error("所选自定义服务商不存在")
            require(provider.enabled) { "所选服务商已停用" }
            val (port, token) = runtime.gatewayEndpoint ?: error("本地协议网关未就绪")
            val resolvedModel = model?.takeIf { it.isNotBlank() }
                ?: provider.models.firstOrNull()
                ?: error("请先为服务商「${provider.name}」添加或填写模型")
            return jsonOf(
                "cwd" to normCwd, "trustProject" to true,
                "apiKey" to token,
                "baseUrl" to "http://127.0.0.1:$port/anthropic/${provider.id}",
                "customProvider" to true,
                "model" to resolvedModel,
                "effort" to effort,
                "permissionMode" to resolvedMode,
                "thinkingDisplay" to thinkingDisplay,
                "fastMode" to fastMode,
                "webSearch" to webSearch,
                "webSearchConfig" to webSearchConfig,
                "ultracode" to ultracode,
                "promptSuggestions" to true,
                "additionalDirectories" to extraDirsArr,
                "promptCacheTtl" to state.claudePromptCacheTtl,
                "commitAttribution" to state.claudeCommitAttribution,
                "artifactsEnabled" to state.artifactsModeEnabled,
                "fallbackModel" to state.claudeFallbackModel,
                "maxBudgetUsd" to state.claudeMaxBudgetUsd,
                "precomputeCompactionEnabled" to state.claudePrecomputeCompaction,
            )
        }
        val officialModel = model?.takeIf { it.isNotBlank() }
        return jsonOf("cwd" to normCwd, "trustProject" to true, "apiKey" to settings.claudeApiKey(),
            "oauthToken" to settings.claudeOauthToken(),
            "baseUrl" to state.claudeBaseUrl, "model" to officialModel, "effort" to effort,
            "permissionMode" to resolvedMode, "thinkingDisplay" to thinkingDisplay, "fastMode" to fastMode,
            "webSearch" to webSearch,
            "ultracode" to ultracode, "promptSuggestions" to true, "additionalDirectories" to extraDirsArr,
            "promptCacheTtl" to state.claudePromptCacheTtl, "commitAttribution" to state.claudeCommitAttribution,
            "artifactsEnabled" to state.artifactsModeEnabled,
            "fallbackModel" to state.claudeFallbackModel,
            "maxBudgetUsd" to state.claudeMaxBudgetUsd,
            "precomputeCompactionEnabled" to state.claudePrecomputeCompaction)
    }

    private fun applyInitMetadata(key: ConversationKey, init: JSONObject?) {
        if (init == null) return
        val style = init.str("output_style")
        val styles = init.arr("available_output_styles").strings()
        val acct = init.optJSONObject("account")
        val accountSummary = acct?.let { a ->
            listOfNotNull(
                a.str("email"),
                a.str("subscriptionType")?.uppercase(),
                a.str("organization"),
                a.str("apiProvider")?.takeIf { a.str("email").isNullOrBlank() },
            ).joinToString(" / ").takeIf { it.isNotBlank() }
        }
        val fastState = init.str("fast_mode_state")
        val fastReason = init.str("fast_mode_disabled_reason")
        val cliVer = init.str("claude_code_version")
        val apiKeySource = init.str("apiKeySource")
        val caps = init.optJSONArray("capabilities")?.strings()?.toSet().orEmpty()
        val pluginErrs = init.optJSONArray("plugin_errors")?.let { arr ->
            buildList {
                for (i in 0 until arr.length()) {
                    val el = arr.opt(i)
                    val s = when (el) {
                        is String -> el.takeIf { it.isNotBlank() }
                        is JSONObject -> listOfNotNull(el.str("plugin") ?: el.str("name"), el.str("error") ?: el.str("message") ?: el.str("reason")).joinToString(": ").takeIf { it.isNotBlank() }
                        else -> null
                    }
                    if (s != null) add(s)
                }
            }
        }.orEmpty()
        if (style != null || styles.isNotEmpty() || accountSummary != null || fastState != null ||
            fastReason != null || cliVer != null || apiKeySource != null || caps.isNotEmpty() || pluginErrs.isNotEmpty()
        ) {
            repo.update(key) { st ->
                st.copy(
                    outputStyle = style ?: st.outputStyle,
                    availableOutputStyles = if (styles.isNotEmpty()) styles else st.availableOutputStyles,
                    claudeAccountSummary = accountSummary ?: st.claudeAccountSummary,
                    fastModeState = fastState ?: st.fastModeState,
                    fastModeDisabledReason = fastReason ?: st.fastModeDisabledReason,
                    claudeCodeVersion = cliVer ?: st.claudeCodeVersion,
                    claudeApiKeySource = apiKeySource ?: st.claudeApiKeySource,
                    claudeCapabilities = if (caps.isNotEmpty()) st.claudeCapabilities + caps else st.claudeCapabilities,
                    claudePluginErrors = if (pluginErrs.isNotEmpty()) pluginErrs else st.claudePluginErrors,
                )
            }
        }
    }

    private suspend fun releaseIdle(key: ConversationKey): Boolean {
        val result = call("session/close", jsonOf("sessionId" to key.id, "onlyIfIdle" to true))
        if (result.optBoolean("busy")) return false
        connected -= key.id
        return true
    }

    internal suspend fun resumeOptions(key: ConversationKey, forTerminal: Boolean = false): JSONObject {
        val state = repo.state(key) ?: error("会话不存在")
        val cwd = state.summary.cwd ?: error("会话缺少工作目录，无法恢复")
        val providerId = settings.claudeSessionProvider(key.id)
        if (providerId != null) repo.syncProvidersNow()
        val options = sessionOptions(cwd, providerId, state.model, state.effort, state.permissionMode,
            state.reasoningSummary, state.fastMode, state.webSearch, state.additionalDirectories, state.ultracode)
        if (forTerminal && key.id in connected && !state.running) releaseIdle(key)
        if (key.id in brandNewLocalSessions) {
            return options.put("sessionId", key.id)
        }
        // SDK 在首条消息前可能尚未创建记录，只有本进程刚创建的会话可沿用 ID 首次启动。
        if (key.id in newSessions) {
            val saved = call("session/hasTranscript", jsonOf("sessionId" to key.id, "cwd" to cwd))
            if (!saved.getBoolean("exists")) return options.put("sessionId", key.id)
            newSessions -= key.id
        }
        return options.put("resume", key.id)
    }

    private suspend fun ensureOpen(key: ConversationKey, submission: PendingSubmit? = null) {
        if (key.id in connected) return
        val opts = resumeOptions(key)
        submission?.checkPreparing()
        val providerId = settings.claudeSessionProvider(key.id)
        repo.envSsh.syncBeforeLaunch()
        val delegation = settings.state.value.delegationEnabled && repo.state(key)?.summary?.parent == null
        submission?.checkPreparing()
        val opened = call("session/open", opts.put("allowDelegation", delegation))
        connected += key.id
        repo.update(key) { it.copy(providerId = providerId) }
        applyInitMetadata(key, opened.optJSONObject("initialization"))
    }

    override suspend fun create(cwd: String, options: CreateOptions): ConversationKey {
        return createSession(cwd, options)
    }

    private suspend fun createSession(cwd: String, options: CreateOptions, restoredOptions: ConversationOptions? = null): ConversationKey {
        val state = settings.state.value
        val providerId = when (options.providerId) {
            null -> state.claudeProviderId
            "" -> null
            else -> options.providerId
        }
        val model = options.model ?: state.claudeModel.takeIf { !options.inheritConfiguration && providerId == state.claudeProviderId }
            ?: providerId?.let { state.provider(it)?.models?.firstOrNull() }
        val useModelDefaults = !options.inheritConfiguration && model != null && providerId == state.claudeProviderId && (options.model == null || options.model == state.claudeModel)
        val effort = options.effort ?: if (restoredOptions != null) restoredOptions.effort else state.claudeEffort.takeIf { useModelDefaults }
        val fastMode = options.fastMode ?: if (restoredOptions != null) restoredOptions.fastMode else state.claudeFastMode.takeIf { useModelDefaults }
        val webSearch = if (options.inheritConfiguration) options.webSearch
            else options.webSearch ?: (if (restoredOptions != null) restoredOptions.webSearch else state.claudeWebSearch.takeIf { useModelDefaults })
        val requestedPermissionMode = options.permissionMode
            ?: restoredOptions?.permissionMode
            ?: if (state.claudePermissionMode == "auto" && !useModelDefaults) "default" else state.claudePermissionMode
        val permissionMode = if (requestedPermissionMode == "auto" &&
            (providerId != null || modelsForProvider(providerId).selectedModel(model)?.supportsAutoMode != true)) "default"
            else requestedPermissionMode
        val reasoningSummary = if (options.inheritConfiguration) options.reasoningSummary
            else options.reasoningSummary ?: restoredOptions?.reasoningSummary ?: state.defaultReasoningSummaryFor(kind)
        // 普通创建/历史恢复沿用既有配置；仅对本次显式指定的强度做能力校验。
        if (options.effort != null) {
            val allowed = modelsForProvider(providerId).selectedModel(model)?.reasoningEfforts().orEmpty()
            require(effort in allowed) {
                "当前模型不支持所选推理强度"
            }
        }
        val opts = sessionOptions(cwd, providerId, model, effort, permissionMode,
            reasoningSummary, fastMode, webSearch).put("allowDelegation", options.allowDelegation)
        if (providerId != null) repo.syncProvidersNow()
        repo.envSsh.syncBeforeLaunch()
        val opened = call("session/open", opts)
        val key = key(opened.getString("sessionId"))
        connected += key.id
        newSessions += key.id
        awaitingFirstResult += key.id
        settings.setClaudeSessionProvider(key.id, providerId)
        repo.update(key) {
            it.copy(
                summary = ConversationSummary(key, "新会话", "", opened.str("cwd") ?: cwd, System.currentTimeMillis(), parent = options.parent, parentKind = options.parentKind),
                loaded = true,
                providerId = providerId,
                model = opts.str("model") ?: it.model,
                effort = effort,
                permissionMode = permissionMode,
                reasoningSummary = reasoningSummary,
                fastMode = fastMode,
                webSearch = webSearch,
            )
        }
        applyInitMetadata(key, opened.optJSONObject("initialization"))
        return key
    }

    private fun cancelNetworkRetry(sessionId: String, clearCount: Boolean = true) {
        networkRetryJobs.remove(sessionId)?.cancel()
        if (clearCount) networkRetryCounts.remove(sessionId)
    }

    private fun scheduleNetworkRetry(key: ConversationKey, errorDetail: String, attemptIndex: Int, reconnectSession: Boolean, setupFailures: Int = 0) {
        val nextAttempt = attemptIndex + 1
        val delayMs = computeAgentRetryDelayMs(attemptIndex)
        val waitForNetwork = needsNetworkRecoveryWait(errorDetail)
        val reason = formatAgentNetworkReason(errorDetail)
        val statusText = if (waitForNetwork) {
            "${reason}，等待网络恢复后自动重连 Claude Code（第 $nextAttempt/$MAX_AGENT_NETWORK_RETRIES 次）…"
        } else {
            "${reason}，${(delayMs / 1000L).coerceAtLeast(1L)}秒后自动重连 Claude Code（第 $nextAttempt/$MAX_AGENT_NETWORK_RETRIES 次）…"
        }
        repo.findItem(key, "")
        val abortedMsgId = streaming.remove(key.id)
        val committedSet = committedAssistantMsgIds[key.id].orEmpty()
        val uncommittedMsgs = LinkedHashSet<String>().apply {
            uncommittedStreamMsgIds.remove(key.id)?.let { addAll(it) }
            if (!abortedMsgId.isNullOrBlank() && abortedMsgId !in committedSet) add(abortedMsgId)
            removeAll(committedSet)
        }
        val uncommittedToolIds = LinkedHashSet<String>()
        streamToolIdsByBlock.remove(key.id)?.forEach { (apiMsgId, byIdx) ->
            if (apiMsgId !in committedSet) uncommittedToolIds.addAll(byIdx.values)
        }
        val endedAt = System.currentTimeMillis()
        repo.update(key) { state ->
            val filtered = if (uncommittedMsgs.isNotEmpty()) {
                state.items.filterNot { item -> uncommittedMsgs.any { msgId -> item.id.startsWith("$msgId:") } }
            } else state.items
            val rolledBack = discardUncommittedTurnStepItems(
                filtered,
                discardThought = true,
                discardMessage = true,
                uncommittedItemIds = uncommittedToolIds,
            )
            state.copy(
                running = true,
                focusText = statusText,
                items = rolledBack.map {
                    when (it) {
                        is TimelineItem.AgentMessage -> it.copy(streaming = false)
                        is TimelineItem.Reasoning -> it.copy(streaming = false, completedAtMs = it.completedAtMs ?: endedAt)
                        else -> it
                    }
                },
            )
        }
        networkRetryJobs.remove(key.id)?.cancel()
        val job = repo.scope.launch {
            var dispatched = false
            try {
                val recovered = NetworkRecoveryGate.awaitRecovery(
                    context = runtime.app,
                    minDelayMs = delayMs,
                    isCancelled = { userInterruptedSessions.contains(key.id) || !runtime.snapshot.value.ready },
                )
                if (!recovered || userInterruptedSessions.contains(key.id)) {
                    if (!userInterruptedSessions.contains(key.id)) {
                        val failMsg = "${reason}，等待网络恢复超时，请检查网络后重试"
                        repo.upsertItem(key, TimelineItem.Notice("net-retry-fail-${newId()}", failMsg, error = true))
                        repo.update(key) { it.copy(running = false, turnStartedAt = null, focusText = null) }
                        turnWaiters.remove(key.id)?.completeExceptionally(IllegalStateException(failMsg))
                    }
                    return@launch
                }
                repo.update(key) { it.copy(focusText = "正在重连 Claude Code 并继续任务（第 $nextAttempt/$MAX_AGENT_NETWORK_RETRIES 次）…") }
                if (reconnectSession) {
                    runCatching { call("session/close", jsonOf("sessionId" to key.id)) }
                    connected -= key.id
                }
                ensureOpen(key)
                check(NetworkRecoveryGate.awaitRecovery(
                    context = runtime.app,
                    minDelayMs = 0L,
                    isCancelled = { userInterruptedSessions.contains(key.id) || !runtime.snapshot.value.ready },
                )) { "等待网络恢复超时或运行环境已停止" }
                dispatched = true
                networkRetryCounts[key.id] = nextAttempt
                val started = call("turn/start", jsonOf(
                    "sessionId" to key.id,
                    "clientMessageId" to newId(),
                    "content" to NETWORK_CONTINUATION_PROMPT,
                ))
                newSessions -= key.id
                brandNewLocalSessions -= key.id
                if (started.optString("messageId").isNotBlank()) {
                    repo.update(key) { it.copy(running = true) }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                if (userInterruptedSessions.contains(key.id)) return@launch
                val msg = e.message ?: errorDetail
                val sentAttempts = if (dispatched) nextAttempt else attemptIndex
                val failedSetups = if (dispatched) 0 else setupFailures + 1
                if (isRetryableAgentNetworkError(msg) && sentAttempts < MAX_AGENT_NETWORK_RETRIES && failedSetups < MAX_AGENT_NETWORK_RETRIES) {
                    scheduleNetworkRetry(key, msg, sentAttempts, reconnectSession = true, setupFailures = failedSetups)
                } else {
                    networkRetryCounts.remove(key.id)
                    val finalMsg = "${formatAgentNetworkReason(msg)}，已自动重试 $sentAttempts 次仍失败：$msg"
                    repo.upsertItem(key, TimelineItem.Notice("net-retry-fail-${newId()}", finalMsg, error = true))
                    repo.update(key) { it.copy(running = false, turnStartedAt = null, focusText = null) }
                    turnWaiters.remove(key.id)?.completeExceptionally(IllegalStateException(finalMsg))
                }
            }
        }
        networkRetryJobs[key.id] = job
        job.invokeOnCompletion { networkRetryJobs.remove(key.id, job) }
    }

    internal fun isConnected(key: ConversationKey): Boolean = key.id in connected

    override suspend fun send(key: ConversationKey, text: String, attachments: List<ImageAttachment>) =
        sendInternal(key, preInsertedClientId = null, text = text, attachments = attachments)

    override suspend fun sendPreInserted(
        key: ConversationKey,
        clientMessageId: String,
        text: String,
        attachments: List<ImageAttachment>,
    ) = sendInternal(key, preInsertedClientId = clientMessageId, text = text, attachments = attachments)

    override suspend fun steer(
        key: ConversationKey,
        expectedTurnId: String?,
        text: String,
        attachments: List<ImageAttachment>,
        clientId: String,
    ) = repo.withEngineOperation(kind.id) {
        if (key.id !in connected || repo.state(key)?.running != true) {
            sendPreInserted(key, clientId, text, attachments)
            return@withEngineOperation
        }
        val content: Any = if (attachments.isEmpty()) text else JSONArray().apply {
            for (att in attachments) {
                put(jsonOf(
                    "type" to "image",
                    "source" to jsonOf("type" to "base64", "media_type" to att.mimeType, "data" to att.base64),
                ))
            }
            if (text.isNotBlank()) put(jsonOf("type" to "text", "text" to text))
        }
        val alreadyInserted = repo.findItem(key, clientId) != null
        val outgoing = if (alreadyInserted) null else repo.retainSentImages(key, clientId, text, attachments)
        if (outgoing != null) repo.upsertItem(key, outgoing)
        try {
            val started = call("turn/steer", jsonOf("sessionId" to key.id, "clientMessageId" to clientId, "content" to content))
            val messageId = started.str("messageId") ?: clientId
            if (messageId != clientId) repo.mutateItem(key, clientId, { null }) {
                if (it is TimelineItem.UserMessage) it.copy(id = messageId) else it
            }
        } catch (unknown: SubmitResultUnknown) {
            repo.reconcileSubmission(key, clientId)
            throw unknown
        } catch (error: Throwable) {
            if (outgoing != null) {
                repo.update(key) { st -> st.copy(items = st.items.filterNot { it.id == clientId }) }
            }
            throw error
        }
    }

    private suspend fun sendInternal(
        key: ConversationKey,
        preInsertedClientId: String?,
        text: String,
        attachments: List<ImageAttachment>,
    ) = pendingSubmits.withSubmission(key) { submission ->
        repo.withEngineOperation(kind.id) {
            submission.checkPreparing()
            userInterruptedSessions.remove(key.id)
            cancelNetworkRetry(key.id)
            val content: Any = if (attachments.isEmpty()) text else JSONArray().apply {
                for (att in attachments) {
                    put(jsonOf(
                        "type" to "image",
                        "source" to jsonOf("type" to "base64", "media_type" to att.mimeType, "data" to att.base64),
                    ))
                }
                if (text.isNotBlank()) put(jsonOf("type" to "text", "text" to text))
            }
            val outgoingId = preInsertedClientId ?: newId()
            val existingOutgoing = preInsertedClientId?.let { id ->
                repo.state(key)?.items?.lastOrNull { it.id == id } as? TimelineItem.UserMessage
            }
            val isSynthetic = isSyntheticNetworkContinuationPrompt(text)
            val outgoing = if (isSynthetic) TimelineItem.UserMessage(outgoingId, text) else (existingOutgoing ?: repo.retainSentImages(key, outgoingId, text, attachments))
            val preview = text.lineSequence().firstOrNull { it.isNotBlank() }?.take(60) ?: if (attachments.isNotEmpty()) "[图片]" else repo.state(key)?.summary?.title.orEmpty()
            submission.checkPreparing()
            startTurn(key, submission, outgoing, content, preview, preInserted = existingOutgoing != null || isSynthetic)
        }
    }

    /** 发送 PDF 或文本文档块给 Claude Code 原生 `document` 内容接口。 */
    suspend fun sendWithDocument(key: ConversationKey, text: String, docName: String, mimeType: String, base64OrPlain: String, isPdf: Boolean, clientId: String = newId()) =
        sendDocuments(key, clientId, text, listOf(PendingClaudeDocument(docName, mimeType, base64OrPlain, isPdf)), emptyList())

    internal suspend fun sendDocuments(key: ConversationKey, clientId: String, text: String, documents: List<PendingClaudeDocument>, attachments: List<ImageAttachment>) = pendingSubmits.withSubmission(key) { submission ->
        repo.withEngineOperation(kind.id) {
            submission.checkPreparing()
            userInterruptedSessions.remove(key.id)
            cancelNetworkRetry(key.id)
            val refs = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                repo.messageImages.saveDocuments(key, clientId, documents)
            }
            val content = JSONArray().apply {
                documents.forEach { doc ->
                    val source = jsonOf("type" to (if (doc.isPdf) "base64" else "text"), "media_type" to (if (doc.isPdf) "application/pdf" else doc.mimeType.ifBlank { "text/plain" }), "data" to doc.data)
                    put(jsonOf("type" to "document", "title" to doc.name, "source" to source))
                }
                attachments.forEach { put(jsonOf("type" to "image", "source" to jsonOf("type" to "base64", "media_type" to it.mimeType, "data" to it.base64))) }
                put(jsonOf("type" to "text", "text" to text.ifBlank { "请阅读并分析附件文档《" + documents.first().name + "》。" }))
            }
            val display = text.ifBlank { "[文档：" + documents.first().name + "]" }
            val outgoing = repo.retainSentImages(key, clientId, display, attachments).copy(documents = refs)
            submission.checkPreparing()
            val preInserted = repo.findItem(key, clientId) != null
            if (preInserted) repo.upsertItem(key, outgoing)
            startTurn(key, submission, outgoing, content, display.take(60), preInserted)
        }
    }

    private suspend fun startTurn(
        key: ConversationKey,
        submission: PendingSubmit,
        outgoing: TimelineItem.UserMessage,
        content: Any,
        preview: String,
        preInserted: Boolean = false,
    ) {
        if (!preInserted) {
            check(repo.state(key)?.running != true) { "该会话正在执行，请先停止后重试" }
        }
        val previousSummary = repo.state(key)?.summary
        val needsConnect = key.id !in connected
        // 单次原子更新写入用户气泡与运行态，彻底消除先上屏空闲底部栏再切换运行态的 1 帧闪烁。
        if (!preInserted) {
            repo.update(key) { state ->
                // 只有尚未产出首轮结果的新会话才用首条消息临时命名，首轮结束后再刷新为 CLI 生成的标题。
                val title = if (key.id in awaitingFirstResult && state.summary.title == "新会话") preview else state.summary.title
                val existingIdx = state.items.indexOfLast { it.id == outgoing.id }
                val nextItems = if (existingIdx >= 0) {
                    state.items.toMutableList().also { it[existingIdx] = outgoing }
                } else state.items + outgoing
                state.copy(
                    items = nextItems,
                    running = true,
                    paused = false,
                    pausedAtMs = null,
                    turnStartedAt = System.currentTimeMillis(),
                    focusText = if (needsConnect) "正在连接 Claude Code…" else null,
                    summary = state.summary.copy(
                        title = title,
                        preview = state.summary.preview.ifBlank { preview },
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            }
        } else if (repo.state(key)?.running != true) {
            repo.update(key) { state ->
                state.copy(
                    running = true,
                    paused = false,
                    pausedAtMs = null,
                    turnStartedAt = state.turnStartedAt ?: System.currentTimeMillis(),
                    focusText = if (needsConnect) "正在连接 Claude Code…" else if (isSyntheticNetworkContinuationPrompt(outgoing.text)) "正在恢复任务…" else state.focusText,
                )
            }
        }
        try {
            ensureOpen(key, submission)
            if (needsConnect) {
                repo.update(key) { st -> if (st.focusText == "正在连接 Claude Code…") st.copy(focusText = null) else st }
            }
            submission.dispatch()
            val started = call("turn/start", jsonOf("sessionId" to key.id, "clientMessageId" to outgoing.id, "content" to content))
            newSessions -= key.id
            brandNewLocalSessions -= key.id
            val messageId = started.str("messageId") ?: outgoing.id
            if (messageId != outgoing.id) repo.mutateItem(key, outgoing.id, { null }) {
                if (it is TimelineItem.UserMessage) it.copy(id = messageId) else it
            }
        } catch (unknown: SubmitResultUnknown) {
            repo.reconcileSubmission(key, outgoing.id)
            throw unknown
        } catch (error: Throwable) {
            repo.update(key) { state ->
                state.copy(
                    running = false,
                    turnStartedAt = null,
                    focusText = if (state.focusText == "正在连接 Claude Code…") null else state.focusText,
                    summary = previousSummary ?: state.summary,
                    items = if (state.items.lastOrNull()?.id == outgoing.id) state.items.dropLast(1) else state.items,
                )
            }
            throw error
        }
    }

    override suspend fun runTask(key: ConversationKey, text: String): String {
        check(key.id !in turnWaiters) { "该会话已有任务正在等待完成" }
        val waiter = CompletableDeferred<String>()
        turnWaiters[key.id] = waiter
        try { send(key, text); return waiter.await() } finally { turnWaiters.remove(key.id, waiter) }
    }

    override fun cancelPreparation(key: ConversationKey) { pendingSubmits[key]?.requestCancel() }

    override suspend fun interrupt(key: ConversationKey) {
        if (pendingSubmits[key]?.cancelBeforeDispatch() == true) return
        userInterruptedSessions += key.id
        val hadPendingRetry = networkRetryJobs.remove(key.id)?.let { it.cancel(); true } == true
        networkRetryCounts.remove(key.id)
        if (key.id in connected || repo.state(key)?.running == true || repo.delegation.owns(key)) {
            call("turn/interrupt", jsonOf("sessionId" to key.id))
        }
        if (hadPendingRetry) {
            repo.upsertItem(key, TimelineItem.Notice("interrupted-" + newId(), "已中断"))
            repo.update(key) { it.copy(running = false, turnStartedAt = null, focusText = null) }
            turnWaiters.remove(key.id)?.completeExceptionally(IllegalStateException("Claude Code 任务已中断"))
        }
    }

    override suspend fun rename(key: ConversationKey, title: String) {
        call("session/rename", jsonOf("sessionId" to key.id, "title" to title, "cwd" to repo.state(key)?.summary?.cwd))
        awaitingFirstResult -= key.id
    }

    override suspend fun delete(key: ConversationKey) {
        userInterruptedSessions += key.id
        cancelNetworkRetry(key.id)
        runCatching { call("session/close", jsonOf("sessionId" to key.id)) }
        connected -= key.id
        if (key.id !in brandNewLocalSessions) {
            call("session/delete", jsonOf("sessionId" to key.id, "cwd" to repo.state(key)?.summary?.cwd))
        }
        newSessions -= key.id
        brandNewLocalSessions -= key.id
        settings.setClaudeSessionProvider(key.id, null)
        awaitingFirstResult -= key.id
        sessionCumulativeTokens.remove(key.id)
    }

    override suspend fun compact(key: ConversationKey) {
        send(key, "/compact")
    }

    /** 官方 Claude Agent SDK 原生会话分叉（sdk.forkSession），保留当前服务商/模型/目录/标题。 */
    override suspend fun fork(key: ConversationKey): ConversationKey = forkUpTo(key)

    /** 实时切换 Claude Code 权限模式（5 档：default / acceptEdits / plan / auto / bypassPermissions）。 */
    suspend fun setPermissionMode(key: ConversationKey, mode: String) {
        require(mode in CLAUDE_PERMISSION_MODES) { "不支持的权限模式：$mode" }
        require(mode != "auto" || models(key).selectedModel(repo.state(key)?.model)?.supportsAutoMode == true) { "当前模型不支持自动审校" }
        val effectiveMode = if (key.id in connected) {
            val res = call("session/setPermissionMode", jsonOf("sessionId" to key.id, "mode" to mode))
            res.str("mode")?.takeIf { it in CLAUDE_PERMISSION_MODES } ?: mode
        } else {
            mode
        }
        repo.update(key) { it.copy(permissionMode = effectiveMode) }
    }

    /** 基于官方文件检查点预览或真实回滚某条用户消息之后的工作区文件变更。 */
    suspend fun rewindFiles(key: ConversationKey, userMessageId: String, dryRun: Boolean): RewindPreviewResult {
        ensureOpen(key)
        val res = call("session/rewindFiles", jsonOf("sessionId" to key.id, "userMessageId" to userMessageId, "dryRun" to dryRun))
        return RewindPreviewResult(
            canRewind = res.optBoolean("canRewind", false),
            error = res.str("error"),
            filesChanged = res.optJSONArray("filesChanged")?.strings().orEmpty(),
            insertions = res.optInt("insertions", 0),
            deletions = res.optInt("deletions", 0),
        )
    }

    internal data class ClaudeRevertResult(
        val key: ConversationKey,
        val needsSinglePageRefill: Boolean = false,
        val oldToNewUserId: Map<String, String> = emptyMap(),
        val cleanupOldKey: (() -> Unit)? = null,
    )

    /**
     * 将 Claude Code 会话历史回退到指定用户消息之前（用于编辑重发与轮次撤销）：
     * - 若目标消息尚未落盘（例如上次发送失败或纯内存新会话）：原地清理本地时间线并保留热进程（<20ms）；
     * - 若回退的是第 1 轮：异步清理旧 transcript 并惰性生成全新本地会话键（不阻塞等待 3-6s CLI 冷启动）；
     * - 若前面仍有历史轮次：使用官方 `sdk.forkSession(..., { upToMessageId })` 生成截断后的干净分支，
     *   按 `uuidMap` 重映射可见轮次 UUID、分页游标、原图与执行计划，并延后删除旧键避免路由替换闪白；
     * - 重试/编辑重发传入 `optimisticResend` 时单次原子写入新用户消息与运行态，彻底消除空会话欢迎页与删增跳闪。
     */
    internal suspend fun revertBeforeTurn(
        key: ConversationKey,
        userMessageId: String,
        userTurnIndex: Int,
        userTurnIndexFromTail: Int = -1,
        beforeText: String = "",
        currentCursor: String? = null,
        retainedItems: List<TimelineItem>,
        retainedDurations: Map<String, Long>,
        rewindFiles: Boolean = false,
        restoreMessage: TimelineItem.UserMessage? = null,
        restoreAttachments: List<ImageAttachment> = emptyList(),
        optimisticResend: OptimisticResendPayload? = null,
    ): ClaudeRevertResult {
        val current = repo.state(key) ?: error("会话不存在")
        val cwd = current.summary.cwd ?: settings.state.value.defaultCwd
        if (key.id in brandNewLocalSessions && !rewindFiles) {
            val outgoing = optimisticResend?.let {
                repo.retainSentImages(key, it.clientMessageId, it.text, it.attachments)
            }
            val nextItems = if (outgoing != null) retainedItems + outgoing else retainedItems
            val preview = optimisticResend?.previewText()
            val nowMs = System.currentTimeMillis()
            val needsConnect = key.id !in connected
            repo.prewarmTimelinePreview(key, nextItems, retainedDurations, running = outgoing != null)
            repo.update(key) { st ->
                st.copy(
                    summary = if (outgoing != null && !preview.isNullOrBlank() && st.summary.title == "新会话") {
                        st.summary.copy(title = preview, preview = preview, updatedAt = nowMs)
                    } else {
                        st.summary.copy(updatedAt = nowMs)
                    },
                    items = nextItems,
                    historyCursor = null,
                    running = outgoing != null,
                    activeTurnId = null,
                    turnStartedAt = if (outgoing != null) nowMs else null,
                    turnDurations = retainedDurations,
                    turnDiff = null,
                    tokenUsage = null,
                    plan = emptyList(),
                    planExplanation = null,
                    focusText = if (outgoing != null && needsConnect) "正在连接 Claude Code…" else null,
                    reverting = false,
                    revertedMessage = restoreMessage,
                    revertedAttachments = restoreAttachments,
                )
            }
            if (nextItems.isEmpty()) repo.invalidateSnapshot(key)
            return ClaudeRevertResult(key)
        }
        if (rewindFiles && key.id !in connected) {
            ensureOpen(key)
        }
        val res = call(
            "session/revertBefore",
            jsonOf(
                "sessionId" to key.id,
                "beforeMessageId" to userMessageId,
                "userTurnIndex" to userTurnIndex,
                "userTurnIndexFromTail" to userTurnIndexFromTail,
                "beforeText" to beforeText,
                "cursor" to currentCursor,
                "allowLocalFallback" to true,
                "cwd" to cwd,
                "title" to current.summary.title.takeUnless { it in setOf("新会话", "未命名会话") },
                "rewindFiles" to rewindFiles,
            ),
        )
        return when (res.optString("mode")) {
            "forked" -> {
                val newId = res.getString("sessionId")
                val newKey = key(newId)
                val remappedUserUuids = res.optJSONArray("userMessageUuids")?.strings().orEmpty()
                val uuidMap = buildMap<String, String> {
                    val obj = res.optJSONObject("uuidMap")
                    if (obj != null) {
                        val keys = obj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val v = obj.str(k)
                            if (!v.isNullOrBlank()) put(k, v)
                        }
                    }
                }
                val remapped = remapClaudeRetainedTimeline(
                    retainedItems = retainedItems,
                    retainedDurations = retainedDurations,
                    uuidMap = uuidMap,
                    fallbackUserUuids = remappedUserUuids,
                )
                val remappedCursor = res.str("remappedCursor")
                val needsRefill = remapped.items.isEmpty() && (res.optInt("retainedCount", 0) > 0 || currentCursor != null)
                connected -= key.id
                repo.copyMappedConversationMetadata(key, newKey, remapped.oldToNewUserId)
                val outgoing = if (!needsRefill && optimisticResend != null) {
                    repo.retainSentImages(newKey, optimisticResend.clientMessageId, optimisticResend.text, optimisticResend.attachments)
                } else null
                val nextItems = if (outgoing != null) remapped.items + outgoing else remapped.items
                val nowMs = System.currentTimeMillis()
                settings.setClaudeSessionProvider(newKey.id, current.providerId)
                repo.replaceGroupMember(key, newKey)
                repo.prewarmTimelinePreview(newKey, nextItems, remapped.durations, running = outgoing != null)
                repo.update(newKey) {
                    ConversationState(
                        summary = current.summary.copy(
                            key = newKey,
                            updatedAt = nowMs,
                        ),
                        items = nextItems,
                        historyCursor = if (remapped.items.isNotEmpty()) remappedCursor else null,
                        loaded = true,
                        running = outgoing != null,
                        activeTurnId = null,
                        turnStartedAt = if (outgoing != null) nowMs else null,
                        focusText = if (outgoing != null) "正在连接 Claude Code…" else null,
                        providerId = current.providerId,
                        model = current.model,
                        effort = current.effort,
                        permissionMode = current.permissionMode,
                        reasoningSummary = current.reasoningSummary,
                        fastMode = current.fastMode,
                        turnDurations = remapped.durations,
                        arenaGroupId = current.arenaGroupId,
                        additionalDirectories = current.additionalDirectories,
                        ultracode = current.ultracode,
                        outputStyle = current.outputStyle,
                        availableOutputStyles = current.availableOutputStyles,
                        claudeAccountSummary = current.claudeAccountSummary,
                        fastModeState = current.fastModeState,
                        fastModeDisabledReason = current.fastModeDisabledReason,
                        claudeCodeVersion = current.claudeCodeVersion,
                        claudeApiKeySource = current.claudeApiKeySource,
                        claudeCapabilities = current.claudeCapabilities,
                        reverting = needsRefill,
                        revertedMessage = restoreMessage,
                        revertedAttachments = restoreAttachments,
                    )
                }
                repo.persistOptions(newKey)
                ClaudeRevertResult(
                    key = newKey,
                    needsSinglePageRefill = needsRefill,
                    oldToNewUserId = remapped.oldToNewUserId,
                    cleanupOldKey = {
                        sessionCumulativeTokens.remove(key.id)
                        claudeTasks.remove(key.id)
                        latestPlanFile.remove(key.id)
                        settings.setClaudeSessionProvider(key.id, null)
                        settings.removeConversationOptions(key)
                        repo.invalidateSnapshot(key)
                        repo.remove(key)
                    },
                )
            }
            "reset" -> {
                connected -= key.id
                // 惰性重建本地会话键：不再在回退瞬间同步拉起 Claude CLI 子进程（省去 2-6 秒冷启动阻塞），
                // 等用户真正发送下一条消息时再由 ensureOpen 按当前全部配置启动。
                val newKey = key(newId())
                newSessions += newKey.id
                brandNewLocalSessions += newKey.id
                awaitingFirstResult += newKey.id
                val outgoing = optimisticResend?.let {
                    repo.retainSentImages(newKey, it.clientMessageId, it.text, it.attachments)
                }
                val nextItems = if (outgoing != null) listOf(outgoing) else emptyList()
                val preview = optimisticResend?.previewText().orEmpty()
                val nowMs = System.currentTimeMillis()
                settings.setClaudeSessionProvider(newKey.id, current.providerId)
                repo.replaceGroupMember(key, newKey)
                repo.prewarmTimelinePreview(newKey, nextItems, emptyMap(), running = outgoing != null)
                repo.update(newKey) {
                    ConversationState(
                        summary = ConversationSummary(
                            key = newKey,
                            title = if (outgoing != null && preview.isNotBlank()) preview else "新会话",
                            preview = if (outgoing != null) preview else "",
                            cwd = cwd,
                            updatedAt = nowMs,
                            parent = current.summary.parent,
                            parentKind = current.summary.parentKind,
                        ),
                        items = nextItems,
                        historyCursor = null,
                        loaded = true,
                        running = outgoing != null,
                        activeTurnId = null,
                        turnStartedAt = if (outgoing != null) nowMs else null,
                        focusText = if (outgoing != null) "正在连接 Claude Code…" else null,
                        providerId = current.providerId,
                        model = current.model,
                        effort = current.effort,
                        permissionMode = current.permissionMode,
                        reasoningSummary = current.reasoningSummary,
                        fastMode = current.fastMode,
                        arenaGroupId = current.arenaGroupId,
                        additionalDirectories = current.additionalDirectories,
                        ultracode = current.ultracode,
                        outputStyle = current.outputStyle,
                        availableOutputStyles = current.availableOutputStyles,
                        claudeAccountSummary = current.claudeAccountSummary,
                        fastModeState = current.fastModeState,
                        fastModeDisabledReason = current.fastModeDisabledReason,
                        claudeCodeVersion = current.claudeCodeVersion,
                        claudeApiKeySource = current.claudeApiKeySource,
                        claudeCapabilities = current.claudeCapabilities,
                        reverting = false,
                        revertedMessage = restoreMessage,
                        revertedAttachments = restoreAttachments,
                    )
                }
                repo.persistOptions(newKey)
                ClaudeRevertResult(
                    key = newKey,
                    needsSinglePageRefill = false,
                    cleanupOldKey = {
                        sessionCumulativeTokens.remove(key.id)
                        claudeTasks.remove(key.id)
                        latestPlanFile.remove(key.id)
                        newSessions -= key.id
                        brandNewLocalSessions -= key.id
                        awaitingFirstResult -= key.id
                        settings.setClaudeSessionProvider(key.id, null)
                        settings.removeConversationOptions(key)
                        repo.invalidateSnapshot(key)
                        repo.remove(key)
                    },
                )
            }
            else -> {
                val nextCursor = if (retainedItems.isNotEmpty()) res.str("remappedCursor") ?: currentCursor else null
                val needsRefill = retainedItems.isEmpty() && currentCursor != null
                val outgoing = if (!needsRefill && optimisticResend != null) {
                    repo.retainSentImages(key, optimisticResend.clientMessageId, optimisticResend.text, optimisticResend.attachments)
                } else null
                val nextItems = if (outgoing != null) retainedItems + outgoing else retainedItems
                val preview = optimisticResend?.previewText().orEmpty()
                val nowMs = System.currentTimeMillis()
                val needsConnect = key.id !in connected
                repo.prewarmTimelinePreview(key, nextItems, retainedDurations, running = outgoing != null)
                repo.update(key) { st ->
                    st.copy(
                        summary = if (nextItems.isEmpty() && !needsRefill) {
                            st.summary.copy(title = "新会话", preview = "", updatedAt = nowMs)
                        } else if (outgoing != null && retainedItems.isEmpty() && preview.isNotBlank() && st.summary.title == "新会话") {
                            st.summary.copy(title = preview, preview = preview, updatedAt = nowMs)
                        } else {
                            st.summary.copy(updatedAt = nowMs)
                        },
                        items = nextItems,
                        historyCursor = nextCursor,
                        running = outgoing != null,
                        activeTurnId = null,
                        turnStartedAt = if (outgoing != null) nowMs else null,
                        turnDurations = retainedDurations,
                        turnDiff = null,
                        plan = emptyList(),
                        planExplanation = null,
                        focusText = if (outgoing != null && needsConnect) "正在连接 Claude Code…" else null,
                        reverting = needsRefill,
                        revertedMessage = restoreMessage,
                        revertedAttachments = restoreAttachments,
                    )
                }
                if (nextItems.isEmpty() && !needsRefill) repo.invalidateSnapshot(key)
                ClaudeRevertResult(key = key, needsSinglePageRefill = needsRefill)
            }
        }
    }

    /** 读取官方 Claude Code 上下文用量与最大窗口，同步到会话 TokenUsage。 */
    suspend fun refreshContextUsage(key: ConversationKey): JSONObject? {
        if (key.id !in connected) return null
        val res = call("session/contextUsage", jsonOf("sessionId" to key.id, "detail" to "summary"))
        val total = res.optLong("totalTokens", res.optLong("total_tokens", -1L))
        val max = res.optLong("maxTokens", res.optLong("rawMaxTokens", res.optLong("raw_max_tokens", -1L)))
        if (total >= 0L && max > 0L) {
            repo.update(key) { state ->
                val prev = state.tokenUsage
                state.copy(
                    tokenUsage = TokenUsage(
                        totalTokens = total,
                        inputTokens = prev?.inputTokens ?: total,
                        cachedInputTokens = prev?.cachedInputTokens ?: 0L,
                        cacheWriteTokens = prev?.cacheWriteTokens ?: 0L,
                        outputTokens = prev?.outputTokens ?: 0L,
                        reasoningTokens = prev?.reasoningTokens ?: 0L,
                        contextWindow = max,
                        sessionTotalTokens = prev?.sessionTotalTokens ?: sessionCumulativeTokens[key.id],
                    ),
                )
            }
        }
        return res
    }

    /** 官方 `/usage` 实时限额窗口（5h/7d/Opus/Sonnet/OAuth）与会话费用报告。 */
    suspend fun usageReport(key: ConversationKey? = null): EngineUsageReport {
        val targetId = key?.id?.takeIf { it in connected } ?: connected.firstOrNull()
        if (targetId == null && key != null) runCatching { ensureOpen(key) }
        val activeId = key?.id?.takeIf { it in connected } ?: connected.firstOrNull()
        val res = runCatching {
            call("session/usage", jsonOf("sessionId" to activeId, "skipBehaviors" to true))
        }.getOrElse { err ->
            val st = key?.let { repo.state(it) }
            return EngineUsageReport(
                engine = kind,
                sessionTokens = st?.tokenUsage?.sessionTotalTokens ?: st?.tokenUsage?.totalTokens,
                note = err.message ?: "请先发送一条消息以连接 Claude Code 会话后再查询实时配额",
            )
        }
        val usage = res.optJSONObject("usage") ?: JSONObject()
        val acct = res.optJSONObject("account")
        val session = usage.optJSONObject("session")
        val rl = usage.optJSONObject("rate_limits")
        val windows = parseClaudeRateLimitWindows(rl)
        val modelRows = mutableListOf<Pair<String, String>>()
        session?.optJSONObject("model_usage")?.let { mu ->
            val keys = mu.keys()
            while (keys.hasNext()) {
                val m = keys.next()
                val entry = mu.optJSONObject(m) ?: continue
                val inT = entry.optLong("inputTokens", entry.optLong("input_tokens"))
                val outT = entry.optLong("outputTokens", entry.optLong("output_tokens"))
                val cost = entry.optDouble("costUSD", entry.optDouble("cost_usd", 0.0))
                modelRows += m to String.format(java.util.Locale.ROOT, "入 %d / 出 %d · $%.4f", inT, outT, cost)
            }
        }
        val plan = usage.str("subscription_type") ?: acct?.str("subscriptionType") ?: acct?.str("apiProvider")
        val account = listOfNotNull(acct?.str("email"), acct?.str("organization")).joinToString(" · ").takeIf { it.isNotBlank() }
        return EngineUsageReport(
            engine = kind,
            planLabel = plan,
            accountLabel = account,
            rateLimitsAvailable = usage.optBoolean("rate_limits_available", windows.isNotEmpty()),
            windows = windows,
            sessionCostUsd = session?.optDouble("total_cost_usd", Double.NaN)?.takeUnless { it.isNaN() },
            sessionTokens = key?.let { repo.state(it)?.tokenUsage?.sessionTotalTokens ?: repo.state(it)?.tokenUsage?.totalTokens },
            linesAdded = session?.optInt("total_lines_added", 0) ?: 0,
            linesRemoved = session?.optInt("total_lines_removed", 0) ?: 0,
            apiDurationMs = session?.optLong("total_api_duration_ms", 0L) ?: 0L,
            totalDurationMs = session?.optLong("total_duration_ms", 0L) ?: 0L,
            modelBreakdown = modelRows,
            note = if (!usage.optBoolean("rate_limits_available", false)) "当前为 API Key / 第三方服务商会话，无 claude.ai 订阅限额窗口。" else null,
        )
    }

    /** 官方 `/context` 上下文分类拆解（`getContextUsage({detail: 'full'})`）。 */
    suspend fun contextBreakdown(key: ConversationKey, detail: String = "full"): ContextUsageBreakdown {
        ensureOpen(key)
        val res = call("session/contextUsage", jsonOf("sessionId" to key.id, "detail" to detail))
        val total = res.optLong("totalTokens", 0L)
        val max = res.optLong("maxTokens", res.optLong("rawMaxTokens", 200_000L))
        val pct = res.optDouble("percentage", if (max > 0) total * 100.0 / max else 0.0)
        val labelMap = mapOf(
            "system_prompt" to "系统提示词",
            "system_tools" to "内置工具定义",
            "mcp_tools" to "MCP 工具定义",
            "mcp_instructions" to "MCP 指令",
            "mcp_tools_deferred" to "延迟加载 MCP 工具",
            "system_tools_deferred" to "延迟加载系统工具",
            "custom_agents" to "自定义子代理",
            "memory_files" to "记忆文件 (CLAUDE.md)",
            "skills" to "技能定义 (Skills)",
            "messages" to "对话消息与工具结果",
            "autocompact_buffer" to "自动压缩预留区",
            "compact_buffer" to "压缩缓冲区",
            "free_space" to "剩余可用窗口",
        )
        val cats = res.arr("categories").objects().map { c ->
            val cid = c.str("id") ?: c.optString("name")
            ContextCategoryRow(
                id = cid,
                name = labelMap[cid] ?: c.optString("name", cid),
                tokens = c.optLong("tokens", 0L),
                kind = c.optString("kind", "used"),
                colorHex = c.str("color"),
            )
        }
        val gridRows = buildList<List<ContextGridCell>> {
            val rawRows = res.optJSONArray("gridRows") ?: return@buildList
            for (r in 0 until rawRows.length()) {
                val rowArr = rawRows.optJSONArray(r) ?: continue
                val cells = buildList {
                    for (c in 0 until rowArr.length()) {
                        val cellObj = rowArr.optJSONObject(c)
                        if (cellObj != null) {
                            val cid = cellObj.str("categoryId") ?: cellObj.str("id") ?: cellObj.str("category") ?: "used"
                            val kind = when {
                                cid.contains("free", ignoreCase = true) -> "free"
                                cid.contains("buffer", ignoreCase = true) -> "buffer"
                                cid.contains("deferred", ignoreCase = true) -> "deferred"
                                else -> "used"
                            }
                            add(ContextGridCell(cid, cellObj.str("color"), kind))
                        } else {
                            val rawStr = rowArr.optString(c).trim()
                            if (rawStr.isNotEmpty()) {
                                val kind = when {
                                    rawStr.contains("free", ignoreCase = true) || rawStr == "." -> "free"
                                    rawStr.contains("buffer", ignoreCase = true) -> "buffer"
                                    else -> "used"
                                }
                                add(ContextGridCell(rawStr, null, kind))
                            }
                        }
                    }
                }
                if (cells.isNotEmpty()) add(cells)
            }
        }
        val memFiles = res.arr("memoryFiles").objects().map { m ->
            Triple(m.optString("path"), m.optString("type"), m.optLong("tokens", 0L))
        }
        val mcpTools = res.arr("mcpTools").objects().map { t ->
            Triple(t.optString("serverName"), t.optString("name"), t.optLong("tokens", 0L))
        }
        return ContextUsageBreakdown(
            engine = kind,
            model = res.str("model") ?: repo.state(key)?.model,
            totalTokens = total,
            maxTokens = max,
            percentage = pct,
            categories = cats,
            gridRows = gridRows,
            memoryFiles = memFiles,
            mcpTools = mcpTools,
        )
    }

    /** 官方 `/doctor` 健康体检（`claude doctor`）。 */
    suspend fun diagnosticsReport(cwd: String? = null): EngineDiagnosticsReport {
        val res = call("system/doctor", jsonOf("cwd" to cwd))
        val ok = res.optBoolean("ok", false)
        val cliVer = res.str("version")
        val sdkVer = res.str("sdkVersion")
        val out = listOf(res.optString("stdout"), res.optString("stderr")).filter { it.isNotBlank() }.joinToString("\n")
        return EngineDiagnosticsReport(
            engine = kind,
            ok = ok,
            version = listOfNotNull(cliVer?.let { "CLI $it" }, sdkVer?.let { "SDK $it" }).joinToString(" · "),
            summary = if (ok) "Claude Code 体检通过" else "Claude Code 体检发现待关注项",
            metrics = listOfNotNull(
                cliVer?.let { "CLI 版本" to it },
                sdkVer?.let { "Agent SDK 版本" to it },
                "活跃会话数" to connected.size.toString(),
            ),
            rawOutput = out.ifBlank { "无额外输出" },
        )
    }

    /** 支持指定任意历史消息节点分叉（`sdk.forkSession(..., {upToMessageId, title})`）。 */
    suspend fun forkUpTo(key: ConversationKey, upToMessageId: String? = null, title: String? = null): ConversationKey {
        val current = repo.state(key)
        val cwd = current?.summary?.cwd
        val baseTitle = current?.summary?.title?.removeSuffix("（分支）")?.trim().orEmpty()
        val resolvedTitle = title?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (baseTitle.isNotEmpty() && baseTitle != "新会话") "$baseTitle（分支）".take(120) else "分支会话"
        val params = jsonOf("sessionId" to key.id, "cwd" to cwd, "title" to resolvedTitle)
        if (upToMessageId != null) {
            requireForkTarget(upToMessageId) { cursor ->
                val page = readHistoryPage(key, cursor).page
                page.items.firstOrNull { it.id == upToMessageId } to page.nextCursor
            }
            params.put("upToMessageId", upToMessageId)
        }
        val res = call("session/fork", params)
        val newKey = key(res.getString("sessionId"))
        settings.setClaudeSessionProvider(newKey.id, current?.providerId)
        repo.update(newKey) { state ->
            state.copy(
                summary = ConversationSummary(
                    key = newKey,
                    title = resolvedTitle,
                    preview = current?.summary?.preview ?: "",
                    cwd = cwd,
                    updatedAt = System.currentTimeMillis(),
                    parent = key,
                    parentKind = ConversationParentKind.FORK,
                ),
                loaded = false,
                providerId = current?.providerId,
                model = current?.model,
                effort = current?.effort,
                permissionMode = current?.permissionMode ?: settings.state.value.claudePermissionMode,
                reasoningSummary = current?.reasoningSummary,
                fastMode = current?.fastMode,
                webSearch = current?.webSearch,
                additionalDirectories = current?.additionalDirectories.orEmpty(),
                ultracode = current?.ultracode == true,
            )
        }
        repo.persistOptions(newKey)
        return newKey
    }

    /** 将阻塞中的前景任务（Bash / 子代理）转入后台（等价于原生 Ctrl+B）。 */
    suspend fun backgroundTasks(key: ConversationKey, toolUseId: String? = null): Boolean {
        if (key.id !in connected) return false
        val params = jsonOf("sessionId" to key.id)
        if (!toolUseId.isNullOrBlank()) params.put("toolUseId", toolUseId)
        val moved = call("session/backgroundTasks", params).optBoolean("backgrounded", false)
        if (moved) {
            repo.update(key) { st ->
                val newlyBg = LinkedHashSet<String>(st.claudeBackgroundedToolIds)
                if (!toolUseId.isNullOrBlank()) {
                    newlyBg += toolUseId
                } else {
                    for (idx in st.items.lastIndex downTo 0) {
                        when (val item = st.items[idx]) {
                            is TimelineItem.UserMessage -> break
                            is TimelineItem.AgentMessage -> if (item.text.isNotBlank() || item.streaming) break
                            is TimelineItem.Reasoning -> if (item.summaryText.isNotBlank() || item.streaming) break
                            is TimelineItem.CommandRun -> if (item.status == ItemStatus.RUNNING) newlyBg += item.id
                            is TimelineItem.ToolCall -> if (item.status == ItemStatus.RUNNING && item.name in CLAUDE_BG_CAPABLE_TOOL_NAMES) newlyBg += item.id
                            else -> Unit
                        }
                    }
                }
                if (newlyBg == st.claudeBackgroundedToolIds) st else st.copy(claudeBackgroundedToolIds = newlyBg)
            }
        }
        return moved
    }

    /** 精准停止指定后台任务（`query.stopTask(taskId)`）。 */
    suspend fun stopTask(key: ConversationKey, taskId: String) {
        ensureOpen(key)
        call("session/stopTask", jsonOf("sessionId" to key.id, "taskId" to taskId))
        val toolId = taskToolUseIdByTask[key.id]?.get(taskId)
        repo.update(key) { st ->
            st.copy(items = st.items.map { item ->
                if (item.id == toolId) item.settleClaudeTask(ItemStatus.DECLINED, null, null) else item
            }, backgroundTasks = st.backgroundTasks.map { t ->
                if (t.id == taskId) t.copy(status = "stopped") else t
            })
        }
    }

    /** 列举当前会话内的全部子代理 ID（`sdk.listSubagents`）。 */
    suspend fun listSubagents(key: ConversationKey): List<String> =
        listSubagentDescriptors(key).map { it.id }

    /** 列举当前会话内全部子代理及元数据（合并 SDK 与 `agent-*.meta.json`）。 */
    suspend fun listSubagentDescriptors(key: ConversationKey): List<SubagentDescriptor> {
        val resp = call("session/listSubagents", jsonOf("sessionId" to key.id, "cwd" to repo.state(key)?.summary?.cwd))
        val detailObjs = resp.arr("details").objects()
        if (detailObjs.isNotEmpty()) {
            return detailObjs.mapNotNull { o ->
                val id = o.str("id")?.trim()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                val desc = o.str("description")?.takeIf(String::isNotBlank)
                val role = o.str("role")?.takeIf(String::isNotBlank) ?: desc
                val agentType = o.str("agentType")?.takeIf(String::isNotBlank)
                val promptPreview = o.str("promptPreview")?.takeIf(String::isNotBlank)
                val title = o.str("title")?.takeIf(String::isNotBlank) ?: role ?: agentType ?: id.take(12)
                SubagentDescriptor(
                    id = id,
                    title = title,
                    role = role,
                    agentType = agentType,
                    preview = desc ?: promptPreview,
                    promptPreview = promptPreview,
                    toolCallId = o.str("toolUseId")?.takeIf(String::isNotBlank),
                    remoteId = id,
                    updatedAt = o.optLong("updatedAt", 0L),
                )
            }
        }
        return resp.arr("subagents").strings().map { id ->
            SubagentDescriptor(id = id, title = id.take(12), remoteId = id)
        }
    }

    /** 读取指定子代理的完整消息与工具调用链（支持直接 agentId 或经 toolUseId/role/prompt 自动解析）。 */
    suspend fun subagentMessages(
        key: ConversationKey,
        agentId: String,
        toolUseId: String? = null,
        role: String? = null,
        prompt: String? = null,
    ): List<SubagentMessageEntry> {
        val effectiveToolUseId = toolUseId?.takeIf(String::isNotBlank)
            ?: agentId.takeIf { it.startsWith("toolu_") || it.startsWith("call_") }
        val mappedAgentId = resolvedSubagentId(key, effectiveToolUseId)
            ?: resolvedSubagentId(key, agentId)
            ?: agentId
        val params = jsonOf(
            "sessionId" to key.id,
            "agentId" to mappedAgentId,
            "cwd" to repo.state(key)?.summary?.cwd,
        )
        effectiveToolUseId?.let { params.put("toolUseId", it) }
        role?.takeIf(String::isNotBlank)?.let { params.put("role", it) }
        prompt?.takeIf(String::isNotBlank)?.let { params.put("prompt", it.take(1600)) }
        val raw = call("session/subagentMessages", params).arr("messages").objects()
        return raw.mapIndexedNotNull { idx, m ->
            val type = m.optString("type")
            val content = m.optJSONObject("message")?.opt("content")
            var hasOnlyToolResults = false
            val body = when (content) {
                is String -> content
                is JSONArray -> {
                    val blocks = content.objects()
                    hasOnlyToolResults = blocks.isNotEmpty() && blocks.all { it.optString("type") == "tool_result" }
                    blocks.joinToString("\n\n") { b ->
                        when (b.optString("type")) {
                            "text" -> b.optString("text")
                            "thinking" -> "【思考】\n${b.optString("thinking").take(2400)}"
                            "tool_use" -> "【工具 ${b.optString("name")}】\n${b.optJSONObject("input")?.toString(2)?.take(1800) ?: ""}"
                            "tool_result" -> "【结果】\n${blockText(b.opt("content")).take(2400)}"
                            else -> ""
                        }
                    }.trim()
                }
                else -> ""
            }
            if (body.isBlank()) null else SubagentMessageEntry(
                role = if (hasOnlyToolResults) "tool" else type,
                title = when {
                    type == "user" && idx == 0 && !hasOnlyToolResults -> "任务指令"
                    hasOnlyToolResults -> "工具结果"
                    type == "user" -> "指令 / 工具结果"
                    type == "assistant" -> "子代理回复"
                    else -> type
                },
                body = body,
            )
        }
    }

    /** 官方会话归档、恢复与标签（`archiveSession` / `unarchiveSession` / `tagSession`）。 */
    suspend fun archive(key: ConversationKey) {
        call("session/archive", jsonOf("sessionId" to key.id, "cwd" to repo.state(key)?.summary?.cwd))
        connected -= key.id
    }

    suspend fun unarchive(key: ConversationKey) {
        call("session/unarchive", jsonOf("sessionId" to key.id, "cwd" to repo.state(key)?.summary?.cwd))
    }

    suspend fun tag(key: ConversationKey, tag: String?) {
        call("session/tag", jsonOf("sessionId" to key.id, "tag" to (tag ?: JSONObject.NULL), "cwd" to repo.state(key)?.summary?.cwd))
        repo.update(key) { it.copy(summary = it.summary.copy(tag = tag?.takeIf { s -> s.isNotBlank() })) }
    }

    /** 会话内热重载插件（含 Prompt Cache 影响检测）、技能与输出风格。 */
    suspend fun reloadPlugins(key: ConversationKey? = null, holdOnCacheImpact: Boolean = true): PluginReloadResult {
        val caps = key?.let { repo.state(it)?.claudeCapabilities }.orEmpty()
        val refuseIfBusy = caps.isEmpty() || "reload_plugins_refuse_if_busy_v1" in caps
        val params = jsonOf("holdOnCacheImpact" to holdOnCacheImpact, "refuseIfBusy" to refuseIfBusy)
        if (key != null && key.id in connected) params.put("sessionId", key.id)
        val res = call("session/reloadPlugins", params)
        val impact = res.optJSONObject("cache_impact")
        return PluginReloadResult(
            held = res.optBoolean("held", false),
            errorCount = res.optInt("error_count", 0),
            pluginCount = res.arr("plugins").length(),
            commandCount = res.arr("commands").length(),
            addedMcps = impact?.arr("mcp_servers_added")?.strings().orEmpty(),
            removedMcps = impact?.arr("mcp_servers_removed")?.strings().orEmpty(),
            lspChange = impact?.str("lsp_tool_change"),
        )
    }

    suspend fun reloadSkills(key: ConversationKey? = null) {
        val params = jsonOf()
        if (key != null && key.id in connected) params.put("sessionId", key.id)
        call("session/reloadSkills", params)
    }

    suspend fun reloadOutputStyles(key: ConversationKey? = null): List<String> {
        val params = jsonOf()
        if (key != null && key.id in connected) params.put("sessionId", key.id)
        val res = call("session/reloadOutputStyles", params)
        val styles = res.arr("output_styles").strings().ifEmpty { res.arr("available_output_styles").strings() }
        if (key != null && styles.isNotEmpty()) repo.update(key) { it.copy(availableOutputStyles = styles) }
        return styles
    }

    suspend fun setMcpPermissionOverride(serverName: String, mode: String?, key: ConversationKey? = null): String? {
        val params = jsonOf("serverName" to serverName, "mode" to (mode ?: JSONObject.NULL))
        if (key != null && key.id in connected) params.put("sessionId", key.id)
        val warn = call("mcp/setPermissionOverride", params).str("warning")
        val bucket = mcpPermissionOverrides.getOrPut(key?.id ?: "*") { java.util.concurrent.ConcurrentHashMap() }
        if (mode == null) bucket.remove(serverName) else bucket[serverName] = mode
        return warn
    }

    suspend fun listPermissionRules(key: ConversationKey? = null): List<String> {
        val params = if (key != null && key.id in connected) jsonOf("sessionId" to key.id) else jsonOf()
        val res = runCatching { call("session/listPermissionRules", params) }.getOrNull() ?: return emptyList()
        return res.arr("rules").let { arr ->
            buildList {
                for (i in 0 until arr.length()) {
                    val el = arr.opt(i)
                    when (el) {
                        is String -> if (el.isNotBlank()) add(el)
                        is JSONObject -> {
                            val parts = listOfNotNull(el.str("behavior"), el.str("rule") ?: el.str("toolName"), el.str("source")).joinToString(" · ")
                            if (parts.isNotBlank()) add(parts)
                        }
                    }
                }
            }
        }
    }

    suspend fun setOutputStyle(key: ConversationKey, style: String) {
        ensureOpen(key)
        call("session/updateSettings", jsonOf("sessionId" to key.id, "source" to "localSettings", "settings" to jsonOf("outputStyle" to style)))
        repo.update(key) { it.copy(outputStyle = style) }
    }

    suspend fun setUltracode(key: ConversationKey, enabled: Boolean) {
        if (key.id in connected) call("session/setUltracode", jsonOf("sessionId" to key.id, "enabled" to enabled))
        repo.update(key) { it.copy(ultracode = enabled) }
    }

    suspend fun addAdditionalDirectory(key: ConversationKey, dir: String) {
        val st = repo.state(key) ?: error("会话不存在")
        check(!st.running) { "请先等待本轮结束后再附加工作区目录" }
        val next = (st.additionalDirectories + dir).distinct()
        runCatching { call("session/close", jsonOf("sessionId" to key.id)) }
        connected -= key.id
        repo.update(key) { it.copy(additionalDirectories = next) }
        repo.notify("已附加工作区目录 $dir（下次发送自动生效）")
    }

    suspend fun mcpServers(key: ConversationKey? = null): List<McpServerSummary> {
        val params = if (key != null && key.id in connected) jsonOf("sessionId" to key.id) else jsonOf()
        return call("mcp/list", params).arr("servers").objects().map { s ->
            val tools = s.optJSONArray("tools")?.length() ?: 0
            val status = s.optString("status", "unknown")
            McpServerSummary(
                name = s.optString("name"),
                status = status,
                toolCount = tools,
                scope = s.str("scope"),
                error = s.str("error"),
                enabled = status != "disabled",
            )
        }
    }

    suspend fun toggleMcpServer(serverName: String, enabled: Boolean, key: ConversationKey? = null) {
        val params = jsonOf("serverName" to serverName, "enabled" to enabled)
        if (key != null && key.id in connected) params.put("sessionId", key.id)
        call("mcp/toggle", params)
    }

    suspend fun reconnectMcpServer(serverName: String, key: ConversationKey? = null) {
        val params = jsonOf("serverName" to serverName)
        if (key != null && key.id in connected) params.put("sessionId", key.id)
        call("mcp/reconnect", params)
    }

    suspend fun agents(key: ConversationKey? = null): List<ClaudeAgentSummary> {
        val params = if (key != null && key.id in connected) jsonOf("sessionId" to key.id) else jsonOf()
        return call("agent/list", params).arr("agents").objects().map { a ->
            ClaudeAgentSummary(a.optString("name"), a.optString("description"), a.str("model"))
        }
    }

    override suspend fun startReview(key: ConversationKey, instructions: String?) {
        val prompt = if (instructions.isNullOrBlank()) {
            "请检查当前工作区的未提交代码改动（git status 与 git diff），重点审查潜在 Bug、边界条件、安全风险和可维护性，给出具体改进建议。"
        } else {
            "请按以下要求进行代码审查：\n$instructions"
        }
        send(key, prompt)
    }

    override suspend fun commands(key: ConversationKey): List<SlashCommand> {
        if (key.id !in connected) return emptyList()
        return call("command/list", jsonOf("sessionId" to key.id)).arr("commands").objects().mapNotNull { cmd ->
            val name = cmd.str("name")?.removePrefix("/") ?: return@mapNotNull null
            SlashCommand(
                name = name,
                description = cmd.str("description") ?: "",
                argumentHint = cmd.str("argumentHint") ?: "",
                aliases = cmd.optJSONArray("aliases")?.strings().orEmpty(),
                builtin = cmd.optBoolean("builtin", false),
            )
        }
    }

    override suspend fun models(key: ConversationKey?): List<ModelOption> = models(key, forceRefresh = false)

    suspend fun models(key: ConversationKey?, forceRefresh: Boolean): List<ModelOption> {
        val customId = if (key == null) settings.state.value.claudeProviderId else repo.state(key)?.providerId
        return modelsForProvider(customId, forceRefresh = forceRefresh, preferredSessionId = key?.id)
    }

    suspend fun modelsForProvider(
        providerId: String?,
        forceRefresh: Boolean = false,
        preferredSessionId: String? = null,
    ): List<ModelOption> {
        val provider = providerId?.let { settings.state.value.provider(it)?.takeIf { p -> p.enabled } ?: return emptyList() }
        val customEfforts = settings.state.value.customReasoningEfforts
        val customTiers = settings.state.value.customServiceTiers
        if (provider != null) {
            val cached = modelCatalogs[providerId].orEmpty()
            return provider.models.map { provider.modelOption(it, cached, customEfforts, customTiers) }
        }
        val session = preferredSessionId?.takeIf { it in connected && repo.state(key(it))?.providerId == null }
            ?: connected.firstOrNull { repo.state(key(it))?.providerId == null }
        val cached = modelCatalogs[null].orEmpty()
        val available = if (session != null) {
            parseClaudeModels(call("model/list", jsonOf("sessionId" to session))).also { modelCatalogs[null] = it }
        } else if (cached.isNotEmpty() && !forceRefresh) {
            cached
        } else {
            try {
                val probeParams = jsonOf(
                    "cwd" to settings.state.value.defaultCwd,
                    "apiKey" to settings.claudeApiKey(),
                    "oauthToken" to settings.claudeOauthToken(),
                    "baseUrl" to settings.state.value.claudeBaseUrl,
                    "refresh" to forceRefresh,
                )
                parseClaudeModels(call("model/list", probeParams)).also { if (it.isNotEmpty()) modelCatalogs[null] = it }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { emptyList() }
        }
        return available
    }

    private fun parseClaudeModels(response: JSONObject): List<ModelOption> =
        response.arr("models").objects().map {
            ModelOption(
                it.getString("value"),
                it.optString("displayName", it.optString("value")),
                it.optString("description"),
                efforts = it.arr("supportedEffortLevels").strings(),
                resolvedModel = it.str("resolvedModel"),
                supportsFastMode = it.optBoolean("supportsFastMode"),
                supportsAutoMode = it.optBoolean("supportsAutoMode"),
            )
        }

    fun notifyAccountChanged() {
        modelCatalogs.remove(null)
    }

    suspend fun reconcileOfficialSessionModelsAfterAccountSwitch() {
        modelCatalogs.remove(null)
        val fresh = runCatching { modelsForProvider(null, forceRefresh = true) }.getOrDefault(emptyList())
        if (fresh.isEmpty()) return
        repo.conversations.value.forEach { (key, state) ->
            if (key.engine != kind || state.providerId != null || state.running) return@forEach
            val updated = reconcileOfficialConversationModelAfterAccountSwitch(
                state = state,
                newModels = fresh,
                forceAdoptDefault = true,
            ) ?: return@forEach
            repo.update(key) { st -> if (st.providerId != null || st.running) st else updated }
            repo.persistOptions(key)
            repo.invalidateSnapshot(key)
        }
    }

    override suspend fun setProvider(key: ConversationKey, providerId: String?, model: String?): ConversationKey {
        check(repo.state(key)?.running != true) { "请先结束当前任务再切换服务商" }
        val targetProvider = providerId?.let {
            val p = settings.state.value.provider(it) ?: error("所选自定义服务商不存在")
            require(p.enabled) { "服务商「${p.name}」已停用，请先启用" }
            p
        }
        val nextModel = model?.takeIf { it.isNotBlank() } ?: targetProvider?.models?.firstOrNull()
        require(targetProvider == null || nextModel != null) { "请填写目标服务商的模型 ID" }
        if (targetProvider != null) repo.syncProvidersNow()
        // 旧进程持有原服务商凭据；确认关闭后才写入新绑定。
        check(releaseIdle(key)) { "请先结束当前任务再切换服务商" }
        settings.setClaudeSessionProvider(key.id, providerId)
        val nextWin = inferModelContextWindow(nextModel)
        repo.update(key) {
            it.copy(
                providerId = providerId,
                model = nextModel,
                effort = null,
                fastMode = null,
                permissionMode = if (it.permissionMode == "auto") "default" else it.permissionMode,
                tokenUsage = it.tokenUsage?.let { u -> if (nextWin != null) u.copy(contextWindow = nextWin) else u },
            )
        }
        return key
    }

    override suspend fun setModel(key: ConversationKey, model: String?) {
        check(repo.state(key)?.running != true) { "请先结束当前任务再切换模型" }
        val isCustom = repo.state(key)?.providerId != null
        var switchedLive = false
        if (!isCustom && key.id in connected) {
            switchedLive = runCatching {
                call("session/setModel", JSONObject().put("sessionId", key.id).put("model", model ?: JSONObject.NULL))
                true
            }.getOrDefault(false)
        }
        if (!switchedLive) {
            check(releaseIdle(key)) { "请先结束当前任务再切换模型" }
        }
        val nextWin = inferModelContextWindow(model)
        repo.update(key) {
            it.copy(
                model = model,
                effort = null,
                fastMode = null,
                permissionMode = if (it.permissionMode == "auto") "default" else it.permissionMode,
                tokenUsage = it.tokenUsage?.let { u -> if (nextWin != null) u.copy(contextWindow = nextWin) else u },
            )
        }
    }

    override suspend fun setEffort(key: ConversationKey, effort: String?) {
        val current = repo.state(key)
        val allowed = models(key).selectedModel(current?.model)?.reasoningEfforts().orEmpty()
        require(effort == null || effort in allowed) { "当前模型不支持所选推理强度" }
        val previous = current?.effort
        val claudeNative = setOf("low", "medium", "high", "xhigh", "max")
        val needsGatewayUrlChange = current?.providerId != null &&
            ((effort != null && effort !in claudeNative) || (previous != null && previous !in claudeNative))
        repo.update(key) { it.copy(effort = effort) }
        try {
            if (key.id in connected) {
                if (needsGatewayUrlChange) {
                    if (current.running) {
                        repo.notify("自定义推理强度已保存，将在下一轮生效")
                    } else {
                        releaseIdle(key)
                    }
                } else {
                    val res = call("session/setEffort", JSONObject().put("sessionId", key.id).put("effort", effort ?: JSONObject.NULL))
                    if (res.optBoolean("reopenRequired", false)) {
                        if (current?.running == true) repo.notify("自定义推理强度已保存，将在下一轮生效")
                        else releaseIdle(key)
                    }
                }
            }
        } catch (cancel: CancellationException) {
            repo.update(key) { it.copy(effort = previous) }
            throw cancel
        } catch (e: Exception) {
            repo.update(key) { it.copy(effort = previous) }
            throw e
        }
    }

    suspend fun setReasoningSummary(key: ConversationKey, summary: String) {
        require(summary in setOf("auto", "detailed", "highlights", "none")) { "Claude Code 仅支持默认、显示、要点或隐藏推理摘要" }
        val display: Any = when (summary) {
            "none" -> "omitted"
            "detailed" -> "summarized"
            "highlights" -> "highlights"
            else -> JSONObject.NULL
        }
        if (key.id in connected) call("session/setThinkingDisplay", JSONObject().put("sessionId", key.id).put("display", display))
        repo.update(key) { it.copy(reasoningSummary = summary) }
    }

    suspend fun setFastMode(key: ConversationKey, enabled: Boolean?) {
        require(enabled != true || models(key).selectedModel(repo.state(key)?.model)?.supportsFastMode == true) { "当前模型不支持快速模式" }
        if (key.id in connected) call("session/setFastMode", jsonOf("sessionId" to key.id).put("enabled", enabled ?: JSONObject.NULL))
        repo.update(key) { it.copy(fastMode = enabled) }
    }

    suspend fun setWebSearch(key: ConversationKey, mode: String?) {
        require(mode == null || mode in CLAUDE_WEB_SEARCH_MODES) { "Claude 网页搜索仅支持默认、关闭或实时" }
        if (key.id in connected) call("session/setWebSearch", jsonOf("sessionId" to key.id).put("mode", mode ?: JSONObject.NULL))
        repo.update(key) { it.copy(webSearch = mode) }
    }

    private fun blockText(content: Any?): String = toolValueText(content)

    private fun toolItem(block: JSONObject, live: Boolean): TimelineItem {
        val id = block.optString("id")
        val input = block.optJSONObject("input") ?: JSONObject()
        return when (block.optString("name")) {
            "Bash" -> {
                if (live) commandStartedAt.putIfAbsent(id, System.currentTimeMillis())
                TimelineItem.CommandRun(id, input.optString("command"), null, "", null, ItemStatus.RUNNING)
            }
            "Edit", "MultiEdit", "Write", "NotebookEdit" -> TimelineItem.FileEdit(id, fileDiffs(block.optString("name"), input), ItemStatus.RUNNING)
            "show_widget", "visualize", "render_artifact", "create_artifact", "Artifact" ->
                TimelineItem.ToolCall(id, block.optString("name"), input.toString(), null, ItemStatus.RUNNING)
            else -> TimelineItem.ToolCall(id, block.optString("name"), input.pretty(), null, ItemStatus.RUNNING)
        }
    }

    /** 从 Claude 编辑类工具的输入生成 diff 预览。 */
    private fun fileDiffs(tool: String, input: JSONObject): List<FileDiff> {
        val path = input.optString("file_path").ifBlank { input.optString("notebook_path") }
        return when (tool) {
            "Write" -> listOf(FileDiff(path, "add", unifiedDiff(path, "", input.optString("content"))))
            "Edit" -> listOf(FileDiff(path, "update", unifiedDiff(path, input.optString("old_string"), input.optString("new_string"))))
            "MultiEdit" -> input.arr("edits").objects().map { FileDiff(path, "update", unifiedDiff(path, it.optString("old_string"), it.optString("new_string"))) }
            "NotebookEdit" -> listOf(FileDiff(path, input.str("edit_mode") ?: "update", unifiedDiff(path, "", input.optString("new_source"))))
            else -> emptyList()
        }
    }

    private fun handleMessage(key: ConversationKey, message: JSONObject, live: Boolean) {
        // 子代理内部的消息不进入主时间线，但直连模式仍需将其模型请求的真实 Token 逐条记入用量账本。
        val isSubagentMsg = !message.isNull("parent_tool_use_id") && message.has("parent_tool_use_id")
        if (isSubagentMsg) {
            if (live && message.optString("type") == "assistant") {
                val body = message.optJSONObject("message")
                val usage = body?.optJSONObject("usage")
                if (body != null && usage != null) {
                    recordClaudeAssistantUsage(key, body, usage, isSubagent = true)
                }
            }
            return
        }
        when (message.optString("type")) {
            "system" -> when (message.optString("subtype")) {
                "init" -> {
                    applyInitMetadata(key, message)
                    message.str("model")?.let { model -> repo.update(key) { it.copy(model = model) } }
                    message.str("permissionMode")?.takeIf { it in CLAUDE_PERMISSION_MODES }?.let { pm ->
                        repo.update(key) { it.copy(permissionMode = pm) }
                    }
                    message.str("effort")?.takeIf { it.isNotBlank() }?.let { eff ->
                        repo.update(key) { if (it.effort == null) it.copy(effort = eff) else it }
                    }
                    message.arr("mcp_servers").objects().firstOrNull { it.optString("name") == "galiais" }?.let { server ->
                        android.util.Log.i("GALIAIS", "Claude 委派 MCP 状态：" + server.optString("status"))
                        if (live && server.optString("status") != "connected")
                            repo.upsertItem(key, TimelineItem.Notice("mcp-galiais-${key.id}", "跨 Agent 委派工具未能启动（${server.optString("status")}）", error = true))
                    }
                    if (live) {
                        val errs = repo.state(key)?.claudePluginErrors.orEmpty()
                        if (errs.isNotEmpty()) {
                            repo.upsertItem(key, TimelineItem.Notice("claude-plugin-errs-${key.id}", "部分 Claude 插件加载异常：${errs.take(3).joinToString("；")}", error = true))
                        }
                    }
                }
                "status" -> {
                    message.str("permissionMode")?.takeIf { it in CLAUDE_PERMISSION_MODES }?.let { pm ->
                        repo.update(key) { it.copy(permissionMode = pm) }
                    }
                    if (live) {
                        when (message.str("status")) {
                            "compacting" -> {
                                repo.update(key) { it.copy(focusText = "正在自动压缩上下文…") }
                                repo.upsertItem(key, TimelineItem.Notice("compacting-${key.id}", "正在自动压缩上下文…"))
                            }
                            "requesting" -> repo.update(key) { it.copy(focusText = "等待模型响应…") }
                        }
                        if (message.has("compact_result") && !message.isNull("compact_result")) {
                            formatClaudeCompactResultNotice(message)?.let { (text, isErr) ->
                                val cid = message.str("uuid") ?: newId()
                                repo.upsertItem(key, TimelineItem.Notice("compact-$cid", text, error = isErr))
                            }
                        }
                    }
                }
                "permission_denied" -> if (live) {
                    val tool = message.optString("tool_name", "工具")
                    val reasonType = when (message.str("decision_reason_type")) {
                        "classifier" -> "AI 自动审校拦截"
                        "rule" -> "权限规则拦截"
                        "mode" -> "当前权限模式拦截"
                        else -> "权限拦截"
                    }
                    val detail = message.str("decision_reason")?.take(140)?.let { "：$it" } ?: ""
                    repo.upsertItem(key, TimelineItem.Notice("denied-${message.optString("tool_use_id", newId())}", "$reasonType（$tool）$detail", error = true))
                }
                "compact_boundary" -> {
                    val meta = message.optJSONObject("compact_metadata")
                    val triggerLabel = if (meta?.optString("trigger") == "auto") "上下文已自动压缩" else "上下文已压缩"
                    val pre = meta?.optLong("pre_tokens", 0L) ?: 0L
                    val post = meta?.optLong("post_tokens", 0L) ?: 0L
                    fun fmtK(n: Long) = if (n >= 1000L) "%.1fk".format(n / 1000.0) else n.toString()
                    val label = when {
                        pre > 0L && post > 0L -> "$triggerLabel（${fmtK(pre)} → ${fmtK(post)} tokens）"
                        pre > 0L -> "$triggerLabel（压缩前 ${fmtK(pre)} tokens）"
                        else -> triggerLabel
                    }
                    repo.upsertItem(key, TimelineItem.Notice(message.optString("uuid", newId()), label))
                    if (post > 0L) {
                        repo.update(key) { st ->
                            val prev = st.tokenUsage
                            st.copy(tokenUsage = TokenUsage(
                                totalTokens = post,
                                inputTokens = post,
                                cachedInputTokens = 0L,
                                outputTokens = 0L,
                                contextWindow = prev?.contextWindow ?: inferModelContextWindow(st.model),
                                sessionTotalTokens = prev?.sessionTotalTokens ?: sessionCumulativeTokens[key.id],
                            ))
                        }
                    }
                    if (live && key.id in connected) {
                        repo.scope.launch { runCatching { refreshContextUsage(key) } }
                    }
                }
                "background_tasks_changed" -> {
                    val bgMap = taskBackgroundedById.getOrPut(key.id) { mutableMapOf() }
                    val toolMap = taskToolUseIdByTask.getOrPut(key.id) { mutableMapOf() }
                    val newlyBgTools = mutableSetOf<String>()
                    val liveTasks = message.optJSONArray("tasks")?.objects().orEmpty()
                        .filterNot { it.optBoolean("ambient", false) }
                        .filter { !it.has("is_backgrounded") || it.optBoolean("is_backgrounded", true) }
                        .mapNotNull { t ->
                            val tid = t.str("task_id") ?: return@mapNotNull null
                            bgMap[tid] = true
                            t.str("tool_use_id")?.takeIf { it.isNotBlank() }?.let { tuid ->
                                toolMap[tid] = tuid
                                newlyBgTools += tuid
                            }
                            BackgroundTaskEntry(
                                id = tid,
                                label = t.str("description")?.takeIf { it.isNotBlank() } ?: t.str("subagent_type") ?: t.str("task_type") ?: "后台任务",
                                command = t.str("subagent_type") ?: t.str("task_type") ?: "",
                                status = canonicalClaudeTaskStatus(t.str("status") ?: "running"),
                                cwd = repo.state(key)?.summary?.cwd,
                            )
                        }
                    repo.update(key) { st ->
                        val finished = st.backgroundTasks.filter { it.status != "running" && it.status != "in_progress" }
                        val liveIds = liveTasks.mapTo(mutableSetOf()) { it.id }
                        st.copy(
                            backgroundTasks = (finished.filterNot { it.id in liveIds } + liveTasks).takeLast(20),
                            claudeBackgroundedToolIds = if (newlyBgTools.isEmpty()) st.claudeBackgroundedToolIds else st.claudeBackgroundedToolIds + newlyBgTools,
                        )
                    }
                }
                "api_retry" -> if (live) {
                    evictUncommittedStreamItems(key, focusText = formatClaudeApiRetryFocus(message))
                }
                "model_refusal_fallback" -> {
                    val retracted = message.optJSONArray("retracted_message_uuids")?.strings().orEmpty()
                    if (live && retracted.isNotEmpty()) {
                        retractClaudeMessageUuids(key, retracted)
                    }
                    if (live) {
                        val fallbackModel = message.str("fallback_model")?.takeIf { it.isNotBlank() }
                        val scope = message.str("scope")
                        if (fallbackModel != null && scope != "local") {
                            repo.update(key) { it.copy(model = fallbackModel) }
                        }
                        val dir = message.str("direction")
                        if (dir == "retry" || dir == "sticky") {
                            val reqId = message.str("request_id")?.takeIf { it.isNotBlank() } ?: message.str("uuid") ?: newId()
                            val label = fallbackModel?.let { "已自动切换至备用模型 $it 重试" } ?: "模型触发策略回退并自动重试"
                            repo.upsertItem(key, TimelineItem.Notice("refusal-fallback-$reqId", label))
                        }
                    }
                }
                "model_refusal_no_fallback" -> if (live) {
                    evictUncommittedStreamItems(key, focusText = null)
                    val reqId = message.str("request_id") ?: message.str("uuid") ?: newId()
                    repo.upsertItem(key, TimelineItem.Notice("refusal-nofb-$reqId", formatClaudeRefusalNoFallbackNotice(message), error = true))
                }
                "local_command_output" -> {
                    val outText = (message.str("content") ?: message.str("output") ?: message.str("text"))?.trim().orEmpty()
                    if (outText.isNotBlank()) {
                        val cid = message.str("uuid") ?: "cmd-out-${newId()}"
                        repo.upsertItem(key, TimelineItem.Notice(cid, outText.take(3000)))
                    }
                }
                "commands_changed" -> if (live) {
                    // 动态命令表变更；下次打开 `/` 面板时拉取最新命令
                }
                "thinking_tokens" -> if (live) {
                    val n = message.optLong("thinking_tokens", message.optLong("tokens", 0L))
                    if (n > 0L) repo.update(key) { it.copy(focusText = "深度思考中（${n} tokens）…") }
                }
                "notification" -> if (live) {
                    val body = listOfNotNull(message.str("title"), message.str("message") ?: message.str("body")).joinToString("：").trim()
                    if (body.isNotBlank()) repo.upsertItem(key, TimelineItem.Notice("notif-${message.str("uuid") ?: newId()}", body.take(240)))
                }
                "memory_recall" -> if (live) {
                    val files = message.optJSONArray("files")?.strings().orEmpty()
                    if (files.isNotEmpty()) {
                        val names = files.take(3).joinToString("、") { it.substringAfterLast('/') }
                        repo.update(key) { it.copy(focusText = "已召回记忆：$names") }
                    }
                }
                "session_writes_lost" -> if (live) {
                    val err = message.str("error") ?: message.str("reason") ?: "磁盘写入失败（可能空间不足）"
                    repo.upsertItem(key, TimelineItem.Notice("writes-lost-${key.id}", "警告：Claude 会话记录落盘失败（$err）", error = true))
                }
                "worker_shutting_down" -> if (live) {
                    val reason = message.str("reason")?.takeIf { it.isNotBlank() }?.let { "（$it）" } ?: ""
                    repo.upsertItem(key, TimelineItem.Notice("worker-shutdown-${newId()}", "Claude 运行工作进程正在关闭$reason"))
                }
                "hook_started" -> if (live) {
                    val hName = message.str("hook_name") ?: message.str("hook_event") ?: "Hook"
                    repo.update(key) { it.copy(focusText = "执行 Hook：$hName…") }
                }
                "hook_response" -> if (live) {
                    val outcome = message.str("outcome")?.lowercase().orEmpty()
                    val hName = message.str("hook_name") ?: message.str("hook_event") ?: "Hook"
                    val err = (message.str("stderr") ?: message.str("output") ?: "").trim().take(160)
                    if (outcome in setOf("error", "failed", "blocked") || message.optInt("exit_code", 0) != 0) {
                        repo.upsertItem(key, TimelineItem.Notice("claude-hook-${message.str("hook_id") ?: newId()}", "Claude Hook「$hName」异常" + if (err.isNotBlank()) "：$err" else "", error = true))
                    }
                }
                "task_started", "task_updated", "task_progress", "task_notification" -> {
                    if (message.optBoolean("ambient", false)) return
                    val taskId = message.str("task_id") ?: message.str("taskId") ?: message.str("id") ?: return
                    val runId = message.str("run_id")?.takeIf { it.isNotBlank() }
                    if (runId != null) {
                        val map = lastRunIdByTask.getOrPut(key.id) { mutableMapOf() }
                        val prevRun = map[taskId]
                        if (prevRun != null && runId < prevRun) return
                        map[taskId] = runId
                    }
                    val patch = message.optJSONObject("patch")
                    val subtype = message.optString("subtype")
                    val bgMap = taskBackgroundedById.getOrPut(key.id) { mutableMapOf() }
                    val toolMap = taskToolUseIdByTask.getOrPut(key.id) { mutableMapOf() }
                    val toolUseId = (message.str("tool_use_id") ?: patch?.str("tool_use_id"))
                        ?.takeIf { it.isNotBlank() }
                        ?.also { toolMap[taskId] = it }
                        ?: toolMap[taskId]
                    val taskAgentId = (message.str("agent_id") ?: message.str("agentId")
                        ?: patch?.str("agent_id") ?: patch?.str("agentId")
                        ?: taskId.takeIf {
                            val tt = (message.str("task_type") ?: patch?.str("task_type"))?.lowercase().orEmpty()
                            "agent" in tt || "subagent" in tt
                        })?.takeIf(String::isNotBlank)
                    if (toolUseId != null && taskAgentId != null) recordSubagentLink(key.id, toolUseId, taskAgentId)
                    val currentState = repo.state(key)
                    val currentBgToolIds = currentState?.claudeBackgroundedToolIds.orEmpty()
                    val alreadyInBgList = currentState?.backgroundTasks?.any { it.id == taskId } == true
                    val explicitBg: Boolean? = when {
                        patch != null && patch.has("is_backgrounded") && !patch.isNull("is_backgrounded") ->
                            patch.optBoolean("is_backgrounded")
                        message.has("is_backgrounded") && !message.isNull("is_backgrounded") ->
                            message.optBoolean("is_backgrounded")
                        else -> null
                    }
                    if (explicitBg != null) {
                        bgMap[taskId] = explicitBg
                    } else if (subtype == "task_started" && taskId !in bgMap) {
                        val taskType = message.str("task_type")?.lowercase()
                        bgMap[taskId] = (!toolUseId.isNullOrBlank() && toolUseId in currentBgToolIds) ||
                            (taskType != null && taskType != "local_bash")
                    }
                    val isBackgroundTask = resolveClaudeTaskIsBackgrounded(
                        subtype = subtype,
                        message = message,
                        knownBackgrounded = bgMap[taskId],
                        inBackgroundList = alreadyInBgList,
                        toolUseId = toolUseId,
                        backgroundedToolIds = currentBgToolIds,
                    )
                    if (isBackgroundTask) bgMap[taskId] = true

                    val desc = patch?.str("description")
                        ?: message.str("description")
                        ?: message.str("summary")
                        ?: message.str("title")
                        ?: message.str("task_type")
                        ?: currentState?.backgroundTasks?.firstOrNull { it.id == taskId }?.label
                        ?: "后台任务"
                    val cmd = message.str("command")
                        ?: message.str("last_tool_name")
                        ?: message.str("tool_name")
                        ?: currentState?.backgroundTasks?.firstOrNull { it.id == taskId }?.command
                        ?: ""
                    val previousStatus = currentState?.backgroundTasks?.firstOrNull { it.id == taskId }?.status
                    val reportedStatus = when (subtype) {
                        "task_started" -> "running"
                        "task_updated" -> patch?.str("status") ?: message.str("status")
                            ?: previousStatus ?: "running"
                        "task_progress" -> message.str("status") ?: "running"
                        else -> message.str("status") ?: "completed"
                    }
                    val nextStatus = if (subtype != "task_started" && previousStatus == "stopped") "stopped"
                        else canonicalClaudeTaskStatus(reportedStatus)
                    val settledStatus = claudeTaskStatus(nextStatus)
                    if (isBackgroundTask) {
                        repo.update(key) { st ->
                            val prevList = st.backgroundTasks
                            val entry = BackgroundTaskEntry(
                                id = taskId,
                                label = desc,
                                command = cmd,
                                status = nextStatus,
                                cwd = message.str("output_file") ?: st.summary.cwd,
                            )
                            val updated = if (prevList.any { it.id == taskId }) {
                                prevList.map { if (it.id == taskId) entry else it }
                            } else prevList + entry
                            val nextBgToolIds = if (!toolUseId.isNullOrBlank()) st.claudeBackgroundedToolIds + toolUseId else st.claudeBackgroundedToolIds
                            st.copy(backgroundTasks = updated.takeLast(20), claudeBackgroundedToolIds = nextBgToolIds)
                        }
                    }
                    if (subtype == "task_notification" || settledStatus == ItemStatus.DECLINED) {
                        val rawSummary = message.str("summary")?.trim()?.takeIf { it.isNotBlank() } ?: desc
                        val durMs = message.optJSONObject("usage")?.optLong("duration_ms", -1L)?.takeIf { it >= 0L }
                            ?: message.optLong("duration_ms", -1L).takeIf { it >= 0L }
                        val isErr = settledStatus == ItemStatus.FAILED
                        if (!toolUseId.isNullOrBlank()) {
                            val existing = repo.findItem(key, toolUseId)
                            if (existing != null) {
                                val elapsed = commandStartedAt.remove(toolUseId)?.let { (System.currentTimeMillis() - it).coerceAtLeast(0L) }
                                repo.upsertItem(key, existing.settleClaudeTask(settledStatus, message.claudeExitCode(), durMs ?: elapsed))
                            }
                        }
                        // 仅对真正转入后台运行的任务记录轨迹通知；前景命令本身已有完整 CommandRun 行，不再重复误报「后台任务已失败」。
                        if (subtype == "task_notification" && live && isBackgroundTask && !message.optBoolean("skip_transcript", false)) {
                            val durSuffix = durMs?.takeIf { it >= 1000L }?.let { "（${it / 1000}s）" } ?: ""
                            val restartSuffix = if (message.str("reason") == "worker_restart") "（工作进程重启）" else ""
                            val statusWord = when (settledStatus) {
                                ItemStatus.FAILED -> "失败"
                                ItemStatus.DECLINED -> "已停止"
                                else -> "完成"
                            }
                            val noticeTitle = if (statusWord == "已停止") "后台任务$statusWord$restartSuffix$durSuffix" else "后台任务已$statusWord$restartSuffix$durSuffix"
                            repo.upsertItem(key, TimelineItem.Notice("task-$taskId", "$noticeTitle：$rawSummary", error = isErr))
                        }
                    }
                }
            }
            "conversation_reset" -> {
                streaming.remove(key.id)
                uncommittedStreamMsgIds.remove(key.id)
                streamToolIdsByBlock.remove(key.id)
                claudeUuidToItemIds.remove(key.id)
                claudeTasks.remove(key.id)
                lastRunIdByTask.remove(key.id)
                taskBackgroundedById.remove(key.id)
                taskToolUseIdByTask.remove(key.id)
                subagentIdByToolUse.remove(key.id)
                sessionCumulativeTokens.remove(key.id)
                lastBilledCumulativeCostUsd.remove(key.id)
                if (live) {
                    val trigger = when (message.str("trigger")) {
                        "clear" -> "（/clear）"
                        "plan_mode_exit" -> "（退出计划模式并清空上下文）"
                        "fresh_session" -> "（进入全新实现会话）"
                        "onboarding" -> "（引导初始化）"
                        else -> ""
                    }
                    val newConvId = message.str("new_conversation_id")?.takeIf { it.isNotBlank() }
                    repo.update(key) { st ->
                        st.copy(
                            items = listOf(TimelineItem.Notice("reset-" + (message.str("uuid") ?: newId()), "对话上下文已重置$trigger")),
                            tokenUsage = null,
                            plan = emptyList(),
                            planExplanation = null,
                            focusText = null,
                            backgroundTasks = emptyList(),
                            claudeBackgroundedToolIds = emptySet(),
                            remoteSessionId = newConvId ?: st.remoteSessionId,
                            summary = if (message.str("trigger") == "clear") st.summary.copy(title = "新会话", preview = "") else st.summary,
                        )
                    }
                }
            }
            "tool_progress" -> if (live) {
                val tName = message.str("tool_name") ?: "工具"
                val elapsed = message.optDouble("elapsed_time_seconds", Double.NaN).takeIf { !it.isNaN() && it >= 1.0 }
                    ?.let { "（${it.toInt()}s）" } ?: ""
                repo.update(key) { it.copy(focusText = "执行 $tName$elapsed…") }
            }
            "tool_use_summary" -> if (live) {
                val sum = message.str("summary")?.takeIf { it.isNotBlank() }
                if (sum != null) repo.update(key) { it.copy(focusText = sum.take(100)) }
            }
            "rate_limit_event" -> if (live) {
                formatClaudeRateLimitEventNotice(message)?.let { (text, isErr) ->
                    val info = message.optJSONObject("rate_limit_info")
                    val rid = message.str("uuid") ?: info?.str("rateLimitType") ?: info?.str("rate_limit_type") ?: "rl"
                    repo.upsertItem(key, TimelineItem.Notice("claude-rl-$rid", text, error = isErr))
                    if (isErr) repo.update(key) { it.copy(focusText = text) }
                }
            }
            "tombstone" -> if (live) {
                val targetUuid = message.optJSONObject("message")?.str("uuid") ?: message.str("uuid")
                if (!targetUuid.isNullOrBlank()) retractClaudeMessageUuids(key, listOf(targetUuid))
            }
            "stream_event" -> if (live) onStream(key, message, message.optJSONObject("event") ?: return)
            "assistant" -> {
                if (live) {
                    val supersedes = message.optJSONArray("supersedes")?.strings().orEmpty()
                    if (supersedes.isNotEmpty()) retractClaudeMessageUuids(key, supersedes)
                    clearTransientNetworkFocusIfPresent(repo, key)
                    repo.finishStreamingItems(key)
                }
                val body = message.optJSONObject("message") ?: return
                body.optJSONObject("usage")?.let { u ->
                    updateClaudeUsage(key, u)
                    if (live) recordClaudeAssistantUsage(key, body, u, isSubagent = false)
                }
                val messageId = body.optString("id", message.optString("uuid"))
                val msgUuid = message.str("uuid")
                val isAborted = message.optBoolean("aborted", false)
                val isApiErr = isClaudeApiErrorMessage(message)
                if (messageId.isNotBlank() && !isAborted) {
                    val committedSet = committedAssistantMsgIds.getOrPut(key.id) { mutableSetOf() }
                    if (committedSet.size > 128) committedSet.clear()
                    committedSet.add(messageId)
                    uncommittedStreamMsgIds[key.id]?.remove(messageId)
                    streamToolIdsByBlock[key.id]?.remove(messageId)
                }
                if (isApiErr) {
                    // Claude SDK 的 API 报错会先以合成 assistant 文本发出、紧接着再发 result(is_error=true)；
                    // 实时阶段不在正文重复渲染普通助手气泡，统一交由 result 渲染唯一完整的红色错误提示卡片。
                    if (live) {
                        if (messageId.isNotBlank()) {
                            val prefix = "$messageId:"
                            repo.update(key) { st ->
                                val filtered = st.items.filterNot { it is TimelineItem.AgentMessage && it.id.startsWith(prefix) }
                                if (filtered.size == st.items.size) st else st.copy(items = filtered)
                            }
                        }
                    } else {
                        body.arr("content").objects().forEachIndexed { index, block ->
                            if (block.optString("type") == "text") {
                                val txt = block.optString("text")
                                if (txt.isNotBlank()) repo.upsertItem(key, TimelineItem.Notice("$messageId:$index", txt, error = true))
                            }
                        }
                    }
                    return
                }
                body.arr("content").objects().forEachIndexed { index, block ->
                    val id = "$messageId:$index"
                    when (block.optString("type")) {
                        "text" -> {
                            repo.upsertItem(key, TimelineItem.AgentMessage(id, block.optString("text"), aborted = isAborted))
                            if (live) recordClaudeUuidItem(key.id, msgUuid, id)
                        }
                        "thinking" -> block.str("thinking")?.takeIf { it.isNotBlank() }?.let { thinkingText ->
                            val prev = repo.findItem(key, id) as? TimelineItem.Reasoning
                            val now = System.currentTimeMillis()
                            repo.upsertItem(key, TimelineItem.Reasoning(
                                id = id,
                                text = thinkingText,
                                streaming = false,
                                startedAtMs = prev?.startedAtMs,
                                completedAtMs = prev?.completedAtMs ?: if (live) now else null,
                            ))
                            if (live) recordClaudeUuidItem(key.id, msgUuid, id)
                        }
                        "tool_use" -> {
                            val tName = block.optString("name")
                            val tInput = block.optJSONObject("input")
                            val toolUseId = block.optString("id")
                            when {
                                tName in CLAUDE_PLAN_TOOLS && tInput != null -> {
                                    claudeTasks.getOrPut(key.id) { ClaudePlanTracker(repo.state(key)?.plan.orEmpty()) }
                                        .toolUse(toolUseId, tName, tInput)
                                }
                                tName == "EnterPlanMode" -> {
                                    repo.update(key) { it.copy(permissionMode = "plan") }
                                }
                                tName == "ExitPlanMode" -> {
                                    val planMd = tInput?.str("plan") ?: latestPlanFile[key.id]?.second
                                    val planPath = tInput?.str("planFilePath") ?: latestPlanFile[key.id]?.first
                                    if (!planMd.isNullOrBlank()) {
                                        repo.upsertItem(key, TimelineItem.Plan(
                                            id = "claude-plan-${toolUseId.ifBlank { id }}",
                                            text = planMd,
                                            title = extractPlanTitle(planMd, planPath),
                                            filePath = planPath,
                                            status = if (live) ItemStatus.RUNNING else ItemStatus.COMPLETED,
                                            requestFeedback = live,
                                            artifactType = "implementation_plan",
                                        ))
                                    }
                                    // 不在此处提前改回 permissionMode，待用户批准 ExitPlanMode 审批卡或 CLI 发 system/status 后再切换
                                }
                                tName in setOf("Write", "Edit") && tInput != null -> {
                                    val path = tInput.str("file_path") ?: tInput.str("path")
                                    if (!path.isNullOrBlank() && isClaudePlanFile(path)) {
                                        val updatedContent = tInput.str("content") ?: run {
                                            val oldStr = tInput.str("old_string")
                                            val newStr = tInput.str("new_string")
                                            val prev = latestPlanFile[key.id]?.takeIf { it.first == path }?.second
                                            when {
                                                prev != null && oldStr != null && newStr != null -> {
                                                    if (tInput.optBoolean("replace_all", false)) prev.replace(oldStr, newStr)
                                                    else prev.replaceFirst(oldStr, newStr)
                                                }
                                                !newStr.isNullOrBlank() && prev == null -> newStr
                                                else -> null
                                            }
                                        }
                                        if (!updatedContent.isNullOrBlank()) {
                                            latestPlanFile[key.id] = path to updatedContent
                                            repo.upsertItem(key, TimelineItem.Plan(
                                                id = "claude-plan-file-${path.hashCode()}",
                                                text = updatedContent,
                                                title = extractPlanTitle(updatedContent, path),
                                                filePath = path,
                                                status = if (live) ItemStatus.RUNNING else ItemStatus.COMPLETED,
                                                requestFeedback = live,
                                                artifactType = "implementation_plan",
                                            ))
                                        }
                                    }
                                }
                            }
                            if (tName == "mcp__galiais__$DELEGATE_TO_CODEX" || tName == "mcp__galiais__delegate_to_agent" || tName == "mcp__galiais__delegate_start") {
                                val targetId = tInput?.str("agent_id")?.takeIf { it.isNotBlank() } ?: "codex"
                                if (!live) repo.upsertItem(key, TimelineItem.Delegation(
                                    id = toolUseId,
                                    target = EngineKind.of(targetId),
                                    task = tInput?.optString("task") ?: "",
                                    child = null,
                                    result = null,
                                    status = ItemStatus.COMPLETED,
                                    description = tInput?.str("description"),
                                    model = tInput?.str("model"),
                                    effort = tInput?.str("effort"),
                                    resumed = !tInput?.str("resume_session_id").isNullOrBlank(),
                                ))
                            } else if (tName !in CLAUDE_PLAN_TOOLS) {
                                if (live && toolUseId.isNotBlank() && tInput?.optBoolean("run_in_background", false) == true) {
                                    repo.update(key) { st ->
                                        if (toolUseId in st.claudeBackgroundedToolIds) st
                                        else st.copy(claudeBackgroundedToolIds = st.claudeBackgroundedToolIds + toolUseId)
                                    }
                                }
                                repo.upsertItem(key, toolItem(block, live).preserveToolDetails(repo.findItem(key, toolUseId), preserveStatus = true))
                                if (live && toolUseId.isNotBlank()) recordClaudeUuidItem(key.id, msgUuid, toolUseId)
                            }
                        }
                    }
                }
                if (live) {
                    repo.update(key) { st ->
                        val deduped = deduplicateTurnReasoningAndReplies(st.items)
                        if (deduped === st.items) st else st.copy(items = deduped)
                    }
                }
            }
            "user" -> {
                val body = message.optJSONObject("message") ?: return
                val content = body.opt("content")
                val resultAgentId = extractClaudeToolUseResultAgentId(message)
                claudeUserMessage(message)?.takeUnless { isSyntheticNetworkContinuationPrompt(it.text) }
                    ?.let { u ->
                        repo.upsertItem(key, u)
                        if (live) recordClaudeUuidItem(key.id, message.str("uuid"), u.id)
                    }
                val blocks = (content as? JSONArray)?.objects() ?: return
                for (result in blocks.filter { it.optString("type") == "tool_result" }) {
                    val output = blockText(result.opt("content"))
                    val status = if (result.optBoolean("is_error")) ItemStatus.FAILED else ItemStatus.COMPLETED
                    val toolUseId = result.optString("tool_use_id")
                    if (resultAgentId != null) recordSubagentLink(key.id, toolUseId, resultAgentId)
                    val tasks = claudeTasks[key.id]
                    if (tasks?.toolResult(toolUseId, output, result.optBoolean("is_error")) == true) {
                        repo.update(key) { it.copy(plan = tasks.steps, planExplanation = if (tasks.steps.isEmpty()) null else "Claude Code 任务清单") }
                    }
                    val existing = repo.findItem(key, toolUseId) ?: continue
                    repo.upsertItem(key, when (existing) {
                        is TimelineItem.CommandRun -> {
                            val dur = commandStartedAt.remove(existing.id)?.let { (System.currentTimeMillis() - it).coerceAtLeast(0L) }
                            existing.copy(
                                output = output.takeLast(200_000),
                                status = existing.status.afterClaudeResult(status),
                                exitCode = result.str("exit_code")?.toIntOrNull() ?: existing.exitCode,
                                durationMs = dur ?: existing.durationMs,
                            )
                        }
                        is TimelineItem.FileEdit -> existing.copy(status = status)
                        is TimelineItem.ToolCall -> existing.copy(result = output.take(20_000), status = existing.status.afterClaudeResult(status))
                        is TimelineItem.Delegation -> existing.copy(result = output.take(20_000), status = status)
                        else -> existing
                    })
                }
            }
            "prompt_suggestion" -> {
                val pred = message.str("suggestion") ?: message.str("text")
                if (!pred.isNullOrBlank()) repo.update(key) { it.copy(nextPromptPrediction = pred) }
            }
            "result" -> {
                val isInterrupted = message.optBoolean("solbraidInterrupted") || message.optString("subtype").contains("interrupt", ignoreCase = true) ||
                    message.optString("subtype").contains("cancel", ignoreCase = true)
                if (live && awaitingFirstResult.remove(key.id)) refreshTitle(key)
                val resUsage = message.optJSONObject("usage")
                // 注意：Claude SDK 的 `result.usage` 是本轮所有工具调用子回合的累加总和，绝不能覆写单次上下文窗口占用！
                // 这里只提取 modelUsage 中的权威 contextWindow 与累计会话消耗，并在轮次结束时刷新官方 getContextUsage。
                val modelUsageObj = message.optJSONObject("modelUsage")
                var reportedWindow: Long? = null
                var authoritativeModelTotal = 0L
                if (modelUsageObj != null) {
                    val keys = modelUsageObj.keys()
                    while (keys.hasNext()) {
                        val entry = modelUsageObj.optJSONObject(keys.next()) ?: continue
                        val cw = entry.optLong("contextWindow", 0L)
                        if (cw > 0L) reportedWindow = if (reportedWindow == null) cw else maxOf(reportedWindow, cw)
                        authoritativeModelTotal += entry.optLong("inputTokens", 0L) +
                            entry.optLong("cacheReadInputTokens", 0L) +
                            entry.optLong("cacheCreationInputTokens", 0L) +
                            entry.optLong("outputTokens", 0L)
                    }
                }
                val turnIn = resUsage?.let {
                    it.optLong("input_tokens") + it.optLong("cache_read_input_tokens") + it.optLong("cache_creation_input_tokens")
                } ?: 0L
                val turnOut = resUsage?.optLong("output_tokens") ?: 0L
                val turnSum = turnIn + turnOut
                if (live) {
                    if (authoritativeModelTotal > 0L) {
                        sessionCumulativeTokens[key.id] = maxOf(sessionCumulativeTokens[key.id] ?: 0L, authoritativeModelTotal)
                    } else if (turnSum > 0L) {
                        sessionCumulativeTokens[key.id] = (sessionCumulativeTokens[key.id] ?: 0L) + turnSum
                    }
                }
                if (reportedWindow != null || turnSum > 0L) {
                    repo.update(key) { st ->
                        val prev = st.tokenUsage
                        val win = reportedWindow ?: prev?.contextWindow ?: inferModelContextWindow(st.model)
                        val cum = sessionCumulativeTokens[key.id] ?: prev?.sessionTotalTokens
                        val nextUsage = if (prev != null) {
                            prev.copy(contextWindow = win, sessionTotalTokens = cum)
                        } else if (turnSum > 0L) {
                            TokenUsage(
                                totalTokens = turnSum,
                                inputTokens = turnIn,
                                cachedInputTokens = resUsage?.optLong("cache_read_input_tokens") ?: 0L,
                                cacheWriteTokens = resUsage?.optLong("cache_creation_input_tokens") ?: 0L,
                                outputTokens = turnOut,
                                contextWindow = win,
                                sessionTotalTokens = cum,
                            )
                        } else null
                        if (nextUsage != null) st.copy(tokenUsage = nextUsage) else st
                    }
                }
                val failed = message.optBoolean("is_error") || message.optString("subtype") != "success"
                val billedThisTurn = turnBilledMsgIds.remove(key.id)?.size ?: 0
                if (live && repo.state(key)?.providerId == null) {
                    val st = repo.state(key)
                    val prevUsage = st?.tokenUsage
                    val apiDurMs = message.optLong("duration_api_ms", 0L).takeIf { it > 0L }
                    val wallDurMs = message.optLong("duration_ms", 0L).takeIf { it > 0L }
                        ?: st?.turnStartedAt?.let { (System.currentTimeMillis() - it).coerceAtLeast(0L) }
                        ?: 0L
                    val claudeDur = apiDurMs ?: wallDurMs
                    val ttftCnt = turnTtftCount.remove(key.id) ?: 0
                    val avgTurnTtft = if (ttftCnt > 0) ((turnTtftSum.remove(key.id) ?: 0L) / ttftCnt) else { turnTtftSum.remove(key.id); 0L }
                    val genMs = (turnGenMsSum.remove(key.id) ?: 0L).coerceAtMost(claudeDur)
                    msgStartedAt.remove(key.id); msgFirstTokenAt.remove(key.id); msgLastTokenAt.remove(key.id)
                    val isApiKeyPayg = isSessionApiKeyPayg(key)
                    val cumCost = message.optDouble("total_cost_usd", -1.0).takeIf { it >= 0.0 }
                    val prevCumCost = lastBilledCumulativeCostUsd[key.id] ?: 0.0
                    val deltaCostUsd = if (cumCost != null) {
                        lastBilledCumulativeCostUsd[key.id] = maxOf(prevCumCost, cumCost)
                        (cumCost - prevCumCost).coerceAtLeast(0.0).takeIf { it > 0.0 && isApiKeyPayg }
                    } else null
                    // 本轮已按 assistant 逐条记账时，成功回合不再重复写入整轮总和；仅当本轮未记过任何请求或失败/中断时兜底入账
                    if (billedThisTurn == 0) {
                        val inTok = if (resUsage != null) {
                            resUsage.optLong("input_tokens") + resUsage.optLong("cache_read_input_tokens") + resUsage.optLong("cache_creation_input_tokens")
                        } else (prevUsage?.inputTokens ?: 0L)
                        val outTok = resUsage?.optLong("output_tokens") ?: (prevUsage?.outputTokens ?: 0L)
                        repo.hub.recordDirectUsage(
                            agent = kind.id,
                            model = st?.model ?: "claude",
                            inputTokens = inTok,
                            outputTokens = outTok,
                            cacheReadTokens = resUsage?.optLong("cache_read_input_tokens") ?: (prevUsage?.cachedInputTokens ?: 0L),
                            cacheWriteTokens = resUsage?.optLong("cache_creation_input_tokens") ?: (prevUsage?.cacheWriteTokens ?: 0L),
                            cacheWrite1hTokens = extractClaudeCacheWrite1h(resUsage),
                            durationMs = claudeDur,
                            ttftMs = avgTurnTtft,
                            genMs = genMs,
                            streamed = ttftCnt > 0 || genMs > 0L,
                            exact = true,
                            contextUsed = prevUsage?.totalTokens ?: 0L,
                            contextWindow = reportedWindow ?: prevUsage?.contextWindow,
                            billingKind = if (isApiKeyPayg) "payg" else "plan",
                            costUsd = deltaCostUsd,
                            status = when {
                                isInterrupted -> 499
                                failed -> 500
                                else -> 200
                            },
                            error = if (failed || isInterrupted) message.optString("subtype") else "",
                            providerName = "Anthropic 官方",
                            sessionId = key.id,
                        )
                    } else if (failed || isInterrupted) {
                        repo.hub.recordDirectUsage(
                            agent = kind.id,
                            model = st?.model ?: "claude",
                            inputTokens = 0L,
                            outputTokens = 0L,
                            durationMs = 1L,
                            billingKind = if (isApiKeyPayg) "payg" else "plan",
                            status = if (isInterrupted) 499 else 500,
                            error = message.optString("subtype").ifBlank { if (isInterrupted) "用户中断" else "error" },
                            providerName = "Anthropic 官方",
                            sessionId = key.id,
                        )
                    }
                } else {
                    turnTtftSum.remove(key.id); turnTtftCount.remove(key.id); turnGenMsSum.remove(key.id)
                    msgStartedAt.remove(key.id); msgFirstTokenAt.remove(key.id); msgLastTokenAt.remove(key.id)
                }
                if (failed && live) {
                    val detail = message.optJSONArray("errors")?.strings()?.joinToString("\n")?.ifBlank { null } ?: message.str("result") ?: message.optString("subtype")
                    val startupFailure = message.str("startup_failure_reason")?.takeIf { it.isNotBlank() }
                    val currentRetryCount = networkRetryCounts[key.id] ?: 0
                    val shouldAutoRetry = startupFailure == null &&
                        !isInterrupted &&
                        !userInterruptedSessions.contains(key.id) &&
                        isRetryableAgentNetworkError(detail) &&
                        currentRetryCount < MAX_AGENT_NETWORK_RETRIES
                    if (shouldAutoRetry) {
                        repo.update(key) { st ->
                            val cleaned = stripDuplicateErrorAgentMessages(st.items, detail)
                            if (cleaned === st.items) st else st.copy(items = cleaned)
                        }
                        scheduleNetworkRetry(key, detail, currentRetryCount, reconnectSession = false)
                        return
                    }
                    // SDK 常把错误同时作为一条助手文字发出：移除当前轮次中与报错重复的普通助手文本，只保留底部唯一且完整的红色错误提示卡片。
                    repo.update(key) { st ->
                        val cleaned = stripDuplicateErrorAgentMessages(st.items, detail)
                        if (cleaned === st.items) st else st.copy(items = cleaned)
                    }
                    val noticeMsg = when {
                        startupFailure != null -> formatClaudeStartupFailure(startupFailure, detail, message.optJSONObject("invalid_config_file"))
                        currentRetryCount > 0 -> "${formatAgentNetworkReason(detail)}，已自动重试 $currentRetryCount 次仍失败：$detail"
                        else -> "Claude Code 本轮失败：$detail"
                    }
                    repo.upsertItem(key, TimelineItem.Notice("result-" + message.optString("uuid", newId()), noticeMsg, error = true))
                }
                if (live) {
                    networkRetryCounts.remove(key.id)
                    userInterruptedSessions.remove(key.id)
                    streaming.remove(key.id)
                    uncommittedStreamMsgIds.remove(key.id)
                    streamToolIdsByBlock.remove(key.id)
                    val durMs = message.optLong("duration_ms", -1L).takeIf { it > 0L }
                    val endedAt = System.currentTimeMillis()
                    repo.update(key) { state ->
                        val resolvedDur = durMs ?: state.turnStartedAt?.let { (endedAt - it).coerceAtLeast(0L) }
                        val lastUser = state.items.lastOrNull { it is TimelineItem.UserMessage } as? TimelineItem.UserMessage
                        val nextDurs = if (resolvedDur != null && lastUser != null) state.turnDurations + (lastUser.id to resolvedDur) else state.turnDurations
                        state.copy(
                            running = false,
                            turnStartedAt = null,
                            focusText = null,
                            claudeBackgroundedToolIds = emptySet(),
                            turnDurations = nextDurs,
                            items = deduplicateTurnReasoningAndReplies(state.items.map {
                                when {
                                    it is TimelineItem.AgentMessage -> it.copy(streaming = false)
                                    it is TimelineItem.Reasoning -> it.copy(streaming = false, completedAtMs = it.completedAtMs ?: endedAt)
                                    it is TimelineItem.UserMessage && lastUser != null && it.id == lastUser.id && resolvedDur != null -> it.copy(durationMs = resolvedDur)
                                    else -> it
                                }
                            }),
                        )
                    }
                    turnWaiters.remove(key.id)?.let { waiter ->
                        if (failed || isInterrupted) waiter.completeExceptionally(IllegalStateException(if (isInterrupted) "Claude Code 任务已中断" else "Claude Code 任务失败"))
                        else waiter.complete(message.optString("result").ifBlank { latestTaskReply(repo.state(key)?.items.orEmpty()) })
                    }
                    if (key.id in connected) {
                        repo.scope.launch { runCatching { refreshContextUsage(key) } }
                    }
                }
            }
        }
    }

    private fun updateClaudeUsage(key: ConversationKey, usage: JSONObject) {
        val input = usage.optLong("input_tokens")
        val cacheRead = usage.optLong("cache_read_input_tokens")
        val cacheWrite = usage.optLong("cache_creation_input_tokens")
        val output = usage.optLong("output_tokens")
        val totalIn = input + cacheRead + cacheWrite
        val total = totalIn + output
        if (total <= 0L) return
        repo.update(key) {
            it.copy(
                tokenUsage = TokenUsage(
                    totalTokens = total,
                    inputTokens = totalIn,
                    cachedInputTokens = cacheRead,
                    cacheWriteTokens = cacheWrite,
                    outputTokens = output,
                    contextWindow = it.tokenUsage?.contextWindow ?: inferModelContextWindow(it.model),
                    sessionTotalTokens = it.tokenUsage?.sessionTotalTokens ?: sessionCumulativeTokens[key.id],
                ),
            )
        }
    }

    private fun recordClaudeAssistantUsage(key: ConversationKey, body: JSONObject, usage: JSONObject, isSubagent: Boolean) {
        val st = repo.state(key)
        if (st?.providerId != null) return
        val msgId = body.str("id")?.takeIf { it.isNotBlank() } ?: return
        val billed = turnBilledMsgIds.getOrPut(key.id) { mutableSetOf() }
        if (!billed.add(msgId)) return
        val input = usage.optLong("input_tokens")
        val cacheRead = usage.optLong("cache_read_input_tokens")
        val cacheWrite = usage.optLong("cache_creation_input_tokens")
        val cacheWrite1h = extractClaudeCacheWrite1h(usage)
        val output = usage.optLong("output_tokens")
        val totalIn = input + cacheRead + cacheWrite
        if (totalIn <= 0L && output <= 0L) return
        val timing = if (isSubagent) null else msgTimingById.remove(msgId)
        val now = System.currentTimeMillis()
        val fallbackDur = if (isSubagent) 1L else (msgStartedAt[key.id]?.let { (now - it).coerceAtLeast(1L) } ?: 1L)
        val durMs = timing?.first ?: fallbackDur
        val ttftMs = timing?.second ?: 0L
        val genMs = timing?.third ?: 0L
        val isApiKeyPayg = isSessionApiKeyPayg(key)
        val modelName = body.str("model")?.takeIf { it.isNotBlank() } ?: st?.model ?: "claude"
        repo.hub.recordDirectUsage(
            agent = kind.id,
            model = modelName,
            inputTokens = totalIn,
            outputTokens = output,
            cacheReadTokens = cacheRead,
            cacheWriteTokens = cacheWrite,
            cacheWrite1hTokens = cacheWrite1h,
            durationMs = durMs,
            ttftMs = ttftMs,
            genMs = genMs,
            streamed = ttftMs > 0L || genMs > 0L,
            exact = true,
            contextUsed = totalIn + output,
            contextWindow = st?.tokenUsage?.contextWindow ?: inferModelContextWindow(modelName),
            billingKind = if (isApiKeyPayg) "payg" else "plan",
            status = 200,
            providerName = "Anthropic 官方",
            sessionId = key.id,
            dedupeKey = "claude:${key.id}:msg:$msgId",
        )
    }

    private fun recordClaudeUuidItem(sessionId: String, msgUuid: String?, itemId: String) {
        if (msgUuid.isNullOrBlank() || itemId.isBlank()) return
        val byUuid = claudeUuidToItemIds.getOrPut(sessionId) { LinkedHashMap() }
        if (byUuid.size > 256 && msgUuid !in byUuid) {
            val oldest = byUuid.keys.firstOrNull()
            if (oldest != null) byUuid.remove(oldest)
        }
        byUuid.getOrPut(msgUuid) { mutableSetOf() }.add(itemId)
    }

    private fun retractClaudeMessageUuids(key: ConversationKey, uuids: Collection<String>) {
        if (uuids.isEmpty()) return
        val byUuid = claudeUuidToItemIds[key.id]
        val dropIds = LinkedHashSet<String>()
        for (u in uuids) {
            if (u.isBlank()) continue
            byUuid?.remove(u)?.let { dropIds.addAll(it) }
            dropIds.add(u)
        }
        if (dropIds.isEmpty()) return
        repo.findItem(key, "")
        repo.update(key) { st ->
            val next = st.items.filterNot { it.id in dropIds }
            if (next.size == st.items.size) st else st.copy(items = next)
        }
    }

    private fun evictUncommittedStreamItems(key: ConversationKey, focusText: String? = null) {
        repo.findItem(key, "")
        val committedSet = committedAssistantMsgIds[key.id].orEmpty()
        val currentStream = streaming.remove(key.id)
        val uncommittedMsgs = LinkedHashSet<String>().apply {
            uncommittedStreamMsgIds.remove(key.id)?.let { addAll(it) }
            if (!currentStream.isNullOrBlank() && currentStream !in committedSet) add(currentStream)
            removeAll(committedSet)
        }
        val uncommittedTools = LinkedHashSet<String>()
        streamToolIdsByBlock.remove(key.id)?.forEach { (apiMsgId, byIdx) ->
            if (apiMsgId !in committedSet) uncommittedTools.addAll(byIdx.values)
        }
        repo.update(key) { st ->
            var nextItems = st.items
            if (uncommittedMsgs.isNotEmpty() || uncommittedTools.isNotEmpty()) {
                nextItems = nextItems.filterNot { item ->
                    item.id in uncommittedTools || uncommittedMsgs.any { msgId -> item.id.startsWith("$msgId:") }
                }
            }
            nextItems = discardUncommittedTurnStepItems(
                nextItems,
                discardThought = true,
                discardMessage = true,
                uncommittedItemIds = uncommittedTools,
            )
            st.copy(items = nextItems, focusText = focusText ?: st.focusText)
        }
    }

    private fun onStream(key: ConversationKey, envelope: JSONObject, event: JSONObject) {
        val eventType = event.optString("type")
        val outerApiMsgId = envelope.str("api_message_id")?.takeIf { it.isNotBlank() }
        if (streaming[key.id].isNullOrBlank() && outerApiMsgId != null && eventType != "message_stop") {
            streaming[key.id] = outerApiMsgId
            uncommittedStreamMsgIds.getOrPut(key.id) { mutableSetOf() }.add(outerApiMsgId)
        }
        val previousMessageId = streaming[key.id]
        if (previousMessageId != null && eventType in setOf("message_start", "content_block_start", "content_block_stop", "message_stop")) {
            repo.finishStreamingItems(key) { item ->
                claudeStreamBoundaryMatches(item.id, previousMessageId,
                    if (eventType == "message_start") "message_stop" else eventType, event.optInt("index", -1))
            }
        }
        when (eventType) {
            "message_start" -> {
                val nextMsgId = event.optJSONObject("message")?.optString("id")?.takeIf { it.isNotBlank() } ?: outerApiMsgId
                if (!previousMessageId.isNullOrBlank() &&
                    previousMessageId != nextMsgId &&
                    previousMessageId !in committedAssistantMsgIds[key.id].orEmpty()
                ) {
                    val droppedTools = streamToolIdsByBlock[key.id]?.remove(previousMessageId)?.values?.toSet().orEmpty()
                    uncommittedStreamMsgIds[key.id]?.remove(previousMessageId)
                    repo.findItem(key, "")
                    repo.update(key) { st ->
                        st.copy(items = st.items.filterNot { it.id.startsWith("$previousMessageId:") || it.id in droppedTools })
                    }
                }
                nextMsgId?.let {
                    streaming[key.id] = it
                    uncommittedStreamMsgIds.getOrPut(key.id) { mutableSetOf() }.add(it)
                }
                msgStartedAt[key.id] = System.currentTimeMillis()
                msgFirstTokenAt.remove(key.id)
                msgLastTokenAt.remove(key.id)
                clearTransientNetworkFocusIfPresent(repo, key)
            }
            "content_block_start" -> {
                val messageId = streaming[key.id] ?: outerApiMsgId ?: return
                val block = event.optJSONObject("content_block") ?: return
                val blockType = block.optString("type")
                val idx = event.optInt("index")
                val id = "$messageId:$idx"
                val now = System.currentTimeMillis()
                clearTransientNetworkFocusIfPresent(repo, key)
                // 对齐 Claude Code 本体流式状态机：当 content_block_start 进入 tool_use 或 text 时立即完结前序思考块；
                // 进入 tool_use 时同步展示进行中的工具卡片，并登记 (apiMsgId, blockIdx) -> toolUseId 供断连/abandoned_blocks 精准撤回。
                if (blockType == "thinking") {
                    msgFirstTokenAt.putIfAbsent(key.id, now)
                    msgLastTokenAt[key.id] = now
                    val initialThinking = block.optString("thinking")
                    if (initialThinking.isNotEmpty()) {
                        repo.appendStreamingDelta(key, id, initialThinking, "reasoning") {
                            TimelineItem.Reasoning(id, "", true, startedAtMs = now)
                        }
                    } else if (repo.findItem(key, id) == null) {
                        repo.upsertItem(key, TimelineItem.Reasoning(id, "", true, startedAtMs = now))
                    }
                } else if (blockType == "tool_use") {
                    repo.finishStreamingItems(key, now) { it is TimelineItem.Reasoning || it is TimelineItem.AgentMessage }
                    val tName = block.optString("name")
                    val toolUseId = block.optString("id")
                    if (tName.isNotBlank() && toolUseId.isNotBlank() && tName !in CLAUDE_PLAN_TOOLS &&
                        tName != "mcp__galiais__$DELEGATE_TO_CODEX" && tName != "mcp__galiais__delegate_to_agent" &&
                        tName != "mcp__galiais__delegate_start" &&
                        repo.findItem(key, toolUseId) == null
                    ) {
                        streamToolIdsByBlock
                            .getOrPut(key.id) { mutableMapOf() }
                            .getOrPut(messageId) { mutableMapOf() }[idx] = toolUseId
                        repo.upsertItem(key, toolItem(block, live = true))
                    }
                } else if (blockType == "text") {
                    repo.finishStreamingItems(key, now) { it is TimelineItem.Reasoning }
                }
            }
            "message_stop" -> {
                val now = System.currentTimeMillis()
                val msgId = streaming[key.id] ?: outerApiMsgId
                val abandoned = envelope.optJSONObject("abandoned_blocks")
                if (abandoned != null) {
                    // 对齐 Claude Code 2.1.336 原生流式截断撤回：合成 message_stop 携带 abandoned_blocks(api_message_id, from_block_index)，
                    // 立即删除 >= from_block_index 且永不会有对应 assistant 消息的半截思考、半截文本与未执行流式 tool_use 卡片。
                    val targetApiMsgId = abandoned.str("api_message_id")?.takeIf { it.isNotBlank() } ?: msgId
                    val fromBlockIndex = abandoned.optInt("from_block_index", 0).coerceAtLeast(0)
                    if (!targetApiMsgId.isNullOrBlank()) {
                        val toolMap = streamToolIdsByBlock[key.id]?.get(targetApiMsgId)?.toMap().orEmpty()
                        streamToolIdsByBlock[key.id]?.get(targetApiMsgId)?.keys?.removeAll { it >= fromBlockIndex }
                        if (fromBlockIndex == 0) {
                            streamToolIdsByBlock[key.id]?.remove(targetApiMsgId)
                            uncommittedStreamMsgIds[key.id]?.remove(targetApiMsgId)
                        }
                        repo.findItem(key, "")
                        repo.update(key) { st ->
                            val cleaned = evictClaudeAbandonedStreamBlocks(st.items, targetApiMsgId, fromBlockIndex, toolMap)
                            if (cleaned === st.items) st else st.copy(items = cleaned)
                        }
                    }
                    msgStartedAt.remove(key.id)
                    msgFirstTokenAt.remove(key.id)
                    msgLastTokenAt.remove(key.id)
                    streaming.remove(key.id)
                    return
                }
                val started = msgStartedAt.remove(key.id)
                val first = msgFirstTokenAt.remove(key.id)
                val last = msgLastTokenAt.remove(key.id)
                val durMs = if (started != null) (now - started).coerceAtLeast(1L) else 1L
                val ttftMs = if (started != null && first != null && first >= started) (first - started).coerceAtMost(durMs) else 0L
                val genMs = if (first != null && last != null && last > first) (last - first).coerceAtMost(durMs) else 0L
                if (!msgId.isNullOrBlank()) {
                    if (msgTimingById.size > 64) msgTimingById.clear()
                    msgTimingById[msgId] = Triple(durMs, ttftMs, genMs)
                }
                if (ttftMs > 0L) {
                    turnTtftSum[key.id] = (turnTtftSum[key.id] ?: 0L) + ttftMs
                    turnTtftCount[key.id] = (turnTtftCount[key.id] ?: 0) + 1
                }
                if (genMs > 0L) {
                    turnGenMsSum[key.id] = (turnGenMsSum[key.id] ?: 0L) + genMs
                }
                streaming.remove(key.id)
            }
            "content_block_delta" -> {
                val messageId = streaming[key.id] ?: return
                val id = "$messageId:${event.optInt("index")}"
                val delta = event.optJSONObject("delta") ?: return
                clearTransientNetworkFocusIfPresent(repo, key)
                when (delta.optString("type")) {
                    "text_delta" -> {
                        val chunk = delta.optString("text")
                        if (chunk.isEmpty()) return
                        val now = System.currentTimeMillis()
                        msgFirstTokenAt.putIfAbsent(key.id, now)
                        msgLastTokenAt[key.id] = now
                        // 仅当存在流式推理块时才执行一次完结更新，避免每个 Token 都额外触发一次 StateFlow 重组
                        if (repo.state(key)?.items?.any { it is TimelineItem.Reasoning && it.streaming } == true) {
                            repo.update(key) { st ->
                                st.copy(items = st.items.map { if (it is TimelineItem.Reasoning && it.streaming) it.copy(streaming = false, completedAtMs = it.completedAtMs ?: now) else it })
                            }
                        }
                        repo.appendStreamingDelta(key, id, chunk, "agent") { TimelineItem.AgentMessage(id, "", true) }
                    }
                    "thinking_delta" -> {
                        val chunk = delta.optString("thinking")
                        if (chunk.isEmpty()) return
                        val now = System.currentTimeMillis()
                        msgFirstTokenAt.putIfAbsent(key.id, now)
                        msgLastTokenAt[key.id] = now
                        repo.appendStreamingDelta(key, id, chunk, "reasoning") { TimelineItem.Reasoning(id, "", true, startedAtMs = now) }
                    }
                }
            }
        }
    }

    override fun onEvent(event: EngineEvent) {
        val params = event.params
        val sessionKey = params.str("sessionId")?.let(::key)
        if (event.isRequest) {
            val id = event.data.get("id")
            if (event.method != "galiais/userRequest") { runtime.reject(kind, id, -32601, "Solbraid 不支持此请求"); return }
            val request: PendingRequest? = when (params.optString("kind")) {
                "permission" -> {
                    val tool = params.optString("toolName")
                    val input = params.optJSONObject("input") ?: JSONObject()
                    if (tool == "AskUserQuestion" && input.optJSONArray("questions") != null) {
                        val qs = input.arr("questions").objects().mapIndexed { idx, q ->
                            val opts = q.optJSONArray("options")?.objects().orEmpty()
                            Question(
                                id = q.optString("question").ifBlank { "q_$idx" },
                                header = q.optString("header"),
                                text = q.optString("question"),
                                options = opts.map { it.optString("label") },
                                allowOther = true,
                                secret = false,
                                optionDescriptions = opts.map { it.optString("description") },
                                multiSelect = q.optBoolean("multiSelect", false),
                                optionPreviews = opts.map { it.optString("markdown").ifBlank { it.optString("preview") } },
                            )
                        }
                        val supportsUnanswered = sessionKey?.let {
                            val caps = repo.state(it)?.claudeCapabilities.orEmpty()
                            caps.isEmpty() || "ask_user_question_unanswered_v1" in caps
                        } ?: true
                        PendingRequest.UserInput(
                            engine = kind,
                            requestId = id,
                            conversation = sessionKey,
                            questions = qs,
                            isClaudeAskUserQuestion = true,
                            rawClaudeInput = input,
                            protocol = "claude_ask",
                            allowPartialSkip = supportsUnanswered,
                        )
                    } else {
                        val suggestions = params.optJSONArray("suggestions")?.takeIf { it.length() > 0 }?.toString()
                        val isExitPlan = tool == "ExitPlanMode"
                        val planMd = if (isExitPlan) input.str("plan") ?: sessionKey?.let { latestPlanFile[it.id]?.second } else null
                        val planPath = if (isExitPlan) input.str("planFilePath") ?: sessionKey?.let { latestPlanFile[it.id]?.first } else null
                        val allowedPrompts = if (isExitPlan) {
                            input.optJSONArray("allowedPrompts")?.objects().orEmpty().mapNotNull { ap ->
                                ap.str("prompt") ?: ap.str("tool")
                            }
                        } else emptyList()
                        if (isExitPlan && sessionKey != null && !planMd.isNullOrBlank()) {
                            repo.upsertItem(sessionKey, TimelineItem.Plan(
                                id = "claude-plan-$id",
                                text = planMd,
                                title = extractPlanTitle(planMd, planPath),
                                filePath = planPath,
                                status = ItemStatus.RUNNING,
                                requestFeedback = true,
                                artifactType = "implementation_plan",
                            ))
                        }
                        val mcpSrv = params.optJSONObject("mcpServer")
                        PendingRequest.ToolApproval(
                            engine = kind,
                            requestId = id,
                            conversation = sessionKey,
                            toolName = tool,
                            input = input,
                            reason = params.str("decisionReason"),
                            changes = fileDiffs(tool, input),
                            displayTitle = params.str("title"),
                            displayName = params.str("displayName"),
                            description = params.str("description"),
                            blockedPath = params.str("blockedPath"),
                            claudeSuggestionsJson = suggestions,
                            defaultToNo = params.optBoolean("defaultToNo", false),
                            suppressAlwaysAllowRule = params.optBoolean("suppressAlwaysAllowRule", false),
                            isExitPlanMode = isExitPlan,
                            planMarkdown = planMd,
                            planFilePath = planPath,
                            allowedPrompts = allowedPrompts,
                            mcpServerName = mcpSrv?.str("name"),
                            mcpServerSource = mcpSrv?.str("source"),
                            matchedAskRule = params.str("matchedAskRule"),
                        )
                    }
                }
                "elicitation" -> {
                    val body = params.optJSONObject("request") ?: JSONObject()
                    PendingRequest.Elicitation(
                        engine = kind,
                        requestId = id,
                        conversation = sessionKey,
                        message = listOfNotNull(body.str("title"), body.str("message") ?: body.str("description")).joinToString("\n"),
                        raw = body,
                        schemaFields = parseElicitationSchema(body),
                        url = body.str("url"),
                        serverName = body.str("serverName"),
                        mode = body.str("mode") ?: if (body.str("url") != null) "url" else "form",
                    )
                }
                "dialog" -> {
                    dialogRequests += id.toString()
                    val body = params.optJSONObject("request") ?: JSONObject()
                    val payload = body.optJSONObject("payload") ?: body
                    val dialogKind = body.str("dialogKind") ?: body.str("dialog_kind") ?: "dialog"
                    val dialogMsg = listOfNotNull(
                        payload.str("title") ?: body.str("title"),
                        payload.str("message") ?: payload.str("explanation") ?: payload.str("description") ?: body.str("message"),
                    ).joinToString("\n").ifBlank { payload.pretty(1000) }
                    PendingRequest.Elicitation(
                        engine = kind,
                        requestId = id,
                        conversation = sessionKey,
                        message = dialogMsg,
                        raw = payload,
                        schemaFields = parseElicitationSchema(payload),
                        url = payload.str("url") ?: body.str("url"),
                        serverName = payload.str("serverName") ?: body.str("serverName") ?: "Claude Code ($dialogKind)",
                        mode = "form",
                    )
                }
                "delegate" -> {
                    val rawTarget = params.str("targetAgent")?.trim()?.lowercase()
                        ?.takeIf { it.isNotEmpty() && it != "inherit" && it != "self" }
                    if (sessionKey == null) {
                        runtime.reject(kind, id, -32602, "委派请求缺少来源会话")
                    } else {
                        repo.delegation.requested(
                            from = kind,
                            requestId = id,
                            parent = sessionKey,
                            target = rawTarget?.let(EngineKind::of),
                            task = params.optString("task"),
                            cwd = repo.state(sessionKey)?.summary?.cwd,
                            description = params.str("description"),
                            model = params.str("model"),
                            effort = params.str("effort"),
                            serviceTier = params.str("serviceTier") ?: params.str("service_tier"),
                            resumeSessionId = params.str("resumeSessionId"),
                        )
                    }
                    null
                }
                else -> { runtime.reject(kind, id, -32602, "未知的 Claude Code 请求类型"); null }
            }
            request?.let(repo::addRequest)
            return
        }
        when (event.method) {
            "galiais/requestResolved" -> params.opt("id")?.let { repo.removeRequest(kind, it) }
            "claude/message" -> sessionKey?.let { handleMessage(it, params.optJSONObject("message") ?: return, live = true) }
            "claude/sessionClosed", "claude/sessionError" -> sessionKey?.let { key ->
                connected -= key.id
                streaming.remove(key.id)
                repo.finishStreamingItems(key)
                // 若正在等待网络重连任务，仅标记会话需重新打开，不提前终止轮次或弹断开错误。
                if (networkRetryJobs.containsKey(key.id)) return
                val wasRunning = repo.state(key)?.running == true
                val rawReason = params.str("reason") ?: params.str("message") ?: "Claude Code 会话已结束"
                val currentRetryCount = networkRetryCounts[key.id] ?: 0
                if (wasRunning &&
                    !userInterruptedSessions.contains(key.id) &&
                    isRetryableAgentNetworkError(rawReason) &&
                    currentRetryCount < MAX_AGENT_NETWORK_RETRIES
                ) {
                    scheduleNetworkRetry(key, rawReason, currentRetryCount, reconnectSession = true)
                    return
                }
                networkRetryCounts.remove(key.id)
                userInterruptedSessions.remove(key.id)
                val noticeMsg = if (currentRetryCount > 0) {
                    "${formatAgentNetworkReason(rawReason)}，已自动重试 $currentRetryCount 次仍失败：$rawReason"
                } else rawReason
                repo.upsertItem(key, TimelineItem.Notice("closed-" + newId(), noticeMsg, error = event.method == "claude/sessionError" || currentRetryCount > 0))
                taskBackgroundedById.remove(key.id)
                taskToolUseIdByTask.remove(key.id)
                repo.update(key) { it.copy(running = false, turnStartedAt = null, focusText = null, claudeBackgroundedToolIds = emptySet()) }
                turnWaiters.remove(key.id)?.completeExceptionally(IllegalStateException(noticeMsg))
            }
        }
    }

    override fun resolve(request: PendingRequest, decision: Decision) {
        val allowAny = decision is Decision.Allow || decision is Decision.AllowForSession || decision is Decision.AllowWithRule
        val deny = decision as? Decision.Deny
        val reason = deny?.reason ?: "用户拒绝"
        val result = when (request) {
            is PendingRequest.UserInput -> if (request.isClaudeAskUserQuestion && decision is Decision.Answers) {
                val updated = JSONObject(request.rawClaudeInput?.toString() ?: "{}")
                val answersObj = JSONObject()
                val annotationsObj = updated.optJSONObject("annotations") ?: JSONObject()
                request.questions.forEach { q ->
                    val vals = decision.values[q.id].orEmpty().filter { it.isNotBlank() }
                    if (vals.isNotEmpty()) {
                        answersObj.put(q.id, vals.joinToString(", "))
                    } else if (request.allowPartialSkip) {
                        annotationsObj.put(q.id, jsonOf("unanswered" to "skipped"))
                    }
                }
                updated.put("answers", answersObj)
                if (annotationsObj.length() > 0) updated.put("annotations", annotationsObj)
                jsonOf("behavior" to "allow", "updatedInput" to updated, "decisionClassification" to "user_temporary")
            } else if (request.isClaudeAskUserQuestion && decision is Decision.SkipQuestions) {
                val updated = JSONObject(request.rawClaudeInput?.toString() ?: "{}")
                val answersObj = JSONObject()
                val annotationsObj = updated.optJSONObject("annotations") ?: JSONObject()
                request.questions.forEach { q ->
                    val vals = decision.values[q.id].orEmpty().filter { it.isNotBlank() }
                    if (vals.isNotEmpty() && q.id !in decision.skippedQuestions) {
                        answersObj.put(q.id, vals.joinToString(", "))
                    } else {
                        annotationsObj.put(q.id, jsonOf("unanswered" to decision.reason.ifBlank { "skipped" }))
                    }
                }
                updated.put("answers", answersObj)
                if (annotationsObj.length() > 0) updated.put("annotations", annotationsObj)
                jsonOf("behavior" to "allow", "updatedInput" to updated, "decisionClassification" to "user_temporary")
            } else if (request.isClaudeAskUserQuestion && request.allowPartialSkip && decision is Decision.Deny && !decision.interrupt) {
                val updated = JSONObject(request.rawClaudeInput?.toString() ?: "{}")
                val annotationsObj = updated.optJSONObject("annotations") ?: JSONObject()
                request.questions.forEach { q ->
                    annotationsObj.put(q.id, jsonOf("unanswered" to "skipped"))
                }
                updated.put("answers", JSONObject())
                updated.put("annotations", annotationsObj)
                jsonOf("behavior" to "allow", "updatedInput" to updated, "decisionClassification" to "user_temporary")
            } else {
                jsonOf("behavior" to "deny", "message" to reason, "interrupt" to (deny?.interrupt == true))
            }
            is PendingRequest.ToolApproval -> {
                if (request.isExitPlanMode && allowAny) {
                    request.conversation?.let { key ->
                        repo.update(key) { st ->
                            st.copy(items = st.items.map { item ->
                                if (item is TimelineItem.Plan && item.status == ItemStatus.RUNNING) {
                                    item.copy(status = ItemStatus.COMPLETED, streaming = false)
                                } else item
                            })
                        }
                    }
                }
                when (decision) {
                    is Decision.Allow -> jsonOf("behavior" to "allow", "decisionClassification" to "user_temporary")
                    is Decision.AllowForSession, is Decision.AllowWithRule -> {
                        val rawPerm = (decision as? Decision.AllowWithRule)?.claudePermissionsJson ?: request.claudeSuggestionsJson
                        val res = jsonOf("behavior" to "allow", "decisionClassification" to "user_permanent")
                        if (!rawPerm.isNullOrBlank()) {
                            runCatching { JSONArray(rawPerm) }.getOrNull()?.let { res.put("updatedPermissions", it) }
                        }
                        res
                    }
                    is Decision.Deny -> jsonOf("behavior" to "deny", "message" to decision.reason, "interrupt" to decision.interrupt)
                    else -> jsonOf("behavior" to "deny", "message" to reason, "interrupt" to false)
                }
            }
            is PendingRequest.Elicitation -> if (dialogRequests.remove(request.requestId.toString())) {
                when (decision) {
                    is Decision.FormSubmit -> jsonOf("behavior" to "completed", "result" to decision.content)
                    else -> if (allowAny) jsonOf("behavior" to "completed", "result" to JSONObject()) else jsonOf("behavior" to "cancelled")
                }
            } else {
                when (decision) {
                    is Decision.FormSubmit -> jsonOf("action" to "accept", "content" to decision.content)
                    else -> jsonOf("action" to if (allowAny) "accept" else if (deny?.interrupt == true) "cancel" else "decline")
                }
            }
            else -> error("Claude Code 不处理此类请求")
        }
        runtime.respond(kind, request.requestId, result)
    }

    private fun isClaudePlanFile(path: String): Boolean {
        val lower = path.lowercase().replace('\\', '/')
        val file = lower.substringAfterLast('/')
        return lower.contains("/.claude/plans/") || file == "plan.md" || file == "implementation_plan.md"
    }

    fun respondDelegation(id: Any, text: String, success: Boolean) =
        runtime.respond(kind, id, jsonOf("behavior" to if (success) "completed" else "failed", "text" to text))

    override fun reset() {
        pendingSubmits.values.forEach { it.requestCancel() }
        networkRetryJobs.values.toList().forEach { it.cancel() }
        networkRetryJobs.clear()
        networkRetryCounts.clear()
        userInterruptedSessions.clear()
        awaitingFirstResult.clear()
        newSessions.clear()
        brandNewLocalSessions.clear()
        connected.clear(); modelCatalogs.clear(); streaming.clear(); dialogRequests.clear(); commandStartedAt.clear(); sessionCumulativeTokens.clear()
        msgStartedAt.clear(); msgFirstTokenAt.clear(); msgLastTokenAt.clear(); msgTimingById.clear(); turnBilledMsgIds.clear()
        turnTtftSum.clear(); turnTtftCount.clear(); turnGenMsSum.clear()
        claudeTasks.clear(); latestPlanFile.clear(); committedAssistantMsgIds.clear()
        lastRunIdByTask.clear(); taskBackgroundedById.clear(); taskToolUseIdByTask.clear()
        streamToolIdsByBlock.clear(); uncommittedStreamMsgIds.clear(); claudeUuidToItemIds.clear()
        val waiters = turnWaiters.values.toList()
        turnWaiters.clear()
        waiters.forEach { it.completeExceptionally(IllegalStateException("运行环境已停止")) }
    }
}

private val CLAUDE_BG_CAPABLE_TOOL_NAMES = setOf("Agent", "Task", "Bash", "BashOutput", "Subagent")
// DECLINED is the existing cancelled/skipped card state (also used by ACP).
private fun canonicalClaudeTaskStatus(raw: String): String = when (val status = raw.lowercase()) {
    "cancelled", "canceled" -> "stopped"
    else -> status
}

internal fun claudeTaskStatus(raw: String?): ItemStatus = when (canonicalClaudeTaskStatus(raw.orEmpty())) {
    "stopped" -> ItemStatus.DECLINED
    "running", "in_progress" -> ItemStatus.RUNNING
    "failed", "error" -> ItemStatus.FAILED
    else -> ItemStatus.COMPLETED
}

private fun ItemStatus.afterClaudeResult(result: ItemStatus) = if (this == ItemStatus.DECLINED) this else result

private fun JSONObject.claudeExitCode(): Int? =
    str("exit_code")?.toIntOrNull() ?: str("exitCode")?.toIntOrNull() ?: extractClaudeTaskExitCode(str("summary"))

internal fun TimelineItem.settleClaudeTask(status: ItemStatus, code: Int?, duration: Long?): TimelineItem = when (this) {
    is TimelineItem.CommandRun -> copy(status = this.status.afterClaudeResult(status), exitCode = code ?: exitCode, durationMs = duration ?: durationMs)
    is TimelineItem.ToolCall -> copy(status = this.status.afterClaudeResult(status))
    else -> this
}

private val CLAUDE_TASK_EXIT_CODE_RE = Regex("""\bexit code\s+(-?\d+)\b""", RegexOption.IGNORE_CASE)

/** 从 Claude task_notification 摘要（如 `failed with exit code 144`）中提取退出码。 */
internal fun extractClaudeTaskExitCode(summary: String?): Int? =
    summary?.let { CLAUDE_TASK_EXIT_CODE_RE.find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }

/**
 * 判定 Claude SDK `task_*` 系统事件是否对应真正的后台任务：
 * Claude Code 2.1.336 会为所有前景 Bash 也发出 `task_started(is_backgrounded=false)` 与 `task_notification`，
 * 若不区分会误把普通前景失败命令打上「后台任务已失败」红条并污染后台任务列表。
 */
internal fun resolveClaudeTaskIsBackgrounded(
    subtype: String,
    message: JSONObject,
    knownBackgrounded: Boolean?,
    inBackgroundList: Boolean,
    toolUseId: String?,
    backgroundedToolIds: Set<String>,
): Boolean {
    val patch = message.optJSONObject("patch")
    if (patch != null && patch.has("is_backgrounded") && !patch.isNull("is_backgrounded")) {
        return patch.optBoolean("is_backgrounded")
    }
    if (message.has("is_backgrounded") && !message.isNull("is_backgrounded")) {
        return message.optBoolean("is_backgrounded")
    }
    if (knownBackgrounded != null) return knownBackgrounded
    if (inBackgroundList) return true
    if (!toolUseId.isNullOrBlank() && toolUseId in backgroundedToolIds) return true
    if (subtype == "task_notification") {
        val summary = message.str("summary")?.trim().orEmpty()
        if (summary.startsWith("Background command ", ignoreCase = true) ||
            summary.startsWith("Remote task ", ignoreCase = true) ||
            summary.startsWith("Monitor ", ignoreCase = true)
        ) {
            return true
        }
    }
    val taskType = message.str("task_type")?.lowercase()
    return taskType != null && taskType != "local_bash"
}

/**
 * 对齐 Claude Code 2.1.336 `stream_event.abandoned_blocks`：
 * 删除 [apiMessageId] 下所有 `index >= fromBlockIndex` 的流式块（思考、正文及提前插入的未执行 `tool_use` 卡片）。
 */
internal fun evictClaudeAbandonedStreamBlocks(
    items: List<TimelineItem>,
    apiMessageId: String,
    fromBlockIndex: Int,
    toolIdsByBlockIndex: Map<Int, String> = emptyMap(),
): List<TimelineItem> {
    if (apiMessageId.isBlank() || items.isEmpty()) return items
    val threshold = fromBlockIndex.coerceAtLeast(0)
    val prefix = "$apiMessageId:"
    val abandonedTools = toolIdsByBlockIndex.filterKeys { it >= threshold }.values.toSet()
    var changed = false
    val out = ArrayList<TimelineItem>(items.size)
    for (item in items) {
        val drop = when {
            item.id in abandonedTools -> true
            item.id.startsWith(prefix) -> {
                val idx = item.id.substring(prefix.length).toIntOrNull()
                idx != null && idx >= threshold
            }
            else -> false
        }
        if (drop) changed = true else out += item
    }
    return if (changed) out else items
}

/** 将 Claude Code `system/api_retry` 事件格式化为清晰的状态栏重试提示。 */
internal fun formatClaudeApiRetryFocus(message: JSONObject): String {
    val attempt = message.optInt("attempt", 1).coerceAtLeast(1)
    val maxRetries = message.optInt("max_retries", 0)
    val delayMs = message.optLong("retry_delay_ms", 0L).coerceAtLeast(0L)
    val status = if (message.has("error_status") && !message.isNull("error_status")) message.optInt("error_status", 0) else 0
    val errKind = message.str("error").orEmpty()
    val hasNoResp = message.optJSONObject("no_response") != null
    val reason = when {
        hasNoResp -> "响应首字节超时"
        errKind.equals("rate_limit", ignoreCase = true) || status == 429 -> "上游服务触发限流"
        errKind.equals("overloaded", ignoreCase = true) || status == 529 -> "上游模型服务暂时过载"
        status in 500..599 || errKind.equals("server_error", ignoreCase = true) ->
            if (status > 0) "服务端暂时异常（HTTP $status）" else "服务端暂时异常"
        errKind.isNotBlank() && errKind != "unknown" -> formatAgentNetworkReason(errKind)
        else -> "网络连接波动"
    }
    val attemptText = if (maxRetries > 0) "第 $attempt/$maxRetries 次" else "第 $attempt 次"
    val delayText = if (delayMs >= 1000L) "，${((delayMs + 500L) / 1000L).coerceAtLeast(1L)}秒后" else ""
    return "${reason}，Claude Code 正在自动重试（${attemptText}${delayText}）…"
}

/** 收集一批 Claude 历史消息中被 `supersedes` / `retracted_message_uuids` / `tombstone` 显式撤回的消息 UUID。 */
internal fun collectClaudeRetractedMessageUuids(messages: List<JSONObject>): Set<String> {
    if (messages.isEmpty()) return emptySet()
    val retracted = HashSet<String>()
    for (msg in messages) {
        when (msg.optString("type")) {
            "tombstone" -> {
                val target = msg.optJSONObject("message")?.str("uuid") ?: msg.str("uuid")
                if (!target.isNullOrBlank()) retracted += target
            }
            "assistant" -> {
                msg.optJSONArray("supersedes")?.strings()?.forEach { u ->
                    if (u.isNotBlank()) retracted += u
                }
            }
            "system" -> {
                if (msg.optString("subtype") == "model_refusal_fallback") {
                    msg.optJSONArray("retracted_message_uuids")?.strings()?.forEach { u ->
                        if (u.isNotBlank()) retracted += u
                    }
                }
            }
        }
    }
    return retracted
}

/** 识别 Claude Code SDK 发出的合成 API 错误助手消息（避免与紧随其后的 result 错误卡片重复展示为两块）。 */
internal fun isClaudeApiErrorMessage(message: JSONObject): Boolean {
    if (message.optBoolean("isApiErrorMessage", false)) return true
    val errField = message.str("error")?.trim().orEmpty()
    if (errField.isNotEmpty() && !errField.equals("null", ignoreCase = true) && !errField.equals("false", ignoreCase = true)) {
        return true
    }
    val body = message.optJSONObject("message") ?: return false
    if (body.str("model") == "<synthetic>") {
        val text = body.arr("content").objects()
            .filter { it.optString("type") == "text" }
            .joinToString("\n") { it.optString("text") }
            .trim()
        if (text.startsWith("API Error:", ignoreCase = true)) return true
    }
    return false
}

/** 移除当前轮次（最后一条用户消息之后）中与本轮失败 detail 重复的普通助手文本气泡，保留正常中途输出。 */
internal fun stripDuplicateErrorAgentMessages(
    items: List<TimelineItem>,
    errorDetail: String,
): List<TimelineItem> {
    val trimmedDetail = errorDetail.trim()
    if (items.isEmpty() || trimmedDetail.isEmpty()) return items
    val lastUserIdx = items.indexOfLast { it is TimelineItem.UserMessage }
    val startIdx = lastUserIdx + 1
    if (startIdx >= items.size) return items
    var changed = false
    val out = ArrayList<TimelineItem>(items.size)
    for (idx in items.indices) {
        val item = items[idx]
        val shouldDrop = idx >= startIdx && item is TimelineItem.AgentMessage && run {
            val t = item.text.trim()
            t.isNotEmpty() && (
                t == trimmedDetail ||
                    (t.startsWith("API Error:", ignoreCase = true) &&
                        (trimmedDetail.contains(t) || t.contains(trimmedDetail)))
                )
        }
        if (shouldDrop) changed = true else out += item
    }
    return if (changed) out else items
}

internal data class RemappedClaudeTimeline(
    val items: List<TimelineItem>,
    val durations: Map<String, Long>,
    val oldToNewUserId: Map<String, String>,
)

/** 将 Claude `forkSession` 重映射后的新 UUID 精确回填到当前可见时间线、轮次耗时与附件映射表（支持分页尾窗对齐）。 */
internal fun remapClaudeRetainedTimeline(
    retainedItems: List<TimelineItem>,
    retainedDurations: Map<String, Long>,
    uuidMap: Map<String, String>,
    fallbackUserUuids: List<String>,
): RemappedClaudeTimeline {
    val oldToNew = LinkedHashMap<String, String>()
    val retainedUserCount = retainedItems.count { it is TimelineItem.UserMessage }
    val suffixOffset = (fallbackUserUuids.size - retainedUserCount).coerceAtLeast(0)
    var userIdx = 0
    val remappedItems = retainedItems.map { item ->
        if (item is TimelineItem.UserMessage) {
            val idx = userIdx++
            val mapped = uuidMap[item.id] ?: fallbackUserUuids.getOrNull(suffixOffset + idx)
            if (!mapped.isNullOrBlank()) {
                oldToNew[item.id] = mapped
                if (mapped != item.id) item.copy(id = mapped) else item
            } else item
        } else item
    }
    val remappedDurations = buildMap {
        retainedDurations.forEach { (k, v) -> put(oldToNew[k] ?: k, v) }
    }
    return RemappedClaudeTimeline(remappedItems, remappedDurations, oldToNew)
}
