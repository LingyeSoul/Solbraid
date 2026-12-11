package com.galiais.agent.engine

import androidx.compose.runtime.Immutable

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/** 服务商上游协议。本地网关在需要时自动完成 Codex(Responses) / Claude(Anthropic) / Antigravity(Gemini) 与以下 4 种协议的双向转换。 */
enum class ProviderProtocol(
    val id: String,
    val label: String,
    val shortLabel: String,
    val defaultAuth: ProviderAuthMode,
    val hint: String,
) {
    OPENAI_RESPONSES(
        "openai_responses", "OpenAI Responses API", "Responses",
        ProviderAuthMode.BEARER,
        "POST /responses（Codex 原生直通，Claude 自动转换）",
    ),
    OPENAI_CHAT(
        "openai_chat", "OpenAI Chat Completions", "Chat 兼容",
        ProviderAuthMode.BEARER,
        "POST /chat/completions（兼容 DeepSeek / Kimi / Qwen / OpenRouter / Ollama 等）",
    ),
    ANTHROPIC_MESSAGES(
        "anthropic_messages", "Anthropic Messages API", "Anthropic",
        ProviderAuthMode.X_API_KEY,
        "POST /v1/messages（Claude Code 原生直通，Codex 自动转换）",
    ),
    GOOGLE_GEMINI(
        "google_gemini", "Google Gemini API", "Gemini",
        ProviderAuthMode.X_GOOG_API_KEY,
        "POST /models/{model}:streamGenerateContent（Antigravity 直通，Codex/Claude 自动转换）",
    );

    fun resolvedEndpointPreview(rawBaseUrl: String, preserveBase: Boolean = false): String = providerEndpointPreview(rawBaseUrl, this, preserveBase)

    companion object {
        fun of(id: String): ProviderProtocol = entries.firstOrNull { it.id == id } ?: OPENAI_CHAT
    }
}

enum class ProviderAuthMode(val id: String, val label: String) {
    BEARER("bearer", "Authorization: Bearer"),
    X_API_KEY("x-api-key", "x-api-key"),
    X_GOOG_API_KEY("x-goog-api-key", "x-goog-api-key"),
    API_KEY_HEADER("api-key", "api-key（Azure 等）"),
    NONE("none", "无需认证（本地 / 免费节点）");

    companion object {
        fun of(id: String): ProviderAuthMode = entries.firstOrNull { it.id == id } ?: BEARER
    }
}

internal fun providerKeyEntries(pool: List<String>, legacy: String?, meta: List<ProviderKeyMeta>): List<Pair<String, ProviderKeyMeta>> {
    val source = if (pool.any { it.isNotBlank() }) pool else listOfNotNull(legacy)
    val entries = source.mapIndexedNotNull { index, raw ->
        raw.trim().takeIf { it.isNotEmpty() }?.let { it to (meta.getOrNull(index) ?: ProviderKeyMeta()) }
    }
    require(entries.distinctBy { it.first }.size == entries.size) { "密钥池含重复密钥" }
    return entries
}

/** 单个密钥池条目的非敏感元数据（不包含密钥明文）。 */
@Immutable
data class ProviderKeyMeta(
    val label: String = "",
    val enabled: Boolean = true,
    val protocol: String = "", // "" 表示不限，或四协议 id
    val models: List<String> = emptyList(), // 空表示不限模型
    val weight: Int = 1,
    val proxyUrl: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("label", label)
        .put("enabled", enabled)
        .put("protocol", protocol)
        .put("models", JSONArray(models))
        .put("weight", weight.coerceIn(1, 100))
        .put("proxyUrl", proxyUrl)

    companion object {
        fun fromJson(obj: JSONObject?): ProviderKeyMeta = if (obj == null) ProviderKeyMeta() else ProviderKeyMeta(
            label = obj.optString("label", "").trim().take(48),
            enabled = obj.optBoolean("enabled", true),
            protocol = obj.optString("protocol", "").trim(),
            models = obj.arr("models").strings().map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            weight = obj.optInt("weight", 1).coerceIn(1, 100),
            proxyUrl = obj.optString("proxyUrl", "").trim(),
        )
    }
}

/** 余额与额度查询配置（支持自动探测厂商/Sub2API/New-API 或自定义 URL + JSONPath 算术公式）。 */
@Immutable
data class ProviderBalanceConfig(
    val mode: String = "auto", // "auto" | "custom" | "off"
    val url: String = "",
    val method: String = "GET", // "GET" | "POST"
    val jsonPath: String = "",  // 如 "$data.quota / 500000"
    val currency: String = "USD",
) {
    val isCustom: Boolean get() = mode == "custom"
    fun toJson(): JSONObject = JSONObject()
        .put("mode", mode)
        .put("url", url)
        .put("method", method)
        .put("jsonPath", jsonPath)
        .put("currency", currency)

    companion object {
        fun fromJson(obj: JSONObject?): ProviderBalanceConfig = if (obj == null) ProviderBalanceConfig() else ProviderBalanceConfig(
            mode = obj.optString("mode", "auto").takeIf { it in setOf("auto", "custom", "off") } ?: "auto",
            url = obj.optString("url", "").trim(),
            method = if (obj.optString("method", "GET").equals("POST", true)) "POST" else "GET",
            jsonPath = obj.optString("jsonPath", "").trim(),
            currency = obj.optString("currency", "USD").trim().ifEmpty { "USD" },
        )
    }
}

/** 网关返回的单个服务商实时余额快照。 */
@Immutable
data class ProviderBalanceSnapshot(
    val ok: Boolean = false,
    val display: String = "",
    val source: String = "",
    val unlimited: Boolean = false,
    val amount: Double? = null,
    val currency: String = "USD",
    val error: String = "",
    val unsupported: Boolean = false,
    val updatedAt: Long = 0L,
)

/** 单个模型由用户确认的能力覆盖；未填写的字段按模型名自动识别。 */
@Immutable
data class ModelCapability(
    val contextWindow: Long? = null,
    val maxOutputTokens: Long? = null,
    val inputTypes: List<String> = emptyList(),
    val supportsReasoning: Boolean? = null,
) {
    val isEmpty: Boolean
        get() = contextWindow == null && maxOutputTokens == null && inputTypes.isEmpty() && supportsReasoning == null

    /** Explicit values win; inference fills only the fields the user left unknown. */
    fun mergedWith(inferred: ModelCapability): ModelCapability = ModelCapability(
        contextWindow = contextWindow ?: inferred.contextWindow,
        maxOutputTokens = maxOutputTokens ?: inferred.maxOutputTokens,
        inputTypes = inputTypes.ifEmpty { inferred.inputTypes },
        supportsReasoning = supportsReasoning ?: inferred.supportsReasoning,
    )

    fun toJson(): JSONObject = JSONObject().apply {
        contextWindow?.takeIf { it > 0 }?.let { put("contextWindow", it) }
        maxOutputTokens?.takeIf { it > 0 }?.let { put("maxOutputTokens", it) }
        if (inputTypes.isNotEmpty()) put("inputTypes", JSONArray(inputTypes))
        supportsReasoning?.let { put("supportsReasoning", it) }
    }

    companion object {
        val INPUT_TYPES = listOf("text", "image", "audio", "video", "pdf")

        fun normalizeInputTypes(values: List<String>): List<String> {
            val allowed = values.map { it.trim().lowercase() }.filter { it in INPUT_TYPES }.distinct()
            if (allowed.isEmpty()) return emptyList()
            return if ("text" in allowed) allowed else listOf("text") + allowed
        }

        fun fromJson(obj: JSONObject?): ModelCapability? {
            if (obj == null) return null
            val context = obj.optLong("contextWindow", 0L).takeIf { it > 0L }
            val output = obj.optLong("maxOutputTokens", 0L).takeIf { it > 0L }
            val inputs = normalizeInputTypes(obj.arr("inputTypes").strings())
            val reasoning = if (obj.has("supportsReasoning")) obj.optBoolean("supportsReasoning") else null
            val capability = ModelCapability(context, output, inputs, reasoning)
            return capability.takeUnless { it.isEmpty }
        }
    }
}

/** Parse the gateway's `/models` catalog into editable model capability defaults. */
fun parseModelCatalogCapabilities(catalog: JSONArray?): Map<String, ModelCapability> {
    val entries = catalog?.objects().orEmpty()
    return entries.mapNotNull { entry ->
        val id = entry.str("id")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val capability = ModelCapability(
            contextWindow = entry.optLong("contextWindow", 0L).takeIf { it > 0L },
            maxOutputTokens = entry.optLong("maxOutputTokens", 0L).takeIf { it > 0L },
            inputTypes = ModelCapability.normalizeInputTypes(entry.arr("inputTypes").strings()),
            supportsReasoning = if (entry.has("supportsReasoning")) entry.optBoolean("supportsReasoning") else null,
        )
        id to capability
    }.toMap()
}

/** 支持多协议端点、精细密钥池、网络传输容错、每模型协议路由与余额监控的统一服务商配置。 */
@Immutable
data class CustomProvider(
    val id: String,
    val name: String,
    val protocol: ProviderProtocol,
    val baseUrl: String,
    val authMode: ProviderAuthMode,
    val models: List<String>,
    val modelMap: Map<String, String> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
    val queryParams: Map<String, String> = emptyMap(),
    val hasApiKey: Boolean = false,
    val chatUrl: String = "",
    val responsesUrl: String = "",
    val anthropicUrl: String = "",
    val geminiUrl: String = "",
    val extraBodyJson: String = "",
    val billingKind: String = "", // "" | "plan" | "payg" | "free"
    val priceRate: Double = 1.0,
    val keyPoolCount: Int = 0,
    val anthropicAuthFallback: Boolean = true,
    val enabled: Boolean = true,
    val customProtocolId: String = "",
    val modelEfforts: Map<String, List<String>> = emptyMap(),
    val modelServiceTiers: Map<String, List<String>> = emptyMap(),
    val modelCapabilities: Map<String, ModelCapability> = emptyMap(),
    val autoDetectProtocol: Boolean = false,
    val requestOptions: ProviderRequestOptions = ProviderRequestOptions(),
    val proxyUrl: String = "",
    val forceHttp1: Boolean = false,
    val insecureTls: Boolean = false,
    val timeoutSec: Int = 0,
    val maxImages: Int = 0,
    val customUserAgent: String = "",
    val learnedAnthropicAuth: String = "",
    val passReplyHeaders: List<String> = emptyList(),
    val keyMeta: List<ProviderKeyMeta> = emptyList(),
    val balanceConfig: ProviderBalanceConfig = ProviderBalanceConfig(),
    val modelProtocols: Map<String, String> = emptyMap(),
) {
    fun hasExplicitEfforts(model: String): Boolean =
        modelEfforts.containsKey(model) || modelMap[model]?.let { modelEfforts.containsKey(it) } == true

    fun hasExplicitServiceTiers(model: String): Boolean =
        modelServiceTiers.containsKey(model) || modelMap[model]?.let { modelServiceTiers.containsKey(it) } == true

    fun hasExplicitCapability(model: String): Boolean =
        modelCapabilities.containsKey(model) || modelMap[model]?.let { modelCapabilities.containsKey(it) } == true

    /** Explicit edits first, then the alias target, then offline inference from the model id. */
    fun capabilityFor(model: String): ModelCapability {
        val target = modelMap[model] ?: model
        val explicit = modelCapabilities[model] ?: modelCapabilities[target]
        val inferred = inferModelCapability(target)
        return explicit?.mergedWith(inferred) ?: inferred
    }

    fun supportsOpenAiServiceTier(): Boolean =
        protocol == ProviderProtocol.OPENAI_RESPONSES ||
            protocol == ProviderProtocol.OPENAI_CHAT ||
            customProtocolId.trim().startsWith("plugin:")

    /** Explicit overrides take precedence, followed by reported model capabilities and protocol suggestions. */
    fun reasoningEffortsFor(
        model: String,
        reported: List<String>? = null,
        extraCustomEfforts: List<String> = emptyList(),
    ): List<String> {
        val explicit = modelEfforts[model] ?: modelMap[model]?.let { modelEfforts[it] }
        if (explicit != null) return explicit
        val base = reported ?: when (protocol) {
            ProviderProtocol.OPENAI_RESPONSES -> listOf("low", "medium", "high", "xhigh", "max", "ultra")
            ProviderProtocol.OPENAI_CHAT -> listOf("low", "medium", "high", "xhigh")
            ProviderProtocol.ANTHROPIC_MESSAGES -> listOf("low", "medium", "high", "xhigh", "max")
            ProviderProtocol.GOOGLE_GEMINI -> listOf("low", "medium", "high")
        }
        return mergeReasoningEfforts(base, extraCustomEfforts)
    }

    /** 速度档位：显式覆盖优先；OpenAI 协议默认合并 Fast / Ultrafast / Flex 与自定义档位，非 OpenAI 协议默认不误暴露。 */
    fun serviceTiersFor(
        model: String,
        reported: List<ServiceTierOption>? = null,
        extraCustomTiers: List<String> = emptyList(),
    ): List<ServiceTierOption> {
        val explicit = modelServiceTiers[model] ?: modelMap[model]?.let { modelServiceTiers[it] }
        if (explicit != null) {
            val reportedById = reported.orEmpty().associateBy { it.id }
            return explicit.mapNotNull(::normalizeModelOptionToken).distinct().map { id ->
                reportedById[id] ?: BUILTIN_SERVICE_TIERS.firstOrNull { it.id == id }
                    ?: ServiceTierOption(id, serviceTierDisplayName(id))
            }
        }
        if (!supportsOpenAiServiceTier()) {
            return reported.orEmpty()
        }
        return mergeServiceTiers(reported.orEmpty(), extraCustomTiers, includeBuiltinDefaults = true)
    }

    /** Manual models may inherit native capabilities from the reported catalog. */
    fun configuredModels(
        catalog: List<ModelOption> = emptyList(),
        extraCustomEfforts: List<String> = emptyList(),
        extraCustomTiers: List<String> = emptyList(),
    ): List<ModelOption> =
        models.map { modelOption(it, catalog, extraCustomEfforts, extraCustomTiers) }

    fun modelOption(
        model: String,
        catalog: List<ModelOption> = emptyList(),
        extraCustomEfforts: List<String> = emptyList(),
        extraCustomTiers: List<String> = emptyList(),
    ): ModelOption {
        val target = modelMap[model] ?: model
        val native = catalog.selectedModel(model) ?: catalog.selectedModel(target)
        val explicit = modelCapabilities[model] ?: modelMap[model]?.let { modelCapabilities[it] }
        val capability = capabilityFor(model)
        val efforts = reasoningEffortsFor(model, native?.reasoningEfforts(), extraCustomEfforts)
        val tiers = serviceTiersFor(model, native?.serviceTiers, extraCustomTiers)
        return (native ?: ModelOption(model, model, name)).copy(
            id = model,
            resolvedModel = if (target != model) target else native?.resolvedModel,
            efforts = efforts,
            defaultEffort = native?.defaultEffort?.takeIf { it in efforts },
            serviceTiers = tiers,
            defaultServiceTier = native?.defaultServiceTier?.takeIf { def -> tiers.any { it.id == def } },
            // Explicit edits > fetched catalog > offline inference from the model id.
            contextWindow = explicit?.contextWindow ?: native?.contextWindow ?: capability.contextWindow,
            maxOutputTokens = explicit?.maxOutputTokens ?: native?.maxOutputTokens ?: capability.maxOutputTokens,
            inputTypes = explicit?.inputTypes?.takeIf { it.isNotEmpty() }
                ?: native?.inputTypes?.takeIf { it.isNotEmpty() }
                ?: capability.inputTypes,
        )
    }
    /** 实际下发至 provider-gateway 的协议标识（优先插件自定义协议 `plugin:<id>`）。 */
    val wireProtocolId: String
        get() = customProtocolId.trim().takeIf { it.startsWith("plugin:") } ?: protocol.id
    /** 注册到 Codex config.toml [model_providers.<key>] 时的唯一标识。 */
    val codexProviderId: String get() = CODEX_PREFIX + id
    /** 是否为多服务商路由组映射出的虚拟服务商。 */
    val isRoutingGroup: Boolean get() = id.startsWith(GROUP_PREFIX)

    fun supportedProtocolsSummary(): String {
        if (isRoutingGroup) return "路由组"
        if (customProtocolId.startsWith("plugin:")) return "插件:${customProtocolId.removePrefix("plugin:")}"
        val list = buildList {
            if (responsesUrl.isNotBlank() || protocol == ProviderProtocol.OPENAI_RESPONSES) add("Responses")
            if (chatUrl.isNotBlank() || protocol == ProviderProtocol.OPENAI_CHAT) add("Chat")
            if (anthropicUrl.isNotBlank() || protocol == ProviderProtocol.ANTHROPIC_MESSAGES) add("Anthropic")
            if (geminiUrl.isNotBlank() || protocol == ProviderProtocol.GOOGLE_GEMINI) add("Gemini")
        }.distinct()
        return if (list.isEmpty()) protocol.shortLabel else list.joinToString(" · ")
    }

    fun displayTypeBadge(): String = when {
        isRoutingGroup -> "路由组"
        customProtocolId.startsWith("plugin:") -> "插件:${customProtocolId.removePrefix("plugin:")}"
        else -> protocol.shortLabel
    }

    fun billingLabel(): String = when (billingKind) {
        "plan" -> "订阅套餐"
        "payg" -> "按量计费"
        "free" -> "免费"
        else -> ""
    }

    fun toMetadataJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("protocol", wireProtocolId)
        .put("customProtocolId", customProtocolId)
        .put("autoDetectProtocol", autoDetectProtocol)
        .put("requestOptions", requestOptions.toJson())
        .put("baseUrl", baseUrl)
        .put("authMode", authMode.id)
        .put("models", JSONArray(models))
        .put("modelMap", JSONObject(modelMap))
        .put("modelEfforts", JSONObject().apply { modelEfforts.forEach { (model, efforts) -> put(model, JSONArray(efforts)) } })
        .put("modelServiceTiers", JSONObject().apply { modelServiceTiers.forEach { (model, tiers) -> put(model, JSONArray(tiers)) } })
        .put("modelCapabilities", JSONObject().apply { modelCapabilities.forEach { (model, capability) -> put(model, capability.toJson()) } })
        .put("headers", JSONObject(headers))
        .put("queryParams", JSONObject(queryParams))
        .put("chatUrl", chatUrl)
        .put("responsesUrl", responsesUrl)
        .put("anthropicUrl", anthropicUrl)
        .put("geminiUrl", geminiUrl)
        .put("extraBodyJson", extraBodyJson)
        .put("billingKind", billingKind)
        .put("priceRate", priceRate)
        .put("keyPoolCount", keyPoolCount)
        .put("anthropicAuthFallback", anthropicAuthFallback)
        .put("enabled", enabled)
        .put("proxyUrl", proxyUrl)
        .put("forceHttp1", forceHttp1)
        .put("insecureTls", insecureTls)
        .put("timeoutSec", timeoutSec)
        .put("maxImages", maxImages)
        .put("customUserAgent", customUserAgent)
        .put("learnedAnthropicAuth", learnedAnthropicAuth)
        .put("passReplyHeaders", JSONArray(passReplyHeaders))
        .put("keyMeta", JSONArray().apply { keyMeta.forEach { put(it.toJson()) } })
        .put("balanceConfig", balanceConfig.toJson())
        .put("modelProtocols", JSONObject(modelProtocols))

    fun toGatewayJson(apiKey: String?, apiKeys: List<String> = emptyList()): JSONObject = toMetadataJson().apply {
        val entries = providerKeyEntries(apiKeys, apiKey, keyMeta)
        if (entries.isNotEmpty()) {
            put("apiKey", entries.first().first)
            put("apiKeys", JSONArray(entries.map { it.first }))
            put("keyMeta", JSONArray().apply { entries.forEach { put(it.second.toJson()) } })
        }
    }

    companion object {
        const val CODEX_PREFIX = "galiais_"
        const val GROUP_PREFIX = "group_"

        fun fromCodexProviderId(codexId: String?): String? =
            codexId?.takeIf { it.startsWith(CODEX_PREFIX) }?.removePrefix(CODEX_PREFIX)?.takeIf { it.isNotEmpty() }

        fun fromJson(obj: JSONObject, hasApiKey: Boolean, keyPoolCount: Int = 0): CustomProvider {
            val modelMap = linkedMapOf<String, String>()
            obj.optJSONObject("modelMap")?.let { mm -> mm.keys().forEach { k -> val v = mm.optString(k).trim(); if (k.isNotBlank() && v.isNotBlank()) modelMap[k.trim()] = v } }
            val headers = linkedMapOf<String, String>()
            obj.optJSONObject("headers")?.let { h -> h.keys().forEach { k -> headers[k] = h.optString(k) } }
            val queryParams = linkedMapOf<String, String>()
            obj.optJSONObject("queryParams")?.let { q -> q.keys().forEach { k -> queryParams[k] = q.optString(k) } }
            val modelProtocols = linkedMapOf<String, String>()
            obj.optJSONObject("modelProtocols")?.let { mp ->
                mp.keys().forEach { k ->
                    val v = mp.optString(k).trim()
                    if (k.isNotBlank() && ProviderProtocol.entries.any { it.id == v }) modelProtocols[k.trim()] = v
                }
            }
            val keyMeta = obj.arr("keyMeta").objects().map { ProviderKeyMeta.fromJson(it) }
            val passReplyHeaders = obj.arr("passReplyHeaders").strings().map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
            val rawProto = obj.optString("protocol")
            val customProto = obj.optString("customProtocolId").ifBlank { if (rawProto.startsWith("plugin:")) rawProto else "" }
            return CustomProvider(
                id = obj.getString("id"),
                name = obj.optString("name", obj.getString("id")),
                protocol = ProviderProtocol.of(rawProto),
                baseUrl = obj.optString("baseUrl"),
                authMode = ProviderAuthMode.of(obj.optString("authMode")),
                models = obj.arr("models").strings().filter { it.isNotBlank() }.distinct(),
                modelMap = modelMap,
                modelEfforts = obj.optJSONObject("modelEfforts")?.let { entries ->
                    entries.keys().asSequence().associateWith { key -> entries.arr(key).strings().mapNotNull(::normalizeModelOptionToken).distinct() }
                }.orEmpty(),
                modelServiceTiers = obj.optJSONObject("modelServiceTiers")?.let { entries ->
                    entries.keys().asSequence().associateWith { key -> entries.arr(key).strings().mapNotNull(::normalizeModelOptionToken).distinct() }
                }.orEmpty(),
                modelCapabilities = obj.optJSONObject("modelCapabilities")?.let { entries ->
                    entries.keys().asSequence().mapNotNull { key ->
                        ModelCapability.fromJson(entries.optJSONObject(key))?.let { key.trim() to it }
                    }.toMap()
                }.orEmpty(),
                headers = headers,
                queryParams = queryParams,
                hasApiKey = hasApiKey,
                chatUrl = obj.optString("chatUrl", ""),
                responsesUrl = obj.optString("responsesUrl", ""),
                anthropicUrl = obj.optString("anthropicUrl", ""),
                geminiUrl = obj.optString("geminiUrl", ""),
                extraBodyJson = obj.optString("extraBodyJson", ""),
                billingKind = obj.optString("billingKind", ""),
                priceRate = obj.optDouble("priceRate", 1.0).takeIf { it.isFinite() && it >= 0.0 } ?: 1.0,
                keyPoolCount = keyPoolCount.coerceAtLeast(obj.optInt("keyPoolCount", if (hasApiKey) 1 else 0)),
                anthropicAuthFallback = obj.optBoolean("anthropicAuthFallback", true),
                enabled = obj.optBoolean("enabled", true),
                customProtocolId = customProto,
                autoDetectProtocol = obj.optBoolean("autoDetectProtocol", false),
                requestOptions = ProviderRequestOptions.fromJson(obj.optJSONObject("requestOptions")),
                proxyUrl = obj.optString("proxyUrl", "").trim(),
                forceHttp1 = obj.optBoolean("forceHttp1", false),
                insecureTls = obj.optBoolean("insecureTls", false),
                timeoutSec = obj.optInt("timeoutSec", 0).coerceIn(0, 600),
                maxImages = obj.optInt("maxImages", 0).coerceIn(0, 200),
                customUserAgent = obj.optString("customUserAgent", "").trim(),
                learnedAnthropicAuth = obj.optString("learnedAnthropicAuth", "").trim().takeIf { it in setOf("bearer", "x-api-key") } ?: "",
                passReplyHeaders = passReplyHeaders,
                keyMeta = keyMeta,
                balanceConfig = ProviderBalanceConfig.fromJson(obj.optJSONObject("balanceConfig")),
                modelProtocols = modelProtocols,
            )
        }
    }
}

/** 跨服务商路由组：按故障转移 / 轮询 / 最低费率自动调度多个服务商与模型。 */
@Immutable
data class RoutingTarget(
    val providerId: String,
    val model: String,
    val weight: Int = 1,
) {
    fun toJson(): JSONObject = JSONObject().put("providerId", providerId).put("model", model).put("weight", weight)
    companion object {
        fun fromJson(obj: JSONObject) = RoutingTarget(
            providerId = obj.getString("providerId"),
            model = obj.optString("model"),
            weight = obj.optInt("weight", 1).coerceAtLeast(1),
        )
    }
}

@Immutable
data class RoutingGroup(
    val id: String,
    val name: String,
    val strategy: String = "failover", // "failover" | "round_robin" | "cheapest"
    val targets: List<RoutingTarget> = emptyList(),
) {
    /** 暴露给引擎的虚拟服务商 ID。 */
    val virtualProviderId: String get() = CustomProvider.GROUP_PREFIX + id
    val codexProviderId: String get() = CustomProvider.CODEX_PREFIX + virtualProviderId

    fun strategyLabel(): String = when (strategy) {
        "round_robin" -> "轮询均衡"
        "cheapest" -> "最低费率优先"
        else -> "主备故障转移"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("strategy", strategy)
        .put("targets", JSONArray().apply { targets.forEach { put(it.toJson()) } })

    companion object {
        fun fromJson(obj: JSONObject) = RoutingGroup(
            id = obj.getString("id"),
            name = obj.optString("name", obj.getString("id")),
            strategy = obj.optString("strategy", "failover").takeIf { it in setOf("failover", "round_robin", "cheapest") } ?: "failover",
            targets = obj.arr("targets").objects().mapNotNull { runCatching { RoutingTarget.fromJson(it) }.getOrNull() },
        )
    }
}

/** 协议网关返回的单个服务商实时运行健康快照（密钥冷却与自适应鉴权学习状态）。 */
@Immutable
data class ProviderHealthSnapshot(
    val providerId: String,
    val enabled: Boolean = true,
    val keyCount: Int = 0,
    val coolingCount: Int = 0,
    val maxCooldownSec: Int = 0,
    val learnedAnthropicAuth: String? = null,
    val learnedZhipuCoding: Boolean = false,
) {
    val hasCoolingKeys: Boolean get() = coolingCount > 0 && maxCooldownSec > 0
}

/** 密钥展示脱敏，避免界面明文暴露已保存的备用 API Key。 */
fun maskApiKey(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    if (trimmed.length <= 8) return "••••" + trimmed.takeLast(minOf(4, trimmed.length))
    return trimmed.take(4) + "••••" + trimmed.takeLast(4)
}

private fun isPrivateHost(host: String): Boolean {
    val lower = host.lowercase()
    if (lower in setOf("localhost", "::1", "[::1]") || lower.endsWith(".local")) return true
    if (!Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}").matches(lower)) return false
    val octets = lower.split('.').map { it.toInt() }
    if (octets.any { it !in 0..255 }) return false
    return octets[0] == 127 || octets[0] == 10 ||
        (octets[0] == 192 && octets[1] == 168) ||
        (octets[0] == 172 && octets[1] in 16..31) ||
        (octets[0] == 100 && octets[1] in 64..127)
}

/** 校验并规范化服务商地址：远端必须为 HTTPS，本机/局域网允许 HTTP。 */
fun validateProviderBaseUrl(raw: String): String {
    val rawTrimmed = raw.trim()
    require(rawTrimmed.isNotEmpty()) { "请填写 API 地址" }
    val hasScheme = rawTrimmed.contains("://")
    var trimmed = if (hasScheme) {
        val schemeEnd = rawTrimmed.indexOf("://") + 3
        rawTrimmed.substring(0, schemeEnd) + rawTrimmed.substring(schemeEnd).trimEnd('/')
    } else {
        rawTrimmed.trimEnd('/')
    }
    require(trimmed.isNotEmpty()) { "请填写 API 地址" }
    if (!hasScheme) {
        val host = runCatching { URI("http://$trimmed").host }.getOrNull() ?: error("API 地址缺少主机名")
        trimmed = (if (isPrivateHost(host)) "http://" else "https://") + trimmed
    }
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: error("API 地址格式无效")
    val host = uri.host ?: error("API 地址缺少主机名")
    val allowedScheme = uri.scheme == "https" || (uri.scheme == "http" && isPrivateHost(host))
    require(allowedScheme) { "远端服务商地址必须使用 https://（仅本机或局域网允许 http://）" }
    require(uri.port == -1 || uri.port in 1..65535) { "API 地址端口无效" }
    require(uri.userInfo == null && uri.fragment == null) { "API 地址不能包含账号密码或片段" }
    require(uri.query == null) { "请在查询参数栏填写参数，API 地址仅保留路径" }
    return trimmed
}

fun validateOptionalEndpointUrl(raw: String): String {
    val t = raw.trim()
    return if (t.isEmpty()) "" else validateProviderBaseUrl(t)
}

/** 校验单服务商代理设置：留空跟随全局，"direct"/"none" 强制直连，或 http(s)/socks5 代理地址。 */
fun validateProviderProxyUrl(raw: String): String {
    val t = raw.trim()
    if (t.isEmpty()) return ""
    if (t.equals("direct", true) || t.equals("none", true)) return "direct"
    require(!t.contains('\n') && !t.contains('\r') && !t.contains(' ')) { "代理地址不能包含空格或换行" }
    val uri = runCatching { URI(t) }.getOrNull() ?: error("代理地址格式无效（示例：http://127.0.0.1:7890 或 socks5://127.0.0.1:1080）")
    val scheme = uri.scheme?.lowercase().orEmpty()
    require(scheme in setOf("http", "https", "socks5", "socks5h")) { "代理协议仅支持 http / https / socks5 / socks5h，或填写 direct" }
    require(!uri.host.isNullOrBlank()) { "代理地址缺少主机名" }
    require(uri.port == -1 || uri.port in 1..65535) { "代理端口无效" }
    return t
}

/** 批量切换主机/端口（只替换 scheme://host:port，保留原有协议路径如 /v1、/anthropic、/v1beta）。 */
fun rewriteEndpointOrigin(rawUrl: String, newOriginRaw: String): String {
    val src = rawUrl.trim()
    val targetOrigin = newOriginRaw.trim()
    if (src.isEmpty() || targetOrigin.isEmpty()) return src
    val normalizedTarget = validateProviderBaseUrl(targetOrigin)
    val dstUri = URI(normalizedTarget)
    val srcUri = URI(validateProviderBaseUrl(src))
    val path = srcUri.rawPath.orEmpty().trimEnd('/')
    return "${dstUri.scheme}://${dstUri.rawAuthority}$path"
}

fun newProviderId(): String = java.util.UUID.randomUUID().toString().replace("-", "").take(12)

/** 导出服务商与路由组为便携 JSON（默认不含明文 API Key，确保安全分享与备份）。 */
fun exportProvidersBundleJson(providers: List<CustomProvider>, groups: List<RoutingGroup>): String =
    JSONObject()
        .put("schema", "solbraid.providers.v1")
        .put("exportedAt", System.currentTimeMillis())
        .put("providers", JSONArray().apply { providers.forEach { put(it.toMetadataJson()) } })
        .put("routingGroups", JSONArray().apply { groups.forEach { put(it.toJson()) } })
        .toString(2)

private val SAFE_PROVIDER_ID_REGEX = Regex("^[a-zA-Z0-9_-]{1,64}$")

private fun sanitizeImportedProvider(obj: JSONObject): CustomProvider {
    val rawId = obj.optString("id").trim()
    val safeId = if (SAFE_PROVIDER_ID_REGEX.matches(rawId)) rawId else newProviderId()
    val copy = JSONObject(obj.toString()).put("id", safeId)
    val p = CustomProvider.fromJson(copy, hasApiKey = false)
    return p.normalizedEndpoints(previous = p)
}

/** 从 JSON 文本导入服务商配置（兼容单条对象、数组或完整 bundle），校验所有协议端点 URL 与服务商 ID。 */
fun parseProvidersBundleJson(raw: String): Pair<List<CustomProvider>, List<RoutingGroup>> {
    val trimmed = raw.trim()
    require(trimmed.isNotEmpty()) { "剪贴板内容为空" }
    val providers = mutableListOf<CustomProvider>()
    val groups = mutableListOf<RoutingGroup>()
    if (trimmed.startsWith("[")) {
        JSONArray(trimmed).objects().forEach { obj ->
            providers += sanitizeImportedProvider(obj)
        }
    } else {
        val root = JSONObject(trimmed)
        if (root.has("providers")) {
            root.arr("providers").objects().forEach { obj ->
                providers += sanitizeImportedProvider(obj)
            }
            root.arr("routingGroups").objects().forEach { obj ->
                runCatching { RoutingGroup.fromJson(obj) }.getOrNull()?.let { groups += it }
            }
        } else if (root.has("baseUrl")) {
            providers += sanitizeImportedProvider(root)
        }
    }
    require(providers.isNotEmpty() || groups.isNotEmpty()) { "未在 JSON 中找到有效的服务商配置" }
    return providers to groups
}
