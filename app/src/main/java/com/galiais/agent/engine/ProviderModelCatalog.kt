package com.galiais.agent.engine

import androidx.compose.runtime.Immutable

enum class ModelCapabilityCategory(val label: String) {
    CHAT("对话"),
    REASONING("推理"),
    NON_CHAT("非对话"),
}

@Immutable
data class ModelCatalogMetadata(
    val id: String,
    val category: ModelCapabilityCategory,
    val contextLabel: String = "",
    val contextWindow: Long? = null,
    val supportsVision: Boolean = false,
    val supportsReasoning: Boolean = false,
    val noTemperature: Boolean = false,
)

private val NON_CHAT_NOISE_RE = Regex(
    "(?:^|[/:_-])(embedding|embed|bge|e5|rerank|whisper|tts|speech|audio-preview|transcribe|dall-e|gpt-image|imagen|midjourney|flux|stable-diffusion|sdxl|cogview|kolors|veo|sora|kling|vidu|wanx|moderation|omni-moderation|realtime)(?:$|[/:._-])",
    RegexOption.IGNORE_CASE,
)

private val REASONING_RE = Regex(
    "(?:^|[/:_-])(o1|o3|o4|r1|qwq|reasoner|thinking|thought|deepseek-r1|gpt-5|gpt-6|claude-opus-4|claude-sonnet-4|claude-3[.-]7|gemini-2\\.5|gemini-3|kimi-k2\\.5|glm-5|glm-4\\.5|glm-4\\.6|glm-4\\.7|grok-3-mini|grok-4|minimax-m[12])",
    RegexOption.IGNORE_CASE,
)

private val VISION_RE = Regex(
    "(?:gpt-4o|gpt-4\\.1|gpt-4\\.5|gpt-5|gpt-6|o3|o4|claude-3|claude-4|claude-opus-4|claude-sonnet-4|claude-haiku-4|gemini-|qwen[0-9.]*-vl|qvq|glm-4v|glm-4\\.5v|glm-4\\.6v|glm-5|kimi-k2\\.5|llama-4|pixtral|grok-2-vision|grok-3|grok-4|vision|vl)",
    RegexOption.IGNORE_CASE,
)

private val NO_TEMP_RE = Regex(
    "(?:^|[/:_-])(o1|o3|o4-mini|o3-mini|gpt-5(?:$|-mini|-nano|-codex))",
    RegexOption.IGNORE_CASE,
)

fun isNonChatNoiseModel(modelId: String): Boolean = NON_CHAT_NOISE_RE.containsMatchIn(modelId.trim())

/** 轻量离线模型元数据推断（无需联网拉取，即可标注上下文窗口、视觉、推理与非对话噪声分类）。 */
fun inferModelCatalogMetadata(modelId: String): ModelCatalogMetadata {
    val id = modelId.trim()
    val lower = id.lowercase()
    if (isNonChatNoiseModel(id)) {
        return ModelCatalogMetadata(id = id, category = ModelCapabilityCategory.NON_CHAT)
    }
    val reasoning = REASONING_RE.containsMatchIn(id)
    val vision = VISION_RE.containsMatchIn(id)
    val noTemp = NO_TEMP_RE.containsMatchIn(id)
    val ctx = when {
        "[1m]" in lower || "gemini-1.5" in lower || "gemini-2." in lower || "gemini-3" in lower ||
            "gpt-4.1" in lower || "llama-4-scout" in lower -> "1M"
        "gpt-5" in lower || "gpt-6" in lower -> "400K"
        "claude-opus-4" in lower || "claude-sonnet-4" in lower || "claude-haiku-4" in lower ||
            "claude-3" in lower || "o1" in lower || "o3" in lower || "o4" in lower ||
            "glm-4.5" in lower || "glm-4.6" in lower || "glm-4.7" in lower || "glm-5" in lower ||
            "minimax-m" in lower -> "200K"
        "kimi-k2" in lower || "qwen3" in lower || "qwen-2.5" in lower || "grok-4" in lower -> "256K"
        "deepseek" in lower || "gpt-4o" in lower || "mistral" in lower || "llama-3" in lower || "grok-3" in lower -> "128K"
        else -> ""
    }
    return ModelCatalogMetadata(
        id = id,
        category = if (reasoning) ModelCapabilityCategory.REASONING else ModelCapabilityCategory.CHAT,
        contextLabel = ctx,
        contextWindow = inferModelContextWindow(id),
        supportsVision = vision,
        supportsReasoning = reasoning,
        noTemperature = noTemp,
    )
}

/** Offline capability defaults used when the provider has no explicit or fetched metadata. */
fun inferModelCapability(modelId: String): ModelCapability {
    val metadata = inferModelCatalogMetadata(modelId)
    if (metadata.category == ModelCapabilityCategory.NON_CHAT) return ModelCapability()
    return ModelCapability(
        contextWindow = metadata.contextWindow,
        inputTypes = if (metadata.supportsVision) listOf("text", "image") else listOf("text"),
        supportsReasoning = metadata.supportsReasoning,
    )
}
