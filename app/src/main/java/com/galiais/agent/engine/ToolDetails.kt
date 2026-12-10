package com.galiais.agent.engine

import org.json.JSONArray
import org.json.JSONObject

internal fun toolInputObject(value: Any?): JSONObject? = when (value) {
    is JSONObject -> value
    is String -> runCatching { JSONObject(value) }.getOrNull()
    else -> null
}

// ACP tool adapters (OpenCode among them) put transport bookkeeping in a
// `metadata` wrapper and the real output in content blocks. The wrapper is
// not model output, so it must never reach the timeline.
private val TOOL_TRANSPORT_KEYS = setOf("metadata", "status", "truncated", "exit", "exitCode", "exit_code")

private fun meaningfulToolKeys(value: JSONObject): List<String> =
    value.keys().asSequence().filterNot { it in TOOL_TRANSPORT_KEYS }.toList()

/** Tool results may contain structured errors, embedded resources or both output streams. */
internal fun toolValueText(value: Any?): String {
    when (value) {
        null, JSONObject.NULL -> return ""
        is String -> {
            if (!value.contains("\"metadata\"")) return value
            val parsed = runCatching { JSONObject(value) }.getOrNull()
            // Only a pure transport envelope is dropped; real JSON content that
            // happens to carry a metadata field must survive untouched.
            return if (parsed != null && parsed.has("metadata") && meaningfulToolKeys(parsed).isEmpty()) "" else value
        }
        is JSONArray -> return (0 until value.length()).map { toolValueText(value.opt(it)) }
            .filter { it.isNotBlank() }.joinToString("\n")
        is JSONObject -> {
            val keys = meaningfulToolKeys(value)
            if (keys.isEmpty()) return ""
            if (keys.size != value.length()) {
                val payload = JSONObject().apply { keys.forEach { put(it, value.opt(it)) } }
                return toolValueText(payload)
            }
            return when (value.optString("type").lowercase()) {
                "diff" -> ""
                "image", "inputimage", "image_url" -> "[图片]"
                "audio" -> "[音频]"
                "content" -> toolValueText(value.opt("content")?.takeUnless { it == JSONObject.NULL } ?: value.str("text"))
                "resource" -> toolValueText(value.obj("resource")?.let { it.str("text") ?: it.str("uri") })
                "text", "inputtext", "output_text" -> value.optString("text")
                else -> when {
                    (value.has("stdout") || value.has("stderr")) && value.keys().asSequence().all { it in setOf("stdout", "stderr", "exitCode", "exit_code") } -> listOfNotNull(
                        value.str("stdout")?.takeIf { it.isNotBlank() },
                        value.str("stderr")?.takeIf { it.isNotBlank() }?.let { "stderr:\n$it" },
                    ).joinToString("\n")
                    value.length() == 1 && listOf("text", "output", "content", "message").any(value::has) ->
                        toolValueText(value.opt(value.keys().next()))
                    else -> value.toString(2)
                }
            }
        }
        else -> return value.toString()
    }
}

internal fun toolOutputText(raw: Any?, blocks: JSONArray? = null): String? {
    val parts = listOf(toolValueText(raw), toolValueText(blocks)).filter { it.isNotBlank() }
    return parts.filterIndexed { index, text ->
        parts.withIndex().none { (otherIndex, other) -> otherIndex != index && other.contains(text) && (other != text || otherIndex < index) }
    }.joinToString("\n").takeIf { it.isNotBlank() }
}

/** Status-only updates and repeated tool announcements must not erase collected details. */
internal fun TimelineItem.preserveToolDetails(previous: TimelineItem?, preserveStatus: Boolean = false): TimelineItem {
    fun inputOrPrevious(value: String, old: String) = value.takeUnless { it.isBlank() || it.trim() in setOf("{}", "null") } ?: old
    fun statusOrPrevious(value: ItemStatus, old: ItemStatus) = if (preserveStatus && old != ItemStatus.RUNNING) old else value
    return when {
        this is TimelineItem.ToolCall && previous is TimelineItem.ToolCall -> copy(
            name = name.takeUnless { it.isBlank() || it in setOf("工具调用", "工具结果") } ?: previous.name,
            input = inputOrPrevious(input, previous.input),
            result = result?.takeIf { it.isNotBlank() } ?: previous.result,
            kind = kind ?: previous.kind,
            status = statusOrPrevious(status, previous.status),
        )
        this is TimelineItem.CommandRun && previous is TimelineItem.CommandRun -> copy(
            command = command.takeUnless { it.isBlank() || it == "执行命令" } ?: previous.command,
            cwd = cwd ?: previous.cwd,
            output = output.ifBlank { previous.output },
            exitCode = exitCode ?: previous.exitCode,
            durationMs = durationMs ?: previous.durationMs,
            status = statusOrPrevious(status, previous.status),
        )
        this is TimelineItem.FileEdit && previous is TimelineItem.FileEdit -> copy(
            changes = changes.ifEmpty { previous.changes }, status = statusOrPrevious(status, previous.status),
        )
        else -> this
    }
}
