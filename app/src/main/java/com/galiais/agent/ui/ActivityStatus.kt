package com.galiais.agent.ui

import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.TimelineItem

private val statusWhitespace = Regex("\\s+")
private val statusLink = Regex("\\[([^]\\n]+)]\\([^)]*\\)")

/** Use real summary text, including providers that send plain text instead of Markdown headings. */
internal fun reasoningActivityLabel(summary: String, title: String? = reasoningPreview(summary, true).title): String? {
    if (!title.isNullOrBlank()) return compactActivityText(title)
    var end = summary.length
    while (end > 0 && summary[end - 1].isWhitespace()) end--
    if (end == 0) return null
    val start = summary.lastIndexOf('\n', end - 1) + 1
    val line = summary.substring(start, minOf(end, start + 180)).trim()
    // A heading still arriving must not expose its Markdown delimiters.
    if (line.startsWith("**") && !line.drop(2).contains("**")) return null
    return compactActivityText(line)
}

private fun compactActivityText(text: String): String? = text.take(180)
    .replace(statusLink, "$1")
    .replace("**", "").replace("`", "").trimStart('#', ' ', '\t')
    .replace(statusWhitespace, " ").trim().takeIf { it.isNotEmpty() }

private fun TimelineItem.isActiveActivity(): Boolean = when (this) {
    is TimelineItem.CommandRun -> status == ItemStatus.RUNNING
    is TimelineItem.FileEdit -> status == ItemStatus.RUNNING
    is TimelineItem.ToolCall -> status == ItemStatus.RUNNING
    is TimelineItem.Delegation -> status == ItemStatus.RUNNING
    is TimelineItem.Reasoning -> streaming
    is TimelineItem.AgentMessage -> streaming
    else -> false
}

/** Completed trailing items and old plan focus must not hide an operation that is still running. */
internal fun turnActivityLabel(block: TurnBlock, focusText: String?, awaitingApproval: Boolean): String? {
    if (!block.inProgress) return null
    if (awaitingApproval) return "等待确认"
    if (block.finalMessage?.streaming == true) return "正在回复"
    if (block.visualToolCalls.any { it.status == ItemStatus.RUNNING }) return "正在生成可视化内容"
    if (block.planItems.any { it.streaming }) return "正在制定计划"
    return when (val item = block.traceItems.lastOrNull { it.isActiveActivity() }) {
        is TimelineItem.CommandRun -> activityVerb(classifyCommandRun(item))
        is TimelineItem.FileEdit -> "正在编辑文件"
        is TimelineItem.ToolCall -> {
            val meta = describeToolCall(item.name, item.input, item.kind)
            activityVerb(meta.kind) ?: "正在调用工具 · ${meta.summary}"
        }
        is TimelineItem.Delegation -> {
            val runningDelegations = block.traceItems
                .filterIsInstance<TimelineItem.Delegation>()
                .filter { it.status == ItemStatus.RUNNING }
            val waitingApproval = runningDelegations.firstOrNull { it.awaitingApproval }
            when {
                waitingApproval != null -> "子代理等待审批 · ${waitingApproval.target.label}"
                runningDelegations.size > 1 -> "${runningDelegations.size} 个子代理并行执行中"
                !item.liveActivity.isNullOrBlank() -> "子代理 ${item.target.label} · ${item.liveActivity}"
                else -> "正在等待 ${item.target.label}"
            }
        }
        is TimelineItem.Reasoning -> reasoningActivityLabel(item.summaryText) ?: "正在思考"
        is TimelineItem.AgentMessage -> "正在回复"
        else -> focusText?.let(::compactActivityText) ?: "正在处理"
    }
}

private fun activityVerb(kind: ToolCallKind): String? = when (kind) {
    ToolCallKind.READ_FILE -> "正在读取文件"
    ToolCallKind.LIST_DIR -> "正在浏览目录"
    ToolCallKind.SEARCH_CODE -> "正在搜索代码"
    ToolCallKind.FIND_FILES -> "正在查找文件"
    ToolCallKind.EDIT_FILE -> "正在编辑文件"
    ToolCallKind.DELETE_FILE -> "正在删除文件"
    ToolCallKind.WEB_SEARCH -> "正在搜索网页"
    ToolCallKind.WEB_FETCH -> "正在读取网页"
    ToolCallKind.BROWSER -> "正在浏览网页"
    ToolCallKind.TERMINAL -> "正在运行命令"
    ToolCallKind.SUBAGENT -> "正在执行子任务"
    ToolCallKind.SKILL -> "正在使用技能"
    ToolCallKind.PLAN_TODO -> "正在更新计划"
    ToolCallKind.IMAGE -> "正在查看图片"
    ToolCallKind.ORCHESTRATION -> "正在编排工具"
    else -> null
}
