package com.galiais.agent.engine

import org.json.JSONArray
import org.json.JSONObject

internal fun toolInputObject(value: Any?): JSONObject? = when (value) {
    is JSONObject -> value
    is String -> runCatching { JSONObject(value) }.getOrNull()
    else -> null
}

/** Legacy pi-acp sessions stream bash output through ACP terminal metadata instead of rawOutput/content blocks. */
internal data class AcpTerminalEvent(
    val outputDelta: String?,
    val exitCode: Int?,
    val cwd: String?,
    val isTerminal: Boolean,
)

internal fun acpTerminalEvent(update: JSONObject, contentBlocks: List<JSONObject>): AcpTerminalEvent {
    val meta = update.optJSONObject("_meta")
    val info = meta?.optJSONObject("terminal_info")
    val outputObject = meta?.optJSONObject("terminal_output")
    val output = outputObject?.str("data")?.takeIf { it.isNotEmpty() }
    val exit = meta?.optJSONObject("terminal_exit")
    val exitCode = exit?.let { value ->
        when {
            !value.isNull("exit_code") && value.has("exit_code") -> value.optInt("exit_code")
            !value.isNull("exitCode") && value.has("exitCode") -> value.optInt("exitCode")
            else -> null
        }
    }
    val hasTerminalBlock = contentBlocks.any { it.optString("type").equals("terminal", ignoreCase = true) }
    return AcpTerminalEvent(
        outputDelta = output,
        exitCode = exitCode,
        cwd = info?.cleanStr("cwd"),
        isTerminal = hasTerminalBlock || info != null || outputObject != null || exit != null,
    )
}

private val GENERIC_COMMAND_TITLES = setOf(
    "bash", "run_command", "run_command_line", "run_shell_command", "shell_command",
)

/** Legacy pi-acp sessions carry the shell command in `title`; generic tool names must not overwrite it. */
internal fun acpCommandTitle(title: String?, hasRawCommand: Boolean): String? {
    val clean = title?.trim().orEmpty()
    if (clean.isEmpty() || hasRawCommand) return null
    val normalized = clean.lowercase().replace('-', '_').replace(' ', '_')
    return clean.takeUnless { normalized in GENERIC_COMMAND_TITLES }
}

// ACP tool adapters (OpenCode among them) put transport bookkeeping in a
// `metadata` wrapper and the real output in content blocks. The wrapper is
// not model output, so it must never reach the timeline.
private val TOOL_TRANSPORT_KEYS = setOf("metadata", "status", "truncated", "exit", "exitCode", "exit_code")

private fun meaningfulToolKeys(value: JSONObject): List<String> =
    value.keys().asSequence().filterNot { it in TOOL_TRANSPORT_KEYS }.toList()

// Pi and OMP wrap tool results as `{content, details, structuredContent}`:
// content is the model-visible output, details is client bookkeeping (timings,
// cwd, traces) and structuredContent is the programmatic payload (bash
// `{output, exit_code, ...}`, read text). The envelope must never be rendered
// as JSON in the timeline.
private val TOOL_RESULT_ENVELOPE_KEYS = setOf("content", "details", "structuredContent", "isError")
// Stringified envelopes only need a marker to attempt a parse; the shape decides.
private val ENVELOPE_MARKERS = listOf("\"details\"", "\"structuredContent\"")

private fun isToolResultEnvelope(value: JSONObject): Boolean {
    val keys = value.keys().asSequence().toSet()
    return "content" in keys && ("details" in keys || "structuredContent" in keys) &&
        keys.all { it in TOOL_RESULT_ENVELOPE_KEYS }
}

/** structuredContent is a fallback only: content is what the model already saw. */
private fun structuredToolText(value: Any?): String {
    when (value) {
        null, JSONObject.NULL -> return ""
        is String -> return value
        is JSONObject -> {
            (value.opt("output") as? String)?.let { return it }
            (value.opt("text") as? String)?.let { return it }
            return toolValueText(value)
        }
        else -> return toolValueText(value)
    }
}

private fun toolResultEnvelopeText(value: JSONObject): String {
    val contentText = toolValueText(value.opt("content"))
    return contentText.ifBlank { structuredToolText(value.opt("structuredContent")) }
}

/** Tool results may contain structured errors, embedded resources or both output streams. */
internal fun toolValueText(value: Any?): String {
    when (value) {
        null, JSONObject.NULL -> return ""
        is String -> {
            if (value.trimStart().startsWith("{") && ENVELOPE_MARKERS.any(value::contains)) {
                val parsed = runCatching { JSONObject(value) }.getOrNull()
                if (parsed != null && isToolResultEnvelope(parsed)) return toolResultEnvelopeText(parsed)
            }
            if (!value.contains("\"metadata\"")) return value
            val parsed = runCatching { JSONObject(value) }.getOrNull()
            // Only a pure transport envelope is dropped; real JSON content that
            // happens to carry a metadata field must survive untouched.
            return if (parsed != null && parsed.has("metadata") && meaningfulToolKeys(parsed).isEmpty()) "" else value
        }
        is JSONArray -> return (0 until value.length()).map { toolValueText(value.opt(it)) }
            .filter { it.isNotBlank() }.joinToString("\n")
        is JSONObject -> {
            if (isToolResultEnvelope(value)) return toolResultEnvelopeText(value)
            val keys = meaningfulToolKeys(value)
            if (keys.isEmpty()) return ""
            if (keys.size != value.length()) {
                val payload = JSONObject().apply { keys.forEach { put(it, value.opt(it)) } }
                return toolValueText(payload)
            }
            return when (value.optString("type").lowercase()) {
                "diff" -> ""
                "terminal" -> ""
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

/**
 * ACP file diffs from `content` blocks, with a fallback for Pi/OMP edit payloads
 * that only expose the replacement text in `rawInput`. Pi's edit tool sends an
 * `edits` array; OMP's replace mode sends `old_string`/`new_string`.
 */
internal fun acpFileDiffs(kind: String, rawInput: JSONObject?, contentBlocks: List<JSONObject>): List<FileDiff> {
    val diffs = mutableListOf<FileDiff>()
    for (block in contentBlocks) {
        if (!block.optString("type").equals("diff", ignoreCase = true)) continue
        val path = block.cleanStr("path") ?: continue
        val precomputed = block.str("diff")?.takeIf { it.isNotBlank() }
        val oldText = block.str("oldText").orEmpty()
        val newText = block.str("newText").orEmpty()
        val editKind = block.str("kind")?.takeIf { it in setOf("add", "delete", "update") } ?: when {
            oldText.isEmpty() && newText.isNotEmpty() -> "add"
            newText.isEmpty() && oldText.isNotEmpty() -> "delete"
            else -> "update"
        }
        diffs += FileDiff(path, editKind, precomputed ?: unifiedDiff(path, oldText, newText))
    }
    if (diffs.isNotEmpty() || rawInput == null) return diffs
    val path = rawInput.cleanStr("path") ?: rawInput.cleanStr("file_path") ?: rawInput.cleanStr("filePath")
        ?: return emptyList()
    val edits = rawInput.optJSONArray("edits")
    if (edits != null && edits.length() > 0) {
        val parts = mutableListOf<String>()
        var editKind = "update"
        for (index in 0 until edits.length()) {
            val edit = edits.optJSONObject(index) ?: continue
            val op = edit.cleanStr("op")
            editKind = when (op) {
                "create", "add" -> "add"
                "delete" -> "delete"
                else -> editKind
            }
            val diff = edit.cleanStr("diff")
            if (diff != null) {
                // Patch-mode edit entries carry hunk text without file headers.
                parts += if (diff.startsWith("@@") || diff.startsWith("--- ")) diff else "@@\n$diff"
            } else if (edit.has("oldText") || edit.has("newText")) {
                parts += unifiedDiff(path, edit.str("oldText").orEmpty(), edit.str("newText").orEmpty())
            }
        }
        if (parts.isNotEmpty()) {
            val body = parts.joinToString("\n") { part ->
                part.lineSequence().dropWhile { it.startsWith("--- ") || it.startsWith("+++ ") }.joinToString("\n")
            }
            return listOf(FileDiff(path, editKind, "--- a/$path\n+++ b/$path\n$body\n"))
        }
    }
    return when {
        rawInput.has("old_string") || rawInput.has("new_string") ->
            listOf(FileDiff(path, "update", unifiedDiff(path, rawInput.optString("old_string"), rawInput.optString("new_string"))))
        rawInput.has("oldText") || rawInput.has("newText") ->
            listOf(FileDiff(path, "update", unifiedDiff(path, rawInput.optString("oldText"), rawInput.optString("newText"))))
        kind == "write" && rawInput.has("content") ->
            listOf(FileDiff(path, "add", unifiedDiff(path, "", rawInput.optString("content"))))
        kind == "delete" ->
            listOf(FileDiff(path, "delete", ""))
        else -> emptyList()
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
