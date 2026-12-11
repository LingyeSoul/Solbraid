package com.galiais.agent.engine

import com.galiais.agent.newId
import org.json.JSONArray
import org.json.JSONObject

/** An image source from a message, independent of the agent's wire format. */
data class MessageImage(val source: String, val mimeType: String = "image/jpeg", val name: String = "图片")

data class MessageDocument(val name: String, val mimeType: String, val sha256: String? = null)

internal fun ImageAttachment.messageImage() = MessageImage("data:$mimeType;base64,$base64", mimeType, name)

internal fun messageImages(blocks: List<JSONObject>): List<MessageImage> = blocks.mapNotNull { block ->
    val source = block.optJSONObject("source")
    val mime = source?.str("media_type") ?: block.str("mimeType") ?: "image/jpeg"
    val uri = when (block.optString("type")) {
        "image", "input_image", "image_url" -> when {
            source?.optString("type") == "base64" -> source.str("data")?.let { "data:$mime;base64,$it" }
            source?.optString("type") == "url" -> source.str("url")
            else -> block.str("url") ?: block.optJSONObject("image_url")?.str("url")
                ?: block.str("image_url") ?: block.str("data")?.let { "data:$mime;base64,$it" }
        }
        "localImage" -> block.str("path")
        else -> block.str("base64")?.let { "data:$mime;base64,$it" } ?: block.str("path")
    }
    uri?.takeIf { it.isNotBlank() }?.let { MessageImage(it, mime, block.str("name") ?: "图片") }
}

internal fun codexUserMessage(item: JSONObject): TimelineItem.UserMessage {
    val blocks = item.arr("content").objects()
    val images = messageImages(blocks.filter { it.optString("type") in setOf("image", "localImage", "input_image", "image_url") })
    val text = blocks.mapNotNull { block ->
        when (block.optString("type")) {
            "text" -> block.optString("text")
            "mention", "skill" -> "@" + block.optString("name")
            "image", "localImage", "input_image", "image_url" -> null
            else -> "[${block.optString("type")}]"
        }
    }.joinToString("\n")
    return TimelineItem.UserMessage(item.str("clientId") ?: item.optString("id"), text,
        imageCount = blocks.count { it.optString("type") in setOf("image", "localImage", "input_image", "image_url") }, images = images)
}

/** Used by both Claude's live stream and its history reader, including image-only turns. */
internal fun claudeUserMessage(message: JSONObject): TimelineItem.UserMessage? {
    if (message.optBoolean("isSynthetic") || message.optBoolean("is_meta")) return null
    val content = message.optJSONObject("message")?.opt("content") ?: return null
    val id = message.str("uuid") ?: newId()
    if (content is String) return content.takeIf { it.isNotBlank() }?.let { TimelineItem.UserMessage(id, it) }
    val blocks = (content as? JSONArray)?.objects() ?: return null
    val images = blocks.filter { it.optString("type") == "image" }
    val text = blocks.filter { it.optString("type") == "text" }.joinToString("\n") { it.optString("text") }
        .ifBlank { blocks.filter { it.optString("type") == "document" }.joinToString("\n") { it.str("title") ?: "[文档]" } }
    if (text.isBlank() && images.isEmpty() && blocks.none { it.optString("type") == "document" }) return null
    val documents = blocks.filter { it.optString("type") == "document" }.map {
        MessageDocument(it.str("title") ?: "文档", it.str("mimeType") ?: it.optJSONObject("source")?.str("media_type") ?: "application/octet-stream")
    }
    return TimelineItem.UserMessage(id, text, imageCount = images.size, images = messageImages(images), documents = documents)
}

internal fun hubUserMessage(message: JSONObject) = TimelineItem.UserMessage(
    message.str("id") ?: newId(), message.optString("text"),
    imageCount = maxOf(message.optInt("imageCount"), message.arr("images").length()),
    images = messageImages(message.arr("images").objects()),
)

/** Stream acknowledgements may omit attachments and timing metadata already held locally. */
internal fun TimelineItem.preserveUserImages(previous: TimelineItem?): TimelineItem {
    if (this !is TimelineItem.UserMessage || previous !is TimelineItem.UserMessage || id != previous.id) return this
    return copy(documents = previous.documents.ifEmpty { documents }, images = images.ifEmpty { previous.images }, imageCount = maxOf(imageCount, previous.imageCount, images.size),
        turnId = turnId ?: previous.turnId, durationMs = durationMs ?: previous.durationMs,
        executionPlan = previous.executionPlan ?: executionPlan)
}
