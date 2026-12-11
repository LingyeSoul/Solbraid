package com.galiais.agent.engine

import androidx.compose.runtime.Immutable

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

internal const val MAX_DELEGATION_TASK_CHARS = 100_000
internal const val MAX_CONCURRENT_DELEGATIONS_PER_PARENT = 6
private const val MAX_DELEGATION_RESULT_CHARS = 60_000
private val VALID_RESUME_SESSION_ID = Regex("^[a-zA-Z0-9._-]{1,128}$")
private val ALLOWED_DELEGATION_EFFORTS = REASONING_EFFORT_VALUES.toSet()

@Immutable
internal data class DelegationLiveTelemetry(
    val toolCount: Int = 0,
    val fileEditCount: Int = 0,
    val liveActivity: String? = null,
    val awaitingApproval: Boolean = false,
)

/** 用户为单个会话或全局指定的子代理覆盖配置（全为空时表示默认继承父会话）。 */
@Immutable
data class DelegationOverride(
    val agentId: String? = null,
    /** null 表示遵循目标默认/继承；"" 表示强制官方内置服务商；非空表示 CustomProvider.id。 */
    val providerId: String? = null,
    val model: String? = null,
    val effort: String? = null,
    val serviceTier: String? = null,
) {
    val isEmpty: Boolean get() = agentId == null && providerId == null && model == null && effort == null && serviceTier == null

    fun normalized(
        customEfforts: Collection<String> = emptyList(),
        customTiers: Collection<String> = emptyList(),
    ): DelegationOverride = DelegationOverride(
        agentId = agentId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != "inherit" && it != "self" },
        providerId = providerId,
        model = cleanDelegationText(model, 120),
        effort = normalizeDelegationEffort(effort, customEfforts),
        serviceTier = normalizeDelegationServiceTier(serviceTier, customTiers),
    )
}

/** 正在执行的子代理快照，供父会话顶部切换条、子会话返回条与子代理管理面板实时订阅。 */
@Immutable
data class ActiveDelegationInfo(
    val itemId: String,
    val parent: ConversationKey,
    val child: ConversationKey?,
    val target: EngineKind,
    val description: String?,
    val task: String,
    val model: String?,
    val effort: String?,
    val inheritsParent: Boolean,
    val resumed: Boolean,
    val startedAtMs: Long,
    val liveActivity: String? = null,
    val toolCount: Int = 0,
    val fileEditCount: Int = 0,
    val awaitingApproval: Boolean = false,
)

@Immutable
internal data class DelegationLaunchConfig(
    val target: EngineKind,
    /** null 表示由目标引擎按自身设置选服务商；"" 表示显式官方内置服务商；非空表示 CustomProvider.id。 */
    val providerId: String?,
    val model: String?,
    val effort: String?,
    val permissionMode: String?,
    val inheritsParent: Boolean,
    val approvalsReviewer: String? = null,
    val reasoningSummary: String? = null,
    val serviceTier: String? = null,
    val fastMode: Boolean? = null,
    val collaborationMode: String? = null,
    val webSearch: String? = null,
    val inheritConfiguration: Boolean = false,
)

@Immutable
internal data class DelegationApprovalSnapshot(
    val from: EngineKind,
    val parent: ConversationState?,
    val settings: SettingsState,
    val cwd: String,
    val original: DelegationLaunchConfig,
    val resuming: Boolean,
) {
    fun edited(override: DelegationOverride): DelegationLaunchConfig = resolveDelegationLaunchConfig(
        from, parent, settings, cwd,
        explicitTarget = override.agentId?.let(EngineKind::of),
        explicitProviderId = override.providerId,
        explicitModel = override.model,
        explicitEffort = override.effort,
        explicitServiceTier = override.serviceTier,
        applyUserDefaults = false,
    ).let { if (resuming) it.copy(inheritsParent = false) else it }
}

internal fun delegationItemId(engine: EngineKind, requestId: Any): String = "delegation-${engine.id}-$requestId"

internal fun normalizeDelegationEffort(raw: String?, customAllowed: Collection<String> = emptyList()): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() && !it.equals("inherit", ignoreCase = true) } ?: return null
    val lower = trimmed.lowercase()
    if (lower in ALLOWED_DELEGATION_EFFORTS) return lower
    return customAllowed.firstOrNull { it.equals(trimmed, ignoreCase = true) }
}

internal fun normalizeDelegationServiceTier(raw: String?, customAllowed: Collection<String> = emptyList()): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() && !it.equals("inherit", ignoreCase = true) } ?: return null
    val lower = trimmed.lowercase()
    if (lower in SERVICE_TIER_VALUES) return lower
    return customAllowed.firstOrNull { it.equals(trimmed, ignoreCase = true) }
}

internal fun cleanDelegationText(raw: String?, maxLen: Int): String? =
    raw?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() }?.take(maxLen)

internal fun validateDelegationRequest(
    delegationEnabled: Boolean,
    parent: ConversationKey?,
    parentIsChild: Boolean,
    targetAvailable: Boolean,
    task: String,
    activeCountForParent: Int,
    rawEffort: String? = null,
    resumeSessionId: String? = null,
    rawServiceTier: String? = null,
    customEfforts: Collection<String> = emptyList(),
    customServiceTiers: Collection<String> = emptyList(),
): String? = when {
    !delegationEnabled -> "用户已在设置中关闭跨 Agent 委派"
    parent == null -> "委派请求缺少来源会话"
    parentIsChild -> "子代理会话不允许再次嵌套委派"
    !targetAvailable -> "目标 Agent 不存在或未就绪"
    task.isBlank() || task.length > MAX_DELEGATION_TASK_CHARS -> "委派任务描述无效或超过长度上限"
    activeCountForParent >= MAX_CONCURRENT_DELEGATIONS_PER_PARENT ->
        "当前会话并行委派数已达上限（最多 $MAX_CONCURRENT_DELEGATIONS_PER_PARENT 个），请等待部分子代理完成后再派发"
    !rawEffort.isNullOrBlank() && !rawEffort.trim().equals("inherit", ignoreCase = true) && normalizeDelegationEffort(rawEffort, customEfforts) == null ->
        "无效的推理强度：$rawEffort"
    !rawServiceTier.isNullOrBlank() && !rawServiceTier.trim().equals("inherit", ignoreCase = true) && normalizeDelegationServiceTier(rawServiceTier, customServiceTiers) == null ->
        "无效的速度档位：$rawServiceTier"
    !resumeSessionId.isNullOrBlank() && !VALID_RESUME_SESSION_ID.matches(resumeSessionId.trim()) -> "无效的子代理会话 ID"
    else -> null
}

internal fun isParentInFullAccessMode(
    from: EngineKind,
    parentState: ConversationState?,
    settings: SettingsState,
): Boolean = parentState != null && when (AgentCatalog.baseEngineOf(from.id)) {
    "codex" -> (parentState.approvalPolicy ?: settings.approvalPolicy) == "never"
    "claude" -> parentState.permissionMode == "bypassPermissions"
    "antigravity" -> parentState.permissionMode == "bypass"
    else -> parentState.permissionMode == "bypass"
}

/**
 * 与 Claude Code 子代理体验对齐的智能授权判定：
 * - 若目标为 Claude Code 且工作目录尚未信任，始终要求人工确认一次（防止静默信任未知项目配置/钩子）；
 * - 若用户已在本会话点击「本会话允许」，或父会话本身已处于完全访问/免确认模式，则自动放行并行派发。
 */
internal fun shouldAutoApproveDelegation(
    from: EngineKind,
    parentState: ConversationState?,
    settings: SettingsState,
    target: EngineKind,
    resolvedCwd: String,
    sessionAutoApproved: Boolean,
): Boolean {
    if (AgentCatalog.baseEngineOf(target.id) == "claude" && resolvedCwd !in settings.trustedProjects) return false
    if (sessionAutoApproved) return true
    return isParentInFullAccessMode(from, parentState, settings)
}

internal fun validateDelegationTrust(
    target: EngineKind,
    cwd: String,
    trustedProjects: Set<String>,
    manuallyApproved: Boolean,
): String? = if (AgentCatalog.baseEngineOf(target.id) == "claude" && cwd !in trustedProjects && !manuallyApproved) {
    "工作目录信任已变更，请重新确认后再委派给 Claude Code"
} else null

internal fun canResumeDelegationChild(
    state: ConversationState?,
    parent: ConversationKey,
    ownedByAnotherRun: Boolean,
): Boolean = state != null && state.summary.parent == parent && !state.running && !ownedByAnotherRun

internal fun resolveDelegationProviderId(
    settings: SettingsState,
    target: EngineKind,
    requestedModel: String?,
    preferredProviderId: String? = null,
): String? {
    val cleanModel = requestedModel?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (!preferredProviderId.isNullOrBlank()) {
        val preferred = settings.provider(preferredProviderId)?.takeIf { it.enabled && it.supportsDelegationAgent(target.id) }
        if (preferred != null && (preferred.models.isEmpty() || cleanModel in preferred.models)) {
            return preferred.id
        }
    }
    val defaultPid = settings.defaultProviderIdFor(target)
    val defaultProvider = settings.provider(defaultPid)?.takeIf { it.enabled && it.supportsDelegationAgent(target.id) }
    if (defaultProvider != null && (defaultProvider.models.isEmpty() || cleanModel in defaultProvider.models)) {
        return defaultProvider.id
    }
    return settings.allSelectableProviders().firstOrNull { provider ->
        provider.enabled && cleanModel in provider.models && provider.supportsDelegationAgent(target.id)
    }?.id
}

internal fun CustomProvider.supportsDelegationAgent(agentId: String): Boolean = when (AgentCatalog.baseEngineOf(agentId)) {
    "codex" -> protocol in setOf(ProviderProtocol.OPENAI_RESPONSES, ProviderProtocol.OPENAI_CHAT)
    "claude" -> protocol in setOf(ProviderProtocol.ANTHROPIC_MESSAGES, ProviderProtocol.OPENAI_CHAT, ProviderProtocol.OPENAI_RESPONSES)
    else -> AgentCatalog.find(agentId)?.providerBridge != null
}

/**
 * 原生子代理启动参数解析（本会话配置整组替换全局配置；本次显式字段覆盖所选配置组）：
 * - 默认省略目标 Agent 时直接继承父会话引擎、服务商、模型、推理强度与权限/协作参数；
 * - 用户在设置、子代理管理面板或审批卡指定目标引擎、模型、推理强度时精准覆盖；
 * - 跨引擎派生且父会话为完全访问模式时，自动映射等价免确认模式（Claude 仅在目录已信任时放行）。
 */
internal fun resolveDelegationLaunchConfig(
    from: EngineKind,
    parentState: ConversationState?,
    settings: SettingsState,
    resolvedCwd: String,
    explicitTarget: EngineKind? = null,
    explicitProviderId: String? = null,
    explicitModel: String? = null,
    explicitEffort: String? = null,
    sessionOverride: DelegationOverride? = null,
    applyUserDefaults: Boolean = true,
    explicitServiceTier: String? = null,
): DelegationLaunchConfig {
    // null 会话覆盖表示跟随全局；空覆盖表示本会话明确继承父会话，不混入全局配置。
    val defaults = if (!applyUserDefaults) DelegationOverride() else sessionOverride?.normalized(settings.customReasoningEfforts, settings.customServiceTiers)
        ?: settings.delegationDefaults()
    val defaultTarget = defaults.agentId?.let(EngineKind::of)
    val target = explicitTarget ?: defaultTarget ?: from
    val sameEngineAsParent = target == from
    val applicable = if ((defaultTarget ?: from) == target) defaults else DelegationOverride()
    val parentProvider = if (parentState != null) parentState.providerId ?: "" else null
    val inheritedProvider = if (sameEngineAsParent && parentState != null) parentProvider
        else settings.defaultProviderIdFor(target) ?: ""
    val defaultProvider = applicable.providerId ?: inheritedProvider
    val provider = explicitProviderId ?: defaultProvider
    val sameProvider = sameEngineAsParent && parentState != null && provider == parentProvider
    val defaultModel = applicable.model.takeIf { provider == defaultProvider }
    val fallbackModel = if (sameProvider) parentState.model else {
        settings.defaultModelFor(target).takeIf { provider == (settings.defaultProviderIdFor(target) ?: "") }
            ?: settings.provider(provider)?.models?.firstOrNull()
    }
    val configuredModel = defaultModel ?: fallbackModel
    val model = cleanDelegationText(explicitModel, 120) ?: configuredModel
    val matchesParentModel = sameProvider && model == parentState.model
    val isCustomProvider = !provider.isNullOrEmpty()
    val allowedCustomEfforts = if (isCustomProvider) settings.customReasoningEfforts else emptyList()
    val allowedCustomTiers = if (isCustomProvider) settings.customServiceTiers else emptyList()
    val defaultEffort = applicable.effort.takeIf {
        provider == defaultProvider && model == configuredModel
    }
    val defaultTier = applicable.serviceTier.takeIf {
        provider == defaultProvider && model == configuredModel
    }
    val useTargetModelDefaults = !sameProvider &&
        provider == (settings.defaultProviderIdFor(target) ?: "") && model == settings.defaultModelFor(target)
    val effort = normalizeDelegationEffort(explicitEffort, allowedCustomEfforts) ?: defaultEffort
        ?: if (matchesParentModel) parentState.effort else if (useTargetModelDefaults) when (target.id) {
            "codex" -> settings.codexEffort
            "claude" -> settings.claudeEffort
            "antigravity" -> settings.antigravityEffort
            else -> null
        } else null
    val resolvedServiceTier = if (!target.isCodexFamily) null else {
        normalizeDelegationServiceTier(explicitServiceTier, allowedCustomTiers)
            ?: defaultTier
            ?: if (matchesParentModel) parentState.serviceTier
            else settings.codexServiceTier.takeIf { useTargetModelDefaults }
    }
    val permissionMode = when {
        sameEngineAsParent -> when (target.id) {
            "codex" -> parentState?.approvalPolicy ?: settings.approvalPolicy
            "claude" -> when (val mode = parentState?.permissionMode ?: "default") {
                "bypassPermissions" -> if (resolvedCwd in settings.trustedProjects) mode else "default"
                "auto" -> if (provider.isNullOrEmpty() && matchesParentModel) mode else "default"
                else -> mode
            }
            else -> parentState?.permissionMode ?: "default"
        }
        isParentInFullAccessMode(from, parentState, settings) -> when (target.id) {
            "codex" -> "never"
            "claude" -> if (resolvedCwd in settings.trustedProjects) "bypassPermissions" else "default"
            else -> "bypass"
        }
        else -> if (target == EngineKind.CODEX) "on-request" else "default"
    }
    return DelegationLaunchConfig(
        target = target,
        providerId = provider,
        model = model,
        effort = effort,
        permissionMode = permissionMode,
        inheritsParent = matchesParentModel && effort == parentState.effort && (!target.isCodexFamily || resolvedServiceTier == parentState.serviceTier),
        approvalsReviewer = if (sameEngineAsParent && target == EngineKind.CODEX) parentState?.approvalsReviewer ?: settings.approvalsReviewer else "user",
        reasoningSummary = (if (sameEngineAsParent) parentState?.reasoningSummary else null)
            ?: settings.defaultReasoningSummaryFor(target),
        serviceTier = resolvedServiceTier,
        fastMode = if (target != EngineKind.CLAUDE) null else if (matchesParentModel) parentState.fastMode
            else settings.claudeFastMode.takeIf { useTargetModelDefaults },
        collaborationMode = if (target == EngineKind.CODEX) (if (sameEngineAsParent) parentState?.collaborationMode else null)
            ?: settings.codexCollaborationMode else null,
        webSearch = when (target) {
            EngineKind.CODEX -> (if (sameEngineAsParent) parentState?.webSearch else null) ?: settings.codexWebSearch
            EngineKind.CLAUDE -> (if (sameEngineAsParent) parentState?.webSearch else null) ?: settings.claudeWebSearch
            else -> null
        },
        // 已解析的 null 也是快照的一部分，创建时不能再次混入后来改变的全局默认。
        inheritConfiguration = true,
    )
}

fun SettingsState.delegationDefaults(): DelegationOverride = DelegationOverride(
    delegationDefaultAgent,
    delegationDefaultProviderId,
    delegationDefaultModel,
    delegationDefaultEffort,
    delegationDefaultServiceTier,
).normalized(customReasoningEfforts, customServiceTiers)

internal fun validateDelegationProvider(settings: SettingsState, target: EngineKind, providerId: String?): String? {
    if (providerId.isNullOrEmpty()) return null
    val provider = settings.provider(providerId) ?: return "所选服务商已删除，请重新选择"
    if (!provider.enabled) return "所选服务商已停用，请重新选择"
    if (!provider.supportsDelegationAgent(target.id)) return "所选服务商不支持 ${target.label}"
    return null
}

/** 格式化子代理默认路由摘要，与启动时采用相同的整组覆盖规则。 */
fun formatDelegationRouteSummary(
    override: DelegationOverride?,
    settings: SettingsState,
    parentEngine: EngineKind? = null,
    parentModel: String? = null,
): String {
    val active = override?.normalized(settings.customReasoningEfforts, settings.customServiceTiers) ?: settings.delegationDefaults()
    if (active.isEmpty) {
        val detail = listOfNotNull(parentEngine?.label, parentModel).joinToString(" · ")
        return "继承父会话" + if (detail.isNotBlank()) "（$detail）" else ""
    }
    return listOfNotNull(
        active.agentId?.let { EngineKind.of(it).label } ?: "父会话 Agent",
        active.providerId?.let { if (it.isEmpty()) "官方服务商" else settings.provider(it)?.name ?: "服务商不可用" },
        active.model ?: "继承 / 目标默认模型",
        active.effort,
        active.serviceTier?.let(::serviceTierDisplayName),
    ).joinToString(" · ")
}

internal fun summarizeDelegationChildProgress(
    childState: ConversationState?,
    baselineItemCount: Int,
    awaitingApproval: Boolean,
): DelegationLiveTelemetry {
    val items = childState?.items.orEmpty()
    val turnItems = if (baselineItemCount in 0..items.size) items.drop(baselineItemCount) else items
    var toolCount = 0
    val editedPaths = linkedSetOf<String>()
    for (item in turnItems) {
        when (item) {
            is TimelineItem.CommandRun -> toolCount++
            is TimelineItem.ToolCall -> toolCount++
            is TimelineItem.FileEdit -> {
                toolCount++
                item.changes.forEach { change ->
                    if (change.path.isNotBlank()) editedPaths += change.path
                }
            }
            else -> Unit
        }
    }
    val liveActivity = when {
        awaitingApproval -> "等待审批确认"
        else -> {
            val active = turnItems.lastOrNull { item ->
                when (item) {
                    is TimelineItem.CommandRun -> item.status == ItemStatus.RUNNING
                    is TimelineItem.FileEdit -> item.status == ItemStatus.RUNNING
                    is TimelineItem.ToolCall -> item.status == ItemStatus.RUNNING
                    is TimelineItem.Reasoning -> item.streaming
                    is TimelineItem.AgentMessage -> item.streaming
                    is TimelineItem.Plan -> item.streaming
                    else -> false
                }
            }
            when (active) {
                is TimelineItem.CommandRun -> {
                    val cmd = active.command.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(48)
                    if (cmd.isNullOrBlank()) "正在执行命令" else "正在运行：$cmd"
                }
                is TimelineItem.FileEdit -> {
                    val path = active.changes.lastOrNull()?.path?.substringAfterLast('/')
                    if (path.isNullOrBlank()) "正在编辑文件" else "正在编辑：$path"
                }
                is TimelineItem.ToolCall -> {
                    val name = active.name.trim().take(36)
                    if (name.isBlank()) "正在调用工具" else "正在调用：$name"
                }
                is TimelineItem.Plan -> "正在制定计划"
                is TimelineItem.Reasoning -> "正在深度思考"
                is TimelineItem.AgentMessage -> "正在汇总回复"
                else -> childState?.focusText?.trim()?.takeIf { it.isNotEmpty() }?.take(64)
                    ?: if (childState?.running == true) "正在处理任务" else null
            }
        }
    }
    return DelegationLiveTelemetry(
        toolCount = toolCount,
        fileEditCount = editedPaths.size,
        liveActivity = liveActivity,
        awaitingApproval = awaitingApproval,
    )
}

internal fun formatDelegationDuration(durationMs: Long): String {
    val totalSeconds = (durationMs / 1000L).coerceAtLeast(0L)
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return when {
        hours > 0L -> "${hours}h ${minutes}m ${seconds}s"
        minutes > 0L -> "${minutes}m ${seconds}s"
        else -> "${seconds}s"
    }
}

internal fun formatDelegationResultForParent(
    target: EngineKind,
    child: ConversationKey,
    rawResult: String,
    durationMs: Long,
    toolCount: Int,
    fileEditCount: Int,
): Pair<String, String> {
    val body = rawResult.ifBlank { "${target.label} 已完成，但没有返回文字结果" }
    val bounded = if (body.length > MAX_DELEGATION_RESULT_CHARS) {
        body.take(MAX_DELEGATION_RESULT_CHARS) + "\n…（结果过长，已截断；完整内容见子会话）"
    } else body
    val meta = buildString {
        append("\n\n---\n[子代理元信息] agent=").append(target.id)
        append(" · session_id=").append(child.id)
        append(" · 耗时=").append(formatDelegationDuration(durationMs))
        if (toolCount > 0) append(" · 工具=").append(toolCount)
        if (fileEditCount > 0) append(" · 文件=").append(fileEditCount)
        append("（如需沿用该子代理上下文继续追问，下次委派传入 resume_session_id=\"")
        append(child.id)
        append("\"）")
    }
    return bounded to (bounded + meta)
}

/**
 * 原生级跨引擎子代理委派协调器：
 * - 无总执行时长上限（生命周期仅由子代理完成、用户取消、父会话中断或运行环境断开控制）；
 * - 默认继承父会话的 Agent、服务商、模型、推理强度与权限策略，同时支持用户通过设置/面板或审批卡即时指定 Agent 与模型；
 * - 支持同会话最多 6 个子代理并行、同引擎隔离派生（深度固定为 1）、`resume_session_id` 上下文续跑与实时遥测。
 */
internal suspend fun interruptDelegatedChild(interrupt: suspend () -> Unit): String? = try {
    interrupt()
    null
} catch (failure: Exception) {
    failure.message ?: "中断未确认"
}

class DelegationCoordinator(private val repo: ConversationRepository) {
    private class ActiveRun(
        val parent: ConversationKey,
        val request: PendingRequest.Delegation,
        val launchConfig: DelegationLaunchConfig,
        val itemId: String,
        val startedAtMs: Long,
        var job: Job? = null,
        var child: ConversationKey? = null,
        var effectiveModel: String? = launchConfig.model,
        var effectiveEffort: String? = launchConfig.effort,
        var liveActivity: String? = if (!request.resumeSessionId.isNullOrBlank()) "正在恢复子代理上下文" else "正在创建子代理会话",
        var toolCount: Int = 0,
        var fileEditCount: Int = 0,
        var awaitingApproval: Boolean = false,
        var responded: Boolean = false,
        var cancelling: Boolean = false,
        var invalidated: Boolean = false,
        val cancelled: CompletableDeferred<Unit> = CompletableDeferred(),
        val allowTrust: Boolean = false,
    ) {
        fun toInfo(): ActiveDelegationInfo = ActiveDelegationInfo(
            itemId = itemId,
            parent = parent,
            child = child,
            target = launchConfig.target,
            description = request.description,
            task = request.task,
            model = effectiveModel,
            effort = effectiveEffort,
            inheritsParent = launchConfig.inheritsParent,
            resumed = !request.resumeSessionId.isNullOrBlank(),
            startedAtMs = startedAtMs,
            liveActivity = liveActivity,
            toolCount = toolCount,
            fileEditCount = fileEditCount,
            awaitingApproval = awaitingApproval,
        )
    }

    private val active = linkedMapOf<String, ActiveRun>()
    private val resumeReservations = mutableMapOf<ConversationKey, ActiveRun>()
    private val accepted = mutableSetOf<String>()
    private val pendingConfigs = mutableMapOf<String, DelegationApprovalSnapshot>()
    internal class Preparing(val parent: ConversationKey, val requestId: Any, val reply: (String) -> Unit) {
        val completed = CompletableDeferred<Unit>()
        lateinit var job: Job
        fun fail(reason: String) { if (completed.complete(Unit)) reply(reason) }
        fun cancel() { fail("用户取消了准备中的委派"); job.cancel() }
    }
    private val preparing = mutableMapOf<String, Preparing>()
    private val uncertainInterrupts = mutableMapOf<ConversationKey, ConversationKey>()
    private fun occupiedSlots(parent: ConversationKey) = active.values.count { it.parent == parent } + uncertainInterrupts.values.count { it == parent }

    internal fun approvalSnapshot(request: PendingRequest.Delegation): DelegationApprovalSnapshot? =
        pendingConfigs["${request.engine.id}:${request.requestId}"]
    private val sessionAutoApproved = mutableSetOf<ConversationKey>()
    private val activeFlow = MutableStateFlow<List<ActiveDelegationInfo>>(emptyList())
    private val sessionOverridesFlow = MutableStateFlow<Map<ConversationKey, DelegationOverride>>(emptyMap())

    /** 当前全部运行中子代理的响应式快照（用于父会话顶部跳转条、子会话返回条与管理面板）。 */
    val activeDelegations: StateFlow<List<ActiveDelegationInfo>> = activeFlow.asStateFlow()

    /** 按父会话保存的临时子代理路由覆盖（优先级高于全局默认、低于单次显式指定）。 */
    val sessionOverrides: StateFlow<Map<ConversationKey, DelegationOverride>> = sessionOverridesFlow.asStateFlow()

    private fun publishActive() {
        activeFlow.value = active.values.map { it.toInfo() }
    }

    fun sessionOverrideOf(parent: ConversationKey): DelegationOverride? = sessionOverridesFlow.value[parent]

    fun setSessionOverride(parent: ConversationKey, override: DelegationOverride?) {
        if (repo.state(parent)?.summary?.parent != null) return
        val st = repo.settings.state.value
        val clean = override?.normalized(st.customReasoningEfforts, st.customServiceTiers)
        sessionOverridesFlow.value = if (clean == null) {
            sessionOverridesFlow.value - parent
        } else {
            sessionOverridesFlow.value + (parent to clean)
        }
    }

    fun availableEngines(): List<EngineKind> {
        val catalogEngines = AgentCatalog.all()
            .filter { it.preinstalled || repo.hub.isInstalled(it.id) }
            .map { it.engineKind }
        val host = repo.extensions.hostPlugins.value
        val pluginEngines = if (host.safeMode) emptyList() else host.drivers
            .filter { it.executable && it.id.isNotBlank() }
            .map { EngineKind(it.id, it.name.ifBlank { it.id }) }
        return (catalogEngines + pluginEngines).distinctBy { it.id }
    }

    private fun isTargetAvailable(target: EngineKind): Boolean =
        availableEngines().any { it.id == target.id }

    fun requested(
        from: EngineKind,
        requestId: Any,
        parent: ConversationKey?,
        target: EngineKind?,
        task: String,
        cwd: String?,
        description: String? = null,
        model: String? = null,
        effort: String? = null,
        serviceTier: String? = null,
        resumeSessionId: String? = null,
    ) {
        val token = "${from.id}:$requestId"
        if (token in accepted || token in pendingConfigs || token in preparing) return
        if (parent != null && repo.isConversationBusy(parent)) {
            respond(from, requestId, "父会话正在停止、删除或切换配置，请稍后重试", false)
            return
        }
        val parentState = parent?.let(repo::state)
        val settingsState = repo.settings.state.value
        val resolvedCwd = cwd?.trim()?.takeIf { it.isNotEmpty() } ?: parentState?.summary?.cwd ?: settingsState.defaultCwd
        val cleanResume = resumeSessionId?.trim()?.takeIf { it.isNotEmpty() }
        // 续跑沿用子会话自身参数，不受后来变更的父会话/全局默认影响。
        val candidates = if (cleanResume != null && parent != null) {
            repo.conversations.value.values.filter { candidate ->
                candidate.summary.key.id == cleanResume && candidate.summary.parent == parent &&
                    (target == null || candidate.summary.key.engine == target)
            }
        } else emptyList()
        if (candidates.size > 1) {
            respond(from, requestId, "存在同 ID 的跨引擎子会话，请明确指定 agent_id", false)
            return
        }
        val resumedState = candidates.singleOrNull()
        // 恢复权威配置后再生成审批快照，不把未加载会话的空字段误认为官方默认。
        if (resumedState != null && !resumedState.loaded && parent != null) {
            val resumeKey = resumedState.summary.key
            if (owns(resumeKey) || repo.isConversationBusy(resumeKey) || resumedState.running) {
                respond(from, requestId, "子代理正在运行或处理其他操作，请稍后重试", false)
                return
            }
            val entry = Preparing(parent, requestId) { reason -> respond(from, requestId, reason, false) }
            entry.job = repo.scope.launch(start = CoroutineStart.LAZY) {
                try {
                    repo.loadForDelegation(resumeKey)
                    currentCoroutineContext().ensureActive()
                    check(repo.state(resumeKey)?.loaded == true) { "子代理上下文尚未加载" }
                    preparing.remove(token, entry)
                    requested(from, requestId, parent, target, task, cwd, description, model, effort, serviceTier, resumeSessionId)
                    entry.completed.complete(Unit)
                } catch (cancel: CancellationException) { entry.fail("准备中的委派已取消"); throw cancel }
                catch (error: Exception) { entry.fail("恢复子代理失败：" + error.message) }
                finally { preparing.remove(token, entry) }
            }
            preparing[token] = entry
            entry.job.invokeOnCompletion { cause ->
                if (cause != null) entry.fail("准备中的委派已取消")
                preparing.remove(token, entry)
            }
            entry.job.start()
            return
        }
        val launchConfig = if (resumedState != null) {
            resolveDelegationLaunchConfig(
                from = resumedState.summary.key.engine,
                parentState = resumedState,
                settings = settingsState,
                resolvedCwd = resumedState.summary.cwd ?: resolvedCwd,
                explicitProviderId = if (model.isNullOrBlank()) null else resumedState.providerId ?: "",
                explicitModel = model,
                explicitEffort = effort,
                explicitServiceTier = serviceTier,
                applyUserDefaults = false,
            ).copy(inheritsParent = false)
        } else resolveDelegationLaunchConfig(
            from = from,
            parentState = parentState,
            settings = settingsState,
            resolvedCwd = resolvedCwd,
            explicitTarget = target,
            explicitModel = model,
            explicitEffort = effort,
            explicitServiceTier = serviceTier,
            sessionOverride = parent?.let { sessionOverridesFlow.value[it] },
        )
        val resolvedTarget = launchConfig.target
        val effectiveCwd = resumedState?.summary?.cwd ?: resolvedCwd
        if (cleanResume != null && resumedState == null) {
            respond(from, requestId, "未找到属于当前父会话且目标匹配的子代理会话", false)
            return
        }
        val activeCount = parent?.let(::occupiedSlots) ?: 0
        val targetAvailable = isTargetAvailable(resolvedTarget)
        val allowCustomOpts = !launchConfig.providerId.isNullOrEmpty()
        val reason = validateDelegationRequest(
            delegationEnabled = settingsState.delegationEnabled,
            parent = parent,
            parentIsChild = parentState?.summary?.parent != null && parentState.summary.parentKind != ConversationParentKind.FORK,
            targetAvailable = targetAvailable,
            task = task,
            activeCountForParent = activeCount,
            rawEffort = effort,
            resumeSessionId = cleanResume,
            rawServiceTier = serviceTier,
            customEfforts = if (allowCustomOpts) settingsState.customReasoningEfforts else emptyList(),
            customServiceTiers = if (allowCustomOpts) settingsState.customServiceTiers else emptyList(),
        )
        val providerError = validateDelegationProvider(settingsState, resolvedTarget, launchConfig.providerId)
        if (reason != null || providerError != null) { respond(from, requestId, reason ?: providerError!!, false); return }
        val resolvedParent = parent!!
        val req = PendingRequest.Delegation(
            engine = from,
            requestId = requestId,
            conversation = resolvedParent,
            target = resolvedTarget,
            task = task,
            cwd = effectiveCwd,
            description = cleanDelegationText(description, 120),
            providerId = launchConfig.providerId,
            model = launchConfig.model,
            effort = launchConfig.effort,
            serviceTier = launchConfig.serviceTier,
            resumeSessionId = cleanResume,
            inheritsParent = launchConfig.inheritsParent,
        )
        if (shouldAutoApproveDelegation(from, parentState, settingsState, resolvedTarget, effectiveCwd, resolvedParent in sessionAutoApproved)) {
            startRun(resolvedParent, req, launchConfig)
        } else {
            pendingConfigs[token] = DelegationApprovalSnapshot(
                from = resumedState?.summary?.key?.engine ?: from,
                parent = (resumedState ?: parentState)?.copy(items = emptyList()),
                settings = settingsState,
                cwd = effectiveCwd,
                original = launchConfig,
                resuming = resumedState != null,
            )
            repo.addRequest(req)
        }
    }

    fun resolve(request: PendingRequest.Delegation, decision: Decision) {
        // 弹层可能在请求被取消后才提交；过期审批不能重新启动或重复回包。
        if (repo.requests.value.none { it.engine == request.engine && it.requestId == request.requestId }) return
        repo.removeRequest(request.engine, request.requestId)
        val parent = request.conversation ?: return
        val snapshot = pendingConfigs.remove("${request.engine.id}:${request.requestId}")
        if (snapshot == null) {
            respond(request.engine, request.requestId, "审批配置已过期，请重新发起委派", false)
            return
        }
        val originalConfig = snapshot.original
        when (decision) {
            is Decision.Allow -> {
                val cfg = originalConfig
                startRun(parent, request, cfg, manuallyApproved = true)
            }
            is Decision.AllowForSession -> {
                sessionAutoApproved += parent
                val cfg = originalConfig
                startRun(parent, request, cfg, manuallyApproved = true)
                autoApproveQueuedForParent(parent)
            }
            is Decision.AllowDelegation -> {
                val isResuming = snapshot.resuming
                if (isResuming && (decision.target != request.target || decision.providerId != request.providerId)) {
                    respond(request.engine, request.requestId, "续跑不能切换 Agent 或服务商，请新建委派", false)
                    return
                }
                val override = DelegationOverride(decision.target?.id, decision.providerId, decision.model, decision.effort, decision.serviceTier)
                // 和编辑器使用同一份请求时快照；等待审批期间修改父会话不能静默升级权限或改变模型。
                val cfg = snapshot.edited(override)
                val updated = request.copy(
                    target = cfg.target,
                    providerId = cfg.providerId,
                    model = cfg.model,
                    effort = cfg.effort,
                    serviceTier = cfg.serviceTier,
                    inheritsParent = cfg.inheritsParent,
                )
                if (decision.saveAsSessionOverride && !isResuming) {
                    setSessionOverride(parent, override)
                }
                if (decision.forSession) sessionAutoApproved += parent
                startRun(parent, updated, cfg, manuallyApproved = true)
                if (decision.forSession) autoApproveQueuedForParent(parent)
            }
            is Decision.Deny -> {
                val feedback = decision.reason.trim().takeIf { it.isNotEmpty() }
                val message = if (feedback != null && feedback != "用户拒绝") "用户拒绝了委派：$feedback" else "用户拒绝了委派"
                respond(request.engine, request.requestId, message, false)
                if (decision.interrupt) repo.interrupt(parent)
            }
            else -> respond(request.engine, request.requestId, "用户拒绝了委派", false)
        }
    }

    private fun autoApproveQueuedForParent(parent: ConversationKey) {
        val settingsState = repo.settings.state.value
        val parentState = repo.state(parent)
        val queued = repo.requests.value.filterIsInstance<PendingRequest.Delegation>()
            .filter { it.conversation == parent }
        for (req in queued) {
            val resolvedCwd = req.cwd ?: parentState?.summary?.cwd ?: settingsState.defaultCwd
            if (shouldAutoApproveDelegation(req.engine, parentState, settingsState, req.target, resolvedCwd, sessionAutoApproved = true)) {
                repo.removeRequest(req.engine, req.requestId)
                val snapshot = pendingConfigs.remove("${req.engine.id}:${req.requestId}")
                if (snapshot == null) respond(req.engine, req.requestId, "审批配置已过期，请重新发起委派", false)
                else startRun(parent, req, snapshot.original)
            }
        }
    }

    private fun startRun(parent: ConversationKey, request: PendingRequest.Delegation, launchConfig: DelegationLaunchConfig, manuallyApproved: Boolean = false) {
        val activeCount = occupiedSlots(parent)
        if (activeCount >= MAX_CONCURRENT_DELEGATIONS_PER_PARENT) {
            respond(request.engine, request.requestId, "当前会话并行委派数已达上限（最多 $MAX_CONCURRENT_DELEGATIONS_PER_PARENT 个），请稍后重试", false)
            return
        }
        val token = "${request.engine.id}:${request.requestId}"
        if (token in accepted) return
        val settings = repo.settings.state.value
        val allowCustomOpts = !launchConfig.providerId.isNullOrEmpty()
        val validation = validateDelegationRequest(
            settings.delegationEnabled, parent.takeIf { repo.state(it) != null },
            repo.state(parent)?.summary?.let { it.parent != null && it.parentKind != ConversationParentKind.FORK } == true, isTargetAvailable(launchConfig.target),
            request.task, activeCount, request.effort, request.resumeSessionId,
            rawServiceTier = request.serviceTier,
            customEfforts = if (allowCustomOpts) settings.customReasoningEfforts else emptyList(),
            customServiceTiers = if (allowCustomOpts) settings.customServiceTiers else emptyList(),
        )
        val provider = launchConfig.providerId?.takeIf { it.isNotEmpty() }
        val providerError = provider?.let { id ->
            settings.provider(id)?.takeIf { it.enabled && it.supportsDelegationAgent(launchConfig.target.id) } == null
        } == true
        if (validation != null || providerError) {
            respond(request.engine, request.requestId, validation ?: "所选服务商不可用或不支持目标 Agent", false)
            return
        }
        if (repo.isConversationBusy(parent)) {
            respond(request.engine, request.requestId, "父会话正在处理其他操作，请稍后重试", false)
            return
        }
        val resumeKey = request.resumeSessionId?.let { ConversationKey(launchConfig.target, it) }
        if (resumeKey != null) {
            val state = repo.state(resumeKey)
            if (!canResumeDelegationChild(state, parent, ownedByAnotherRun = owns(resumeKey)) || repo.isConversationBusy(resumeKey)) {
                respond(request.engine, request.requestId, "子代理不存在、不属于当前会话或正在运行，请稍后重试", false)
                return
            }
            if ((state?.providerId ?: "") != launchConfig.providerId) {
                respond(request.engine, request.requestId, "续跑不能切换服务商，请新建委派", false)
                return
            }
        }
        accepted += token
        val itemId = delegationItemId(request.engine, request.requestId)
        val entry = ActiveRun(parent, request, launchConfig, itemId, System.currentTimeMillis(), allowTrust = manuallyApproved)
        // 主线程无挂起地预留；不能等 load() 返回后才登记 child。
        if (resumeKey != null) {
            resumeReservations[resumeKey] = entry
            entry.child = resumeKey
        }
        active[itemId] = entry
        publishActive()
        syncCodexDelegationToHub(entry, status = "running", ok = false)
        // 先登记 Job，再启动；避免同步完成时留下没有归属的任务。
        entry.job = repo.scope.launch(start = CoroutineStart.LAZY) { run(parent, entry) }
        entry.job!!.start()
    }

    /** 取消指定委派卡片（[itemId] 非空）或取消父会话全部进行中的委派（[itemId] 为空）。 */
    suspend fun cancel(parent: ConversationKey, itemId: String? = null) {
        val targets = if (itemId != null) {
            listOfNotNull(active[itemId]?.takeIf { it.parent == parent })
        } else {
            active.values.filter { it.parent == parent }.toList()
        }
        if (itemId == null) {
            preparing.values.filter { it.parent == parent }.forEach { it.cancel() }
            val pending = repo.requests.value.filterIsInstance<PendingRequest.Delegation>()
                .filter { it.conversation == parent }
            for (req in pending) {
                repo.removeRequest(req.engine, req.requestId)
                pendingConfigs.remove("${req.engine.id}:${req.requestId}")
                respond(req.engine, req.requestId, "用户取消了委派", false)
            }
        }
        // 占位必须保留到本地 Job 和远端 interrupt 都结束，否则迟到中断会误伤续跑。
        val claimed = targets.filter { !it.cancelling }.onEach {
            it.cancelling = true
            it.liveActivity = "正在取消…"
            it.job?.cancel()
        }.toSet()
        publishActive()
        // 一次认领全部条目后必须不可取消地清完，避免等到另一个取消者时遗留已认领任务。
        withContext(NonCancellable) {
            for (entry in claimed) {
                try {
                    entry.job?.cancelAndJoin()
                    if (entry.invalidated) continue
                    var interruptError: String? = null
                    entry.child?.let { child ->
                        interruptError = interruptDelegatedChild { repo.adapter(child.engine).interrupt(child) }
                        if (interruptError == null) uncertainInterrupts -= child
                        else if (!entry.invalidated) {
                            uncertainInterrupts[child] = parent
                            repo.notify("子代理中断未确认：$interruptError；请再次停止或重连后续跑")
                        }
                    }
                    if (entry.invalidated) continue
                    val elapsed = (System.currentTimeMillis() - entry.startedAtMs).coerceAtLeast(0L)
                    repo.mutateItem<TimelineItem>(parent, entry.itemId, { null }) {
                        if (it is TimelineItem.Delegation) it.copy(
                            result = if (interruptError == null) "已取消委派" else "中断未确认：$interruptError",
                            status = if (interruptError == null) ItemStatus.DECLINED else ItemStatus.FAILED,
                            durationMs = elapsed, liveActivity = null, awaitingApproval = false,
                        ) else it
                    }
                    finish(entry, if (interruptError == null) "用户取消了委派" else "委派中断未确认：$interruptError", false)
                } finally {
                    release(entry)
                    entry.cancelled.complete(Unit)
                }
            }
            for (entry in targets) if (entry !in claimed) entry.cancelled.await()
        }
    }

    private fun release(entry: ActiveRun) {
        entry.request.resumeSessionId?.let { resumeReservations.remove(ConversationKey(entry.launchConfig.target, it), entry) }
        if (active.remove(entry.itemId, entry)) {
            accepted -= "${entry.request.engine.id}:${entry.request.requestId}"
        }
        publishActive()
    }

    internal fun owns(key: ConversationKey): Boolean =
        key in uncertainInterrupts || key in resumeReservations || active.values.any { it.child == key }

    internal fun keepsLoaded(key: ConversationKey): Boolean = owns(key) || active.values.any { it.parent == key }

    internal fun confirmInterrupted(key: ConversationKey) { uncertainInterrupts -= key }

    /** 返回是否已中断该子会话，仓库不得再补发第二次中断。 */
    suspend fun cancelConversation(key: ConversationKey): Boolean {
        val owners = active.values.filter { it.child == key || resumeReservations[key] === it }.toList()
        owners.forEach { cancel(it.parent, it.itemId) }
        cancel(key)
        return owners.isNotEmpty()
    }

    fun clearSession(parent: ConversationKey) {
        sessionAutoApproved -= parent
        sessionOverridesFlow.value = sessionOverridesFlow.value - parent
    }

    fun reset() {
        preparing.values.toList().forEach { it.cancel() }
        preparing.clear()
        uncertainInterrupts.clear()
        for (entry in active.values.toList()) {
            entry.invalidated = true
            entry.responded = true
            entry.cancelled.complete(Unit)
            entry.job?.cancel()
            val elapsed = (System.currentTimeMillis() - entry.startedAtMs).coerceAtLeast(0L)
            repo.mutateItem<TimelineItem>(entry.parent, entry.itemId, { null }) {
                if (it is TimelineItem.Delegation && it.status == ItemStatus.RUNNING) {
                    it.copy(
                        result = "运行环境已重置，委派中断",
                        status = ItemStatus.FAILED,
                        durationMs = elapsed,
                        liveActivity = null,
                        awaitingApproval = false,
                    )
                } else it
            }
        }
        active.clear()
        resumeReservations.clear()
        pendingConfigs.clear()
        accepted.clear()
        sessionAutoApproved.clear()
        sessionOverridesFlow.value = emptyMap()
        publishActive()
    }

    private suspend fun run(parent: ConversationKey, entry: ActiveRun) {
        val request = entry.request
        val launch = entry.launchConfig
        val resumed = !request.resumeSessionId.isNullOrBlank()
        repo.upsertItem(
            parent,
            TimelineItem.Delegation(
                id = entry.itemId,
                target = launch.target,
                task = request.task,
                child = null,
                result = null,
                status = ItemStatus.RUNNING,
                description = request.description,
                model = launch.model,
                effort = launch.effort,
                resumed = resumed,
                inheritsParent = launch.inheritsParent,
                startedAtMs = entry.startedAtMs,
                liveActivity = if (resumed) "正在恢复子代理上下文" else "正在创建子代理会话",
            ),
        )
        var observerJob: Job? = null
        var baselineItems = 0
        try {
            ensureRunActive(entry)
            val cwd = request.cwd ?: repo.settings.state.value.defaultCwd
            // 只有这次人工确认可建立新信任；自动批准不能恢复被用户撤销的信任。
            val trustedProjects = repo.settings.state.value.trustedProjects
            validateDelegationTrust(launch.target, cwd, trustedProjects, entry.allowTrust)?.let { error(it) }
            if (launch.target == EngineKind.CLAUDE && cwd !in trustedProjects) {
                repo.settings.trust(cwd)
            }
            val child = resolveOrCreateChild(parent, entry, cwd)
            entry.child = child
            ensureRunActive(entry)
            publishActive()
            repo.mutateItem<TimelineItem>(parent, entry.itemId, { null }) {
                if (it is TimelineItem.Delegation) it.copy(child = child) else it
            }
            baselineItems = repo.state(child)?.items?.size ?: 0
            val titleLabel = request.description ?: request.task.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(40) ?: "子任务"
            if (!resumed) {
                repo.update(child) {
                    it.copy(
                        summary = it.summary.copy(
                            title = "子代理：$titleLabel",
                            parent = parent,
                            parentKind = ConversationParentKind.DELEGATION,
                        ),
                    )
                }
            } else if (repo.state(child)?.model != launch.model && launch.model != null) {
                repo.adapter(launch.target).setModel(child, launch.model)
                ensureRunActive(entry)
            }
            if (repo.state(child)?.effort != launch.effort && (launch.effort != null || (resumed && launch.target in setOf(EngineKind.CODEX, EngineKind.CLAUDE)))) {
                repo.adapter(launch.target).setEffort(child, launch.effort)
                ensureRunActive(entry)
            }
            if (launch.target.isCodexFamily && repo.state(child)?.serviceTier != launch.serviceTier && (launch.serviceTier != null || resumed)) {
                repo.codexFor(launch.target).setServiceTier(child, launch.serviceTier)
                ensureRunActive(entry)
            }
            repo.persistOptions(child)
            val effectiveModel = repo.state(child)?.model
            val effectiveEffort = repo.state(child)?.effort
            entry.effectiveModel = effectiveModel
            entry.effectiveEffort = effectiveEffort
            entry.liveActivity = "正在执行任务"
            publishActive()
            repo.mutateItem<TimelineItem>(parent, entry.itemId, {
                TimelineItem.Delegation(
                    id = entry.itemId,
                    target = launch.target,
                    task = request.task,
                    child = child,
                    result = null,
                    status = ItemStatus.RUNNING,
                    description = request.description,
                    model = effectiveModel,
                    effort = effectiveEffort,
                    resumed = resumed,
                    inheritsParent = launch.inheritsParent,
                    startedAtMs = entry.startedAtMs,
                    liveActivity = "正在执行任务",
                )
            }) { existing ->
                if (existing is TimelineItem.Delegation) {
                    existing.copy(
                        child = child,
                        model = effectiveModel,
                        effort = effectiveEffort,
                        liveActivity = "正在执行任务",
                    )
                } else existing
            }
            observerJob = repo.scope.launch {
                combine(repo.conversations, repo.requests) { all, reqs ->
                    summarizeDelegationChildProgress(
                        childState = all[child],
                        baselineItemCount = baselineItems,
                        awaitingApproval = reqs.any { it.conversation == child },
                    )
                }.distinctUntilChanged().conflate().collect { telemetry ->
                    if (entry.cancelling || entry.invalidated) return@collect
                    entry.toolCount = telemetry.toolCount
                    entry.fileEditCount = telemetry.fileEditCount
                    entry.liveActivity = telemetry.liveActivity
                    entry.awaitingApproval = telemetry.awaitingApproval
                    publishActive()
                    repo.mutateItem<TimelineItem>(parent, entry.itemId, { null }) { existing ->
                        if (existing is TimelineItem.Delegation && existing.status == ItemStatus.RUNNING) {
                            existing.copy(
                                toolCount = telemetry.toolCount,
                                fileEditCount = telemetry.fileEditCount,
                                liveActivity = telemetry.liveActivity,
                                awaitingApproval = telemetry.awaitingApproval,
                            )
                        } else existing
                    }
                    delay(220L)
                }
            }
            // 无固定总时长限制：与普通长轮次一致，持续执行直至子代理完成、出错或被用户/父会话中断。
            ensureRunActive(entry)
            check(isTargetAvailable(launch.target)) { "目标 Agent 已停用" }
            validateDelegationProvider(repo.settings.state.value, launch.target, launch.providerId)?.let { error(it) }
            if (launch.target == EngineKind.CLAUDE) {
                check(cwd in repo.settings.state.value.trustedProjects) { "项目已取消信任，请重新确认" }
            }
            val result = repo.adapter(launch.target).runTask(child, request.task)
            ensureRunActive(entry)
            observerJob.cancel()
            val finalTelemetry = summarizeDelegationChildProgress(
                childState = repo.state(child),
                baselineItemCount = baselineItems,
                awaitingApproval = false,
            )
            val durationMs = (System.currentTimeMillis() - entry.startedAtMs).coerceAtLeast(0L)
            val (cardText, replyText) = formatDelegationResultForParent(
                target = launch.target,
                child = child,
                rawResult = result,
                durationMs = durationMs,
                toolCount = finalTelemetry.toolCount,
                fileEditCount = finalTelemetry.fileEditCount,
            )
            repo.mutateItem<TimelineItem>(parent, entry.itemId, {
                TimelineItem.Delegation(
                    id = entry.itemId,
                    target = launch.target,
                    task = request.task,
                    child = child,
                    result = cardText,
                    status = ItemStatus.COMPLETED,
                    description = request.description,
                    model = effectiveModel,
                    effort = effectiveEffort,
                    resumed = resumed,
                    inheritsParent = launch.inheritsParent,
                    startedAtMs = entry.startedAtMs,
                    durationMs = durationMs,
                    toolCount = finalTelemetry.toolCount,
                    fileEditCount = finalTelemetry.fileEditCount,
                )
            }) { existing ->
                if (existing is TimelineItem.Delegation) {
                    existing.copy(
                        child = child,
                        result = cardText,
                        status = ItemStatus.COMPLETED,
                        durationMs = durationMs,
                        toolCount = finalTelemetry.toolCount,
                        fileEditCount = finalTelemetry.fileEditCount,
                        liveActivity = null,
                        awaitingApproval = false,
                    )
                } else existing
            }
            finish(entry, replyText, true)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            ensureRunActive(entry)
            val message = error.message ?: "委派失败"
            val durationMs = (System.currentTimeMillis() - entry.startedAtMs).coerceAtLeast(0L)
            val finalTelemetry = entry.child?.let { child ->
                summarizeDelegationChildProgress(repo.state(child), baselineItems, awaitingApproval = false)
            }
            repo.mutateItem<TimelineItem>(parent, entry.itemId, { null }) {
                if (it is TimelineItem.Delegation) {
                    it.copy(
                        result = message,
                        status = ItemStatus.FAILED,
                        durationMs = durationMs,
                        toolCount = finalTelemetry?.toolCount ?: it.toolCount,
                        fileEditCount = finalTelemetry?.fileEditCount ?: it.fileEditCount,
                        liveActivity = null,
                        awaitingApproval = false,
                    )
                } else it
            }
            finish(entry, "委派失败：$message", false)
        } finally {
            observerJob?.cancel()
            if (!entry.cancelling) release(entry)
        }
    }

    private suspend fun ensureRunActive(entry: ActiveRun) {
        currentCoroutineContext().ensureActive()
        if (entry.invalidated || entry.cancelling || active[entry.itemId] !== entry) {
            throw CancellationException("委派已取消或运行环境已重置")
        }
    }

    private suspend fun resolveOrCreateChild(
        parent: ConversationKey,
        entry: ActiveRun,
        cwd: String,
    ): ConversationKey {
        val request = entry.request
        val launch = entry.launchConfig
        val resumeId = request.resumeSessionId?.takeIf { it.isNotBlank() }
        if (resumeId != null) {
            val existingKey = ConversationKey(launch.target, resumeId)
            val existingState = repo.state(existingKey)
                ?: error("未找到可复用的 ${launch.target.label} 子代理会话（$resumeId）")
            check(existingState.summary.parent == parent) { "不能复用其他会话派生的子代理（$resumeId）" }
            val ownedByAnotherRun = active.values.any { it !== entry && it.child == existingKey }
            check(resumeReservations[existingKey] === entry &&
                canResumeDelegationChild(existingState, parent, ownedByAnotherRun)) {
                "该子代理会话正在执行其他任务，请等待完成后再续跑"
            }
            if (!existingState.loaded) repo.loadForDelegation(existingKey)
            ensureRunActive(entry)
            val loaded = repo.state(existingKey) ?: error("子代理会话已被删除")
            check(resumeReservations[existingKey] === entry && canResumeDelegationChild(
                loaded, parent, active.values.any { it !== entry && it.child == existingKey },
            )) { "子代理会话正在运行或已不属于当前父会话" }
            check((loaded.providerId ?: "") == launch.providerId && loaded.summary.cwd == cwd) {
                "子代理服务商或工作目录已改变，请重新发起委派"
            }
            check(!repo.isConversationBusy(existingKey)) { "子代理正在处理其他操作" }
            return existingKey
        }
        return repo.create(
            launch.target,
            cwd,
            CreateOptions(
                providerId = launch.providerId,
                model = launch.model,
                effort = launch.effort,
                permissionMode = launch.permissionMode,
                approvalsReviewer = launch.approvalsReviewer,
                reasoningSummary = launch.reasoningSummary,
                serviceTier = launch.serviceTier,
                fastMode = launch.fastMode,
                collaborationMode = launch.collaborationMode,
                webSearch = launch.webSearch,
                inheritConfiguration = launch.inheritConfiguration,
                parent = parent,
                parentKind = ConversationParentKind.DELEGATION,
                allowDelegation = false,
            ),
        )
    }

    private fun finish(entry: ActiveRun, text: String, success: Boolean) {
        if (entry.responded) return
        entry.responded = true
        syncCodexDelegationToHub(
            entry = entry,
            status = if (success) "completed" else "failed",
            ok = success,
            text = text,
            finishedAtMs = System.currentTimeMillis(),
        )
        respond(entry.request.engine, entry.request.requestId, text, success)
    }

    /** 将 Codex 原生动态工具触发的委派同步到 Agent Hub 统一委派账本，便于 Antigravity/Claude/其他会话跨会话只读查询。 */
    private fun syncCodexDelegationToHub(
        entry: ActiveRun,
        status: String,
        ok: Boolean,
        text: String = "",
        finishedAtMs: Long? = null,
    ) {
        if (entry.request.engine != EngineKind.CODEX) return
        val safeJobId = entry.itemId.replace(Regex("[^a-zA-Z0-9._:-]"), "_").take(128)
        val params = jsonOf(
            "jobId" to safeJobId,
            "sourceAgent" to entry.request.engine.id,
            "sourceSessionId" to entry.parent.id,
            "parentKey" to "${entry.request.engine.id}:${entry.parent.id}",
            "targetAgent" to entry.launchConfig.target.id,
            "description" to (entry.request.description ?: ""),
            "model" to (entry.effectiveModel ?: entry.launchConfig.model ?: ""),
            "effort" to (entry.effectiveEffort ?: entry.launchConfig.effort ?: ""),
            "status" to status,
            "startedAt" to entry.startedAtMs,
            "ok" to ok,
            "text" to text.take(MAX_DELEGATION_RESULT_CHARS),
        ).apply {
            if (finishedAtMs != null) put("finishedAt", finishedAtMs)
        }
        repo.scope.launch {
            runCatching {
                repo.runtime.hubRequest(
                    "hostControl/call",
                    jsonOf("action" to "delegateRecord", "params" to params, "engine" to "codex"),
                    timeoutMs = 10_000,
                )
            }
        }
    }

    private fun respond(from: EngineKind, requestId: Any, text: String, success: Boolean) {
        try {
            when {
                from.isCodexFamily -> repo.codexFor(from).respondToolCall(requestId, text, success)
                from.isClaudeFamily -> repo.claudeFor(from).respondDelegation(requestId, text, success)
                else -> repo.runtime.hubRespond(requestId, jsonOf("ok" to success, "text" to text))
            }
        } catch (error: Exception) { repo.notify("无法回传委派结果：${error.message}") }
    }
}
