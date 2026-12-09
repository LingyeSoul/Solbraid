package com.galiais.agent.engine

import androidx.compose.runtime.Immutable

import org.json.JSONArray
import org.json.JSONObject

@Immutable
data class ProviderParameterField(
    val key: String,
    val label: String,
    val hint: String,
    val min: Double? = null,
    val max: Double? = null,
    val integer: Boolean = false,
    val choices: List<Pair<String, String>> = emptyList(),
)

val providerParameterFields = listOf(
    ProviderParameterField("temperature", "采样温度", "temperature：0–2；Anthropic 为 0–1", 0.0, 2.0),
    ProviderParameterField("topP", "核采样概率", "top_p / topP：0–1", 0.0, 1.0),
    ProviderParameterField("maxOutputTokens", "最大输出 Token 数", "包含模型输出和适用的思考 Token", 1.0, Int.MAX_VALUE.toDouble(), true),
    ProviderParameterField("topK", "候选词数量", "top_k / topK：Chat 兼容、Anthropic、Gemini", 1.0, Int.MAX_VALUE.toDouble(), true),
    ProviderParameterField("minP", "最小采样概率", "min_p：支持此扩展的 Chat 兼容接口", 0.0, 1.0),
    ProviderParameterField("frequencyPenalty", "频率惩罚", "Chat 兼容、Gemini：−2–2", -2.0, 2.0),
    ProviderParameterField("presencePenalty", "存在惩罚", "Chat 兼容、Gemini：−2–2", -2.0, 2.0),
    ProviderParameterField("seed", "随机种子", "Chat 兼容、Gemini；可复现性由模型决定", Int.MIN_VALUE.toDouble(), Int.MAX_VALUE.toDouble(), true),
    ProviderParameterField("stop", "停止序列 JSON", "字符串数组，如 [\"END\", \"\\nUser:\"]；Responses 不支持"),
    ProviderParameterField("reasoningEffort", "推理强度", "可用值取决于模型；显式设置覆盖 Agent 选择", choices = listOf("none" to "关闭", "minimal" to "最低", "low" to "低", "medium" to "中", "high" to "高", "xhigh" to "极高", "max" to "最高", "ultra" to "超高")),
    ProviderParameterField("thinkingBudget", "思考 Token 预算", "Anthropic：0 或 ≥1024，且小于输出上限；Gemini：−1 为自动、0 为关闭；覆盖推理强度", -1.0, Int.MAX_VALUE.toDouble(), true),
    ProviderParameterField("includeThoughts", "返回思考摘要", "Gemini", choices = listOf("true" to "开启", "false" to "关闭")),
    ProviderParameterField("verbosity", "回答详细程度", "OpenAI Responses；需模型支持", choices = listOf("low" to "简洁", "medium" to "适中", "high" to "详细")),
    ProviderParameterField("responseFormat", "响应格式", "Chat 兼容、Responses、Gemini；JSON Schema 请在协议参数中配置", choices = listOf("text" to "文本", "json" to "JSON")),
    ProviderParameterField("toolChoice", "工具调用策略", "强制调用需有可用工具；关闭会限制 Agent 操作", choices = listOf("auto" to "自动", "none" to "禁用", "required" to "必须调用")),
    ProviderParameterField("parallelToolCalls", "并行工具调用", "Chat 兼容、Responses、Anthropic", choices = listOf("true" to "允许", "false" to "禁止")),
    ProviderParameterField("store", "服务商存储响应", "Chat 兼容、Responses；需服务商支持", choices = listOf("true" to "开启", "false" to "关闭")),
    ProviderParameterField("serviceTier", "速度 / 服务等级", "Chat 兼容、Responses；支持 Ultrafast / Fast / Flex", choices = listOf("auto" to "自动", "default" to "标准", "flex" to "Flex", "priority" to "Fast", "ultrafast" to "Ultrafast")),
)

/** Immutable JSON strings keep Compose edits and persisted provider metadata independent. */
@Immutable
data class ProviderRequestOptions(
    val streamMode: String = "auto",
    val parametersJson: String = "{}",
    val overridesJson: String = "{}",
) {
    val configured: Boolean get() = streamMode != "auto" || JSONObject(parametersJson).length() > 0 || JSONObject(overridesJson).length() > 0
    fun toJson(): JSONObject = JSONObject().put("streamMode", streamMode)
        .put("parameters", JSONObject(parametersJson)).put("overrides", JSONObject(overridesJson))

    fun validated(): ProviderRequestOptions {
        require(streamMode in setOf("auto", "stream", "non_stream")) { "无效的输出传输模式" }
        val parameters = JSONObject(parametersJson)
        parameters.keys().forEach { key ->
            val field = providerParameterFields.firstOrNull { it.key == key } ?: error("未知通用参数：$key")
            val value = parameters.get(key)
            when {
                field.min != null -> {
                    require(value is Number) { "${field.label}必须为数字" }
                    val number = value.toDouble()
                    require(number.isFinite() && number >= field.min && number <= field.max!! && (!field.integer || number % 1.0 == 0.0)) { "${field.label}超出允许范围" }
                }
                field.choices.isNotEmpty() -> {
                    require(if (field.choices.first().first == "true") value is Boolean else value is String) { "${field.label}类型无效" }
                    require(field.choices.any { it.first == value.toString() }) { "${field.label}无效" }
                }
                key == "stop" -> {
                    require(value is JSONArray) { "停止序列必须为字符串数组" }
                    for (i in 0 until value.length()) require(value.get(i) is String && value.getString(i).isNotEmpty()) { "停止序列不能包含空字符串" }
                }
            }
        }
        val protected = setOf("model", "messages", "input", "contents", "system", "systemInstruction", "instructions", "tools", "stream", "stream_options", "__proto__", "constructor", "prototype")
        val overrides = JSONObject(overridesJson)
        fun validateKeys(obj: JSONObject) {
            obj.keys().forEach { key ->
                require(key !in setOf("__proto__", "constructor", "prototype")) { "无效的 JSON 参数名" }
                (obj.opt(key) as? JSONObject)?.let(::validateKeys)
            }
        }
        overrides.keys().forEach { key ->
            require(ProviderProtocol.entries.any { it.id == key }) { "未知协议：$key" }
            val body = overrides.getJSONObject(key)
            body.keys().forEach { require(it !in protected) { "协议参数不能覆盖 $it" } }
            validateKeys(body)
        }
        return this
    }

    companion object {
        fun fromJson(obj: JSONObject?): ProviderRequestOptions = if (obj == null) ProviderRequestOptions() else ProviderRequestOptions(
            streamMode = obj.optString("streamMode", "auto"),
            parametersJson = obj.optJSONObject("parameters")?.toString() ?: "{}",
            overridesJson = obj.optJSONObject("overrides")?.toString() ?: "{}",
        ).validated()

        fun fromFields(streamMode: String, fields: Map<String, String>, overrides: Map<String, String>): ProviderRequestOptions {
            val parameters = JSONObject()
            for (field in providerParameterFields) {
                val value = fields[field.key].orEmpty().trim()
                if (value.isEmpty()) continue
                parameters.put(field.key, when {
                    field.integer -> value.toLongOrNull() ?: error("${field.label}必须为整数")
                    field.min != null -> value.toDoubleOrNull() ?: error("${field.label}必须为数字")
                    field.key == "stop" -> JSONArray(value)
                    field.choices.firstOrNull()?.first == "true" -> value.toBooleanStrict()
                    else -> value
                })
            }
            val custom = JSONObject()
            overrides.forEach { (key, value) -> if (value.isNotBlank()) custom.put(key, JSONObject(value)) }
            return ProviderRequestOptions(streamMode, parameters.toString(), custom.toString()).validated()
        }
    }
}
