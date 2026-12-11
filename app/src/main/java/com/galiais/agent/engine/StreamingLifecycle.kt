package com.galiais.agent.engine

import com.galiais.agent.newId
import org.json.JSONObject

internal fun codexHistoryItemIsStreaming(turnStatus: String, item: JSONObject, lastItem: Boolean): Boolean =
    turnStatus == "inProgress" && lastItem && item.isNull("completedAtMs") &&
        item.optString("status") !in setOf("completed", "failed", "interrupted") &&
        item.optString("type") in setOf("agentMessage", "reasoning", "plan")

/** A completed block may receive trailing text, but must never become live again. */
internal fun TimelineItem.appendStreamingText(delta: String, summaryIndex: Int? = null): TimelineItem = when (this) {
    is TimelineItem.UserMessage -> copy(text = text + delta)
    is TimelineItem.AgentMessage -> copy(text = text + delta)
    is TimelineItem.Reasoning -> if (summaryIndex != null) {
        val parts = summaryParts.orEmpty()
        copy(summaryParts = parts + (summaryIndex to (parts[summaryIndex].orEmpty() + delta)))
    } else copy(text = text + if (text.endsWith("\n\n")) delta.trimStart('\n') else delta)
    else -> this
}

internal fun TimelineItem.finishStreaming(endedAt: Long): TimelineItem = when {
    this is TimelineItem.AgentMessage && streaming -> copy(streaming = false)
    this is TimelineItem.Reasoning && streaming -> copy(streaming = false, completedAtMs = completedAtMs ?: endedAt)
    this is TimelineItem.Plan && streaming -> copy(streaming = false)
    else -> this
}

/** Anthropic indices are scoped to a message; a tool block also ends preceding text. */
internal fun claudeStreamBoundaryMatches(itemId: String, messageId: String, eventType: String, index: Int): Boolean {
    val prefix = "$messageId:"
    if (!itemId.startsWith(prefix)) return false
    val blockIndex = itemId.removePrefix(prefix).toIntOrNull() ?: return false
    return when (eventType) {
        "content_block_start" -> blockIndex < index
        "content_block_stop" -> blockIndex == index
        "message_stop" -> true
        else -> false
    }
}

/** ACP can echo the submitted prompt without an ID. Hold only an ambiguous prefix
 * until the stream matches the prompt, diverges, or reaches a message boundary. */
internal class AcpUserStream(private val localId: String? = null, private val prompt: String = "") {
    private var matchingEcho = prompt.isNotEmpty()
    private var matched = 0
    private var remoteId: String? = null
    private var echoId: String? = null

    fun append(id: String?, text: String, clientId: String? = null, emit: (String, String) -> Unit) {
        if (localId != null && (id == localId || clientId == localId || (id != null && id == echoId))) {
            if (id != null) echoId = id
            matchingEcho = false
            matched = 0
            return
        }
        if (id == null && matchingEcho && prompt.startsWith(text, matched)) {
            matched += text.length
            return
        }
        if (id != null && matched > 0) boundary(emit)
        val delta = prompt.substring(0, matched) + text
        matched = 0
        matchingEcho = false
        val target = id ?: remoteId ?: ("user-" + newId())
        remoteId = target
        emit(target, delta)
    }

    fun boundary(emit: (String, String) -> Unit) {
        if (matched > 0 && matched < prompt.length) emit("user-" + newId(), prompt.substring(0, matched))
        matched = 0
        matchingEcho = false
        remoteId = null
    }
}
