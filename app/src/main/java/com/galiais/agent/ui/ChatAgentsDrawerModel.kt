package com.galiais.agent.ui

import androidx.compose.runtime.Immutable
import com.galiais.agent.engine.ActiveDelegationInfo
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationParentKind
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.engine.TimelineItem
import org.json.JSONObject
import kotlin.math.abs

internal enum class NativeSubagentSource(val label: String) {
    CLAUDE("Claude 子代理"),
    CODEX("Codex 子代理"),
    ANTIGRAVITY("Antigravity 子代理"),
    GENERIC("原生子代理"),
}

@Immutable
internal data class NativeSubagentEntry(
    val id: String,
    val title: String,
    val role: String?,
    val summary: String,
    val status: ItemStatus,
    val source: NativeSubagentSource,
    val toolName: String,
    val input: String,
    val result: String?,
    val agentHintId: String?,
)

@Immutable
internal data class SessionAgentsDrawerSnapshot(
    val currentKey: ConversationKey,
    val rootKey: ConversationKey,
    val parentKey: ConversationKey?,
    val pendingDelegations: List<PendingRequest.Delegation>,
    val runningDelegations: List<ActiveDelegationInfo>,
    val runningOrphanChildren: List<ConversationState>,
    val runningNativeSubagents: List<NativeSubagentEntry>,
    val otherRunningDelegations: List<ActiveDelegationInfo>,
    val finishedChildren: List<ConversationState>,
    val finishedNativeSubagents: List<NativeSubagentEntry>,
) {
    val activeCurrentCount: Int
        get() = pendingDelegations.size + runningDelegations.size + runningOrphanChildren.size + runningNativeSubagents.size

    val totalActiveCount: Int
        get() = activeCurrentCount + otherRunningDelegations.size

    val awaitingApprovalCount: Int
        get() = pendingDelegations.size + runningDelegations.count { it.awaitingApproval }

    val historyCount: Int
        get() = finishedChildren.size + finishedNativeSubagents.size
}

private val AGENT_HINT_ID_RE = Regex("""(?:agentId|agent_id|conversationId|conversation_id)["']?\s*[:=]\s*["']?([A-Za-z0-9_-]{3,})""", RegexOption.IGNORE_CASE)
private val COLLAPSE_WS_RE = Regex("\\s+")

private val NON_EXEC_SUBAGENT_TOOLS = setOf(
    "define_subagent",
    "manage_subagents",
    "list_subagents",
    "kill_subagent",
)

private val SOLBRAID_DELEGATE_TOOLS = setOf(
    "delegate_to_agent",
    "delegate_to_codex",
    "delegate_to_claude",
    "mcp_galiais_delegate_to_agent",
    "mcp_galiais_delegate_to_codex",
)

internal fun isNativeSubagentToolCall(item: TimelineItem.ToolCall): Boolean {
    val clean = item.name.trim().removePrefix("Run ").trim()
    val lower = clean.lowercase()
    if (lower.isEmpty()) return false
    if (lower in SOLBRAID_DELEGATE_TOOLS || lower.contains("delegate_to_")) return false
    if (lower in NON_EXEC_SUBAGENT_TOOLS) return false
    if (lower == "swarm") {
        val action = runCatching {
            val raw = item.input.trim()
            if (raw.startsWith("{")) JSONObject(raw).optString("action").trim().lowercase() else ""
        }.getOrDefault("")
        return action.isEmpty() || action == "add"
    }
    return lower == "agent" ||
        lower == "task" ||
        lower == "invoke_subagent" ||
        lower == "spawn_agent" ||
        lower == "run_workflow" ||
        lower.contains("subagent") ||
        lower.contains("collab") ||
        clean.startsWith("子代理")
}

internal fun extractNativeSubagent(item: TimelineItem.ToolCall): NativeSubagentEntry? {
    if (!isNativeSubagentToolCall(item)) return null
    val cleanName = item.name.trim().removePrefix("Run ").trim()
    val lower = cleanName.lowercase()
    val obj = runCatching {
        val raw = item.input.trim()
        if (raw.startsWith("{")) JSONObject(raw) else null
    }.getOrNull()
    fun str(vararg keys: String): String? = keys.firstNotNullOfOrNull { k ->
        obj?.optString(k)?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
    }

    val role = str("Role", "role", "subagent_type", "TypeName", "type", "name")
    val desc = str("description", "Description", "title", "brief")
    val prompt = str("prompt", "Prompt", "task", "Task")
    val rawPlain = item.input.trim().takeIf { it.isNotEmpty() && !it.startsWith("{") && it != "null" }

    val title = desc ?: role ?: cleanName.removePrefix("子代理").trim().ifBlank { cleanName }
    val summary = (prompt ?: desc ?: rawPlain ?: "").replace(COLLAPSE_WS_RE, " ").trim().take(220)
    val source = when {
        lower == "agent" || lower == "task" -> NativeSubagentSource.CLAUDE
        lower == "invoke_subagent" || lower == "swarm" -> NativeSubagentSource.ANTIGRAVITY
        lower == "spawn_agent" || lower.contains("collab") || cleanName.startsWith("子代理") -> NativeSubagentSource.CODEX
        else -> NativeSubagentSource.GENERIC
    }
    val hintId = AGENT_HINT_ID_RE.find(item.result.orEmpty())?.groupValues?.getOrNull(1)
        ?: AGENT_HINT_ID_RE.find(item.input)?.groupValues?.getOrNull(1)
        ?: item.id.takeIf { it.isNotBlank() }

    return NativeSubagentEntry(
        id = item.id,
        title = title.take(96),
        role = role?.takeIf { it != title }?.take(48),
        summary = summary,
        status = item.status,
        source = source,
        toolName = cleanName,
        input = item.input,
        result = item.result,
        agentHintId = hintId,
    )
}

internal fun buildSessionAgentsDrawerSnapshot(
    currentKey: ConversationKey,
    allConversations: Map<ConversationKey, ConversationState>,
    activeDelegations: List<ActiveDelegationInfo>,
    pendingRequests: List<PendingRequest>,
): SessionAgentsDrawerSnapshot {
    val currentState = allConversations[currentKey]
    val parentKey = currentState?.summary?.parent
    val rootKey = parentKey ?: currentKey
    val rootState = allConversations[rootKey]

    val pendingDelegations = pendingRequests
        .filterIsInstance<PendingRequest.Delegation>()
        .filter { it.conversation == rootKey || it.conversation == currentKey }

    val runningDelegations = activeDelegations
        .filter { it.parent == rootKey }
        .sortedWith(compareByDescending<ActiveDelegationInfo> { it.awaitingApproval }.thenByDescending { it.startedAtMs })

    val otherRunningDelegations = activeDelegations
        .filter { it.parent != rootKey }
        .sortedWith(compareByDescending<ActiveDelegationInfo> { it.awaitingApproval }.thenByDescending { it.startedAtMs })

    val trackedChildren = runningDelegations.mapNotNull { it.child }.toSet()
    val untrackChildren = allConversations.values
        .filter {
            it.summary.parent == rootKey &&
                it.summary.parentKind != ConversationParentKind.FORK &&
                it.summary.key !in trackedChildren
        }

    val runningOrphanChildren = untrackChildren
        .filter { it.running }
        .sortedByDescending { it.summary.updatedAt }

    val finishedChildren = untrackChildren
        .filterNot { it.running }
        .sortedByDescending { it.summary.updatedAt }

    val rawItems = buildList {
        rootState?.items?.let(::addAll)
        if (currentKey != rootKey) {
            val seen = mapTo(HashSet()) { it.id }
            currentState?.items?.forEach { if (seen.add(it.id)) add(it) }
        }
    }
    val nativeSubagents = rawItems
        .filterIsInstance<TimelineItem.ToolCall>()
        .mapNotNull(::extractNativeSubagent)

    val runningNative = nativeSubagents.filter { it.status == ItemStatus.RUNNING }.asReversed()
    val finishedNative = nativeSubagents.filterNot { it.status == ItemStatus.RUNNING }.asReversed()

    return SessionAgentsDrawerSnapshot(
        currentKey = currentKey,
        rootKey = rootKey,
        parentKey = parentKey,
        pendingDelegations = pendingDelegations,
        runningDelegations = runningDelegations,
        runningOrphanChildren = runningOrphanChildren,
        runningNativeSubagents = runningNative,
        otherRunningDelegations = otherRunningDelegations,
        finishedChildren = finishedChildren,
        finishedNativeSubagents = finishedNative,
    )
}

/** 判别水平拖拽意图：避免垂直滚动列表与轻微斜滑误触右侧边栏。 */
internal fun isHorizontalDrawerDrag(dx: Float, dy: Float, touchSlopPx: Float): Boolean =
    abs(dx) > touchSlopPx && abs(dx) > abs(dy) * 1.35f

/** 松手后决定右侧边栏吸附展开或收起：支持快速轻扫（fling）与拖动距离阈值。 */
internal fun shouldOpenDrawerOnRelease(openFraction: Float, velocityPxPerSec: Float): Boolean = when {
    velocityPxPerSec <= -420f -> true
    velocityPxPerSec >= 420f -> false
    else -> openFraction >= 0.28f
}
