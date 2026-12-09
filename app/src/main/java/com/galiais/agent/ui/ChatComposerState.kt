package com.galiais.agent.ui

import com.galiais.agent.engine.TimelineItem

internal data class ApprovalDockBudget(
    val maxPlanHeightDp: Float?,
    val maxComposerHeightDp: Float?,
    val guaranteedApprovalHeightDp: Float,
)

/** Cap the other dock sections proportionally so approvals always have room to scroll. */
internal fun computeApprovalDockBudget(
    availableHeightDp: Float,
    hasRequests: Boolean,
    hasLivePlan: Boolean,
): ApprovalDockBudget {
    if (!hasRequests || availableHeightDp <= 0f || !availableHeightDp.isFinite()) {
        return ApprovalDockBudget(null, null, 0f)
    }
    val planMax = if (hasLivePlan) {
        (availableHeightDp * 0.20f).coerceIn(0f, minOf(88f, availableHeightDp * 0.22f))
    } else 0f
    val composerShare = if (hasLivePlan) 0.34f else 0.42f
    val composerMax = (availableHeightDp * composerShare).coerceAtMost(180f)
    val guaranteed = (availableHeightDp - planMax - composerMax).coerceAtLeast(0f)
    return ApprovalDockBudget(planMax, composerMax, guaranteed)
}

enum class ComposerPrimaryAction { SEND, STEER, RESEND, INTERRUPT }

enum class SendBlockReason {
    NONE, PLUGIN_DRIVER_MISSING, RUNTIME_NOT_READY, SESSION_LOADING, NEEDS_TRUST,
    PROVIDER_DELETED, PROVIDER_DISABLED, APPROVAL_PENDING, REVERTING, EMPTY_PAYLOAD, RUNNING_NO_STEER,
}

data class ComposerStateSnapshot(
    val canEditDraft: Boolean,
    val canSendPrimary: Boolean,
    val canQueue: Boolean,
    val primaryAction: ComposerPrimaryAction,
    val primaryLabel: String,
    val blockReason: SendBlockReason,
    val blockBannerText: String?,
)

/** Sending prerequisites never prevent composing the next message. */
fun computeComposerState(
    pluginDriverMissing: Boolean = false,
    runtimeReady: Boolean = true,
    sessionLoaded: Boolean = true,
    needsTrust: Boolean = false,
    providerDeleted: Boolean = false,
    providerDisabled: Boolean = false,
    awaitingApproval: Boolean = false,
    reverting: Boolean = false,
    running: Boolean = false,
    canSteerMode: Boolean = false,
    editingPreviousMessage: Boolean = false,
    hasText: Boolean = false,
    hasImages: Boolean = false,
    hasDocument: Boolean = false,
    submitting: Boolean = false,
): ComposerStateSnapshot {
    val steer = running && canSteerMode && !editingPreviousMessage && !hasDocument
    val reason = when {
        pluginDriverMissing -> SendBlockReason.PLUGIN_DRIVER_MISSING
        providerDeleted -> SendBlockReason.PROVIDER_DELETED
        providerDisabled -> SendBlockReason.PROVIDER_DISABLED
        !runtimeReady -> SendBlockReason.RUNTIME_NOT_READY
        !sessionLoaded -> SendBlockReason.SESSION_LOADING
        needsTrust -> SendBlockReason.NEEDS_TRUST
        awaitingApproval -> SendBlockReason.APPROVAL_PENDING
        reverting || submitting -> SendBlockReason.REVERTING
        running && !steer -> SendBlockReason.RUNNING_NO_STEER
        !hasText && !hasImages && !hasDocument -> SendBlockReason.EMPTY_PAYLOAD
        else -> SendBlockReason.NONE
    }
    val action = when {
        editingPreviousMessage -> ComposerPrimaryAction.RESEND
        steer -> ComposerPrimaryAction.STEER
        running -> ComposerPrimaryAction.INTERRUPT
        else -> ComposerPrimaryAction.SEND
    }
    val banner = when (reason) {
        SendBlockReason.PLUGIN_DRIVER_MISSING -> "插件驱动未加载，请启用或重新安装驱动"
        SendBlockReason.PROVIDER_DELETED -> "服务商已删除，请切换服务商后发送"
        SendBlockReason.PROVIDER_DISABLED -> "服务商已停用，请切换或启用服务商后发送"
        SendBlockReason.RUNTIME_NOT_READY -> "运行环境准备中，可先编辑草稿"
        SendBlockReason.SESSION_LOADING -> "正在加载会话，可先编辑草稿"
        SendBlockReason.NEEDS_TRUST -> "信任此项目后即可发送，草稿会保留"
        SendBlockReason.APPROVAL_PENDING -> "请先处理待确认请求，草稿会保留"
        SendBlockReason.REVERTING -> when {
            reverting -> if (hasText || hasImages || hasDocument) "正在回退会话，草稿会保留" else "正在回退会话…"
            submitting -> if (hasText || hasImages || hasDocument) "正在提交消息，草稿会保留" else "正在提交消息…"
            else -> "正在回退会话…"
        }
        SendBlockReason.RUNNING_NO_STEER -> "任务运行中，可先编辑下一条消息"
        SendBlockReason.NONE, SendBlockReason.EMPTY_PAYLOAD -> null
    }
    return ComposerStateSnapshot(
        canEditDraft = !pluginDriverMissing,
        canSendPrimary = reason == SendBlockReason.NONE,
        canQueue = reason == SendBlockReason.NONE && steer && hasText && !hasImages && !hasDocument,
        primaryAction = action,
        primaryLabel = when {
            editingPreviousMessage -> "重发"
            steer -> "引导"
            else -> "发送"
        },
        blockReason = reason,
        blockBannerText = banner,
    )
}

enum class ChatTopBarStatus { IDLE, RUNNING, AWAITING_APPROVAL, PROVIDER_DELETED, PROVIDER_DISABLED }

fun computeChatTopBarStatus(
    running: Boolean,
    awaitingApproval: Boolean,
    providerDeleted: Boolean,
    providerDisabled: Boolean,
): ChatTopBarStatus = when {
    running && awaitingApproval -> ChatTopBarStatus.AWAITING_APPROVAL
    providerDeleted -> ChatTopBarStatus.PROVIDER_DELETED
    providerDisabled -> ChatTopBarStatus.PROVIDER_DISABLED
    running -> ChatTopBarStatus.RUNNING
    else -> ChatTopBarStatus.IDLE
}

data class ChatSearchMatch(val turnIndex: Int, val turnId: String, val snippet: String, val itemId: String? = null)

/** One match per turn, with a short excerpt of the first matching field. */
fun findTurnSearchMatches(blocks: List<TurnBlock>, query: String): List<ChatSearchMatch> {
    val needle = query.trim()
    if (needle.isEmpty()) return emptyList()
    return blocks.mapIndexedNotNull { index, block ->
        val fields = sequence {
            block.userMessage?.let { yield(it.id to it.text) }
            block.finalMessage?.let { yield(it.id to it.text) }
            for (item in block.traceItems + block.planItems + block.visualToolCalls + block.questionMessages + block.receipts + block.trailingNotices) {
                when (item) {
                    is TimelineItem.UserMessage -> yield(item.id to item.text)
                    is TimelineItem.AgentMessage -> yield(item.id to item.text)
                    is TimelineItem.Reasoning -> yield(item.id to item.summaryText)
                    is TimelineItem.CommandRun -> {
                        yield(item.id to item.command)
                        item.actionSummary?.let { yield(item.id to it) }
                        yield(item.id to item.output)
                    }
                    is TimelineItem.ToolCall -> {
                        yield(item.id to item.name)
                        yield(item.id to item.input)
                        item.result?.let { yield(item.id to it) }
                    }
                    is TimelineItem.FileEdit -> item.changes.forEach { yield(item.id to it.path) }
                    is TimelineItem.Plan -> {
                        yield(item.id to item.title)
                        yield(item.id to item.text)
                        item.summary?.let { yield(item.id to it) }
                        item.filePath?.let { yield(item.id to it) }
                    }
                    is TimelineItem.Delegation -> {
                        item.description?.let { yield(item.id to it) }
                        yield(item.id to item.task)
                        item.result?.let { yield(item.id to it) }
                    }
                    is TimelineItem.InteractionReceipt -> {
                        yield(item.id to item.title)
                        item.entries.forEach { (name, value) -> yield(item.id to "$name: $value") }
                    }
                    is TimelineItem.Notice -> yield(item.id to item.text)
                }
            }
            block.editedFiles.forEach { yield(null to it.path) }
        }
        val (itemId, field) = fields.firstOrNull { it.second.contains(needle, ignoreCase = true) } ?: return@mapIndexedNotNull null
        val position = field.indexOf(needle, ignoreCase = true)
        val start = (position - 36).coerceAtLeast(0)
        val end = (start + 126).coerceAtMost(field.length)
        val snippet = (if (start > 0) "…" else "") +
            field.substring(start, end).replace(Regex("\\s+"), " ").trim() +
            (if (end < field.length) "…" else "")
        ChatSearchMatch(index, block.id, snippet, itemId)
    }
}
