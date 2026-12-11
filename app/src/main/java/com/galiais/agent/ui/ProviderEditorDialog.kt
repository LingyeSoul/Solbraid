package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.content.ClipboardManager
import android.content.Context
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.ModelCapability
import com.galiais.agent.engine.ModelCapabilityCategory
import com.galiais.agent.engine.PROVIDER_HEADER_TEMPLATES
import com.galiais.agent.engine.REASONING_EFFORT_VALUES
import com.galiais.agent.engine.ParsedProviderDraft
import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.ProviderBalanceConfig
import com.galiais.agent.engine.ProviderBalanceSnapshot
import com.galiais.agent.engine.ProviderKeyMeta
import com.galiais.agent.engine.ProviderProtocol
import com.galiais.agent.engine.inferModelCapability
import com.galiais.agent.engine.inferModelCatalogMetadata
import com.galiais.agent.engine.isNonChatNoiseModel
import com.galiais.agent.engine.parseModelCatalogCapabilities
import com.galiais.agent.engine.normalizedEndpoints
import com.galiais.agent.engine.parsePastedProvider
import com.galiais.agent.engine.rewriteEndpointOrigin
import com.galiais.agent.engine.suggestedProviderAuth
import com.galiais.agent.engine.maskApiKey
import com.galiais.agent.engine.newProviderId
import com.galiais.agent.engine.suggestProtocolForUrl
import com.galiais.agent.engine.validateProviderBaseUrl
import com.galiais.agent.engine.validateProviderProxyUrl
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.json.JSONTokener

internal data class ProviderFormValidation(
    val nameError: String? = null,
    val baseUrlError: String? = null,
    val customProtocolError: String? = null,
    val priceRateError: String? = null,
    val extraBodyJsonError: String? = null,
) {
    val isValid: Boolean get() =
        nameError == null && baseUrlError == null && customProtocolError == null &&
            priceRateError == null && extraBodyJsonError == null
}

internal fun validateProviderForm(
    name: String,
    baseUrl: String,
    protocol: ProviderProtocol,
    customProtocolId: String,
    billingKind: String,
    priceRateText: String,
    extraBodyJson: String,
): ProviderFormValidation {
    // This validator returns a normalized URL on success and throws on invalid input.
    val baseUrlError = try {
        validateProviderBaseUrl(baseUrl)
        null
    } catch (error: Exception) {
        error.message ?: "请输入有效的服务商地址"
    }
    val translatorId = customProtocolId.trim()
    // Custom translators currently use plugin:<id>; the enum only has built-in protocols.
    val missingTranslator = (protocol.name == "CUSTOM" && translatorId.isEmpty()) ||
        (customProtocolId.isNotEmpty() && translatorId.isEmpty()) ||
        (translatorId.startsWith("plugin:") && translatorId.removePrefix("plugin:").isBlank())
    val priceRate = priceRateText.trim().toDoubleOrNull()
    val invalidPriceRate = billingKind !in setOf("plan", "free") &&
        (priceRate == null || !priceRate.isFinite() || priceRate < 0.0)
    val extraBody = extraBodyJson.trim()
    val invalidExtraBody = extraBody.isNotEmpty() && runCatching {
        val input = JSONTokener(extraBody)
        JSONObject(input)
        require(input.nextClean() == '\u0000') // Reject trailing data after the object, too.
    }.isFailure
    return ProviderFormValidation(
        nameError = if (name.trim().isEmpty()) "请输入服务商名称" else null,
        baseUrlError = baseUrlError,
        customProtocolError = if (missingTranslator) "请选择自定义协议转换器" else null,
        priceRateError = if (invalidPriceRate) "倍率须为大于等于 0 的数字" else null,
        extraBodyJsonError = if (invalidExtraBody) "扩展请求体须为合法 JSON 对象（例如 {\"temperature\": 0.7}）" else null,
    )
}

internal fun addUniqueModelId(existing: List<String>, rawInput: String): Pair<List<String>, Boolean> {
    val modelId = rawInput.trim()
    if (modelId.isEmpty() || existing.any { it.trim() == modelId }) return existing to false
    return (existing + modelId) to true
}

private fun parseModelMap(text: String): Map<String, String> {
    val result = linkedMapOf<String, String>()
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) continue
        val arrowIdx = line.indexOf("->")
        if (arrowIdx > 0) {
            val k = line.substring(0, arrowIdx).trim()
            val v = line.substring(arrowIdx + 2).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) result[k] = v
            continue
        }
        val eqIdx = line.indexOf('=')
        if (eqIdx > 0) {
            val k = line.substring(0, eqIdx).trim()
            val v = line.substring(eqIdx + 1).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) result[k] = v
        }
    }
    return result
}

private fun formatPairs(map: Map<String, String>, sep: String): String =
    map.entries.joinToString("\n") { "${it.key}$sep${it.value}" }

private fun parsePairs(text: String, sep: Char): Map<String, String> {
    val result = linkedMapOf<String, String>()
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        if (line.isEmpty()) continue
        val idx = line.indexOf(sep)
        if (idx > 0) result[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
    }
    return result
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProviderEditorDialog(
    app: GaliaisApplication,
    initial: CustomProvider?,
    importedDraft: ParsedProviderDraft? = null,
    onDismiss: () -> Unit,
    onSaved: (CustomProvider) -> Unit,
) {
    val context = LocalContext.current
    val runtime by app.runtime.snapshot.collectAsState()
    val hostPlugins by app.extensions.hostPlugins.collectAsState()
    val pluginTranslators = remember(hostPlugins) { if (hostPlugins.safeMode) emptyList() else hostPlugins.translators }
    val scope = rememberCoroutineScope()
    val id = remember(initial) { initial?.id ?: newProviderId() }
    var name by remember(initial) { mutableStateOf(initial?.name ?: "") }
    var protocol by remember(initial) { mutableStateOf(initial?.protocol ?: ProviderProtocol.OPENAI_CHAT) }
    var autoDetectProtocol by remember(initial) { mutableStateOf(initial?.autoDetectProtocol ?: true) }
    var authManuallySelected by remember(initial) { mutableStateOf(initial != null && !initial.autoDetectProtocol) }
    var customProtocolId by remember(initial) { mutableStateOf(initial?.customProtocolId ?: "") }
    var baseUrl by remember(initial) { mutableStateOf(initial?.baseUrl.orEmpty()) }
    var authMode by remember(initial) { mutableStateOf(initial?.authMode ?: ProviderAuthMode.BEARER) }
    var apiKey by remember(initial) { mutableStateOf("") }
    val backupKeys = remember(initial) {
        mutableStateListOf<String>().apply {
            initial?.let { addAll(app.settings.providerApiKeys(it.id).drop(1)) }
        }
    }
    val keyMetaList = remember(initial) {
        mutableStateListOf<ProviderKeyMeta>().apply {
            addAll(initial?.keyMeta.orEmpty())
        }
    }
    var newBackupKey by remember { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }
    var clearKey by remember(initial) { mutableStateOf(false) }
    var chatUrl by remember(initial) { mutableStateOf(initial?.chatUrl ?: "") }
    var responsesUrl by remember(initial) { mutableStateOf(initial?.responsesUrl ?: "") }
    var anthropicUrl by remember(initial) { mutableStateOf(initial?.anthropicUrl ?: "") }
    var geminiUrl by remember(initial) { mutableStateOf(initial?.geminiUrl ?: "") }
    var modelProtocolsText by remember(initial) {
        mutableStateOf(initial?.modelProtocols?.let { formatPairs(it, " -> ") } ?: "")
    }
    var billingKind by remember(initial) { mutableStateOf(initial?.billingKind ?: "") }
    var priceRateText by remember(initial) {
        mutableStateOf(
            when {
                initial == null -> "1.0"
                initial.billingKind in setOf("plan", "free") -> "0.0"
                else -> initial.priceRate.toString()
            },
        )
    }
    val requestOptions = remember(initial) { ProviderRequestOptionsDraft(initial?.requestOptions ?: com.galiais.agent.engine.ProviderRequestOptions()) }
    var extraBodyJson by remember(initial) { mutableStateOf(initial?.extraBodyJson ?: "") }
    var proxyUrl by remember(initial) { mutableStateOf(initial?.proxyUrl ?: "") }
    var forceHttp1 by remember(initial) { mutableStateOf(initial?.forceHttp1 ?: false) }
    var insecureTls by remember(initial) { mutableStateOf(initial?.insecureTls ?: false) }
    var timeoutSecText by remember(initial) { mutableStateOf(initial?.timeoutSec?.takeIf { it > 0 }?.toString().orEmpty()) }
    var maxImagesText by remember(initial) { mutableStateOf(initial?.maxImages?.takeIf { it > 0 }?.toString().orEmpty()) }
    var customUserAgent by remember(initial) { mutableStateOf(initial?.customUserAgent ?: "") }
    var passReplyHeadersText by remember(initial) { mutableStateOf(initial?.passReplyHeaders?.joinToString(", ").orEmpty()) }
    var anthropicAuthFallback by remember(initial) { mutableStateOf(initial?.anthropicAuthFallback ?: true) }
    var learnedAnthropicAuth by remember(initial) { mutableStateOf(initial?.learnedAnthropicAuth ?: "") }
    var balanceMode by remember(initial) { mutableStateOf(initial?.balanceConfig?.mode ?: "auto") }
    var balanceUrl by remember(initial) { mutableStateOf(initial?.balanceConfig?.url ?: "") }
    var balanceMethod by remember(initial) { mutableStateOf(initial?.balanceConfig?.method ?: "GET") }
    var balanceJsonPath by remember(initial) { mutableStateOf(initial?.balanceConfig?.jsonPath ?: "") }
    var balanceCurrency by remember(initial) { mutableStateOf(initial?.balanceConfig?.currency ?: "USD") }
    var balancePreview by remember(initial) { mutableStateOf<ProviderBalanceSnapshot?>(null) }
    var showSmartPasteDialog by remember { mutableStateOf(false) }
    var showOriginRewriteDialog by remember { mutableStateOf(false) }
    var diagnosticsReport by remember(initial) { mutableStateOf<JSONObject?>(null) }
    var matrixProbeResult by remember(initial) { mutableStateOf<JSONObject?>(null) }
    var suggestedFixUrl by remember(initial) { mutableStateOf<Pair<String, String>?>(null) } // url to note
    var detectedClipboardDraft by remember(initial) { mutableStateOf<ParsedProviderDraft?>(null) }
    val currentSettings by app.settings.state.collectAsState()
    var setCodexDefault by remember(initial) { mutableStateOf(initial != null && currentSettings.codexProviderId == initial.id) }
    var setClaudeDefault by remember(initial) { mutableStateOf(initial != null && currentSettings.claudeProviderId == initial.id) }
    var setAgyDefault by remember(initial) { mutableStateOf(initial != null && currentSettings.agentProviders["antigravity"] == initial.id) }
    val models = remember(initial) {
        mutableStateListOf<String>().apply {
            addAll(initial?.models.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.distinct())
        }
    }
    val modelEfforts = remember(initial) {
        mutableStateMapOf<String, List<String>>().apply { putAll(initial?.modelEfforts.orEmpty()) }
    }
    val modelCapabilities = remember(initial) {
        mutableStateMapOf<String, ModelCapability>().apply { putAll(initial?.modelCapabilities.orEmpty()) }
    }
    var capabilityModel by remember(initial) { mutableStateOf(initial?.models?.firstOrNull().orEmpty()) }
    var newModel by remember { mutableStateOf("") }
    var modelInputError by remember { mutableStateOf<String?>(null) }
    var modelMapText by remember(initial) { mutableStateOf(initial?.modelMap?.let { formatPairs(it, " -> ") } ?: "") }
    var headersText by remember(initial) { mutableStateOf(initial?.headers?.let { formatPairs(it, ": ") } ?: "") }
    var queryText by remember(initial) { mutableStateOf(initial?.queryParams?.let { formatPairs(it, "=") } ?: "") }
    var protocolMenu by remember { mutableStateOf(false) }
    var authMenu by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }
    var fetchedModels by remember { mutableStateOf<List<String>?>(null) }
    var lastRemoteCatalog by remember(initial) { mutableStateOf<List<String>>(emptyList()) }
    var managingSelectedModels by remember { mutableStateOf(false) }
    var detectedSetup by remember(initial) { mutableStateOf<Triple<String, CustomProvider, org.json.JSONObject>?>(null) }
    val suggestedProtocol = remember(baseUrl, protocol, customProtocolId, autoDetectProtocol) {
        if (customProtocolId.startsWith("plugin:") || autoDetectProtocol) null
        else suggestProtocolForUrl(baseUrl)?.takeIf { it != protocol }
    }
    var saveAttempted by remember(initial) { mutableStateOf(false) }
    var nameEdited by remember(initial) { mutableStateOf(false) }
    var baseUrlEdited by remember(initial) { mutableStateOf(false) }
    var customProtocolEdited by remember(initial) { mutableStateOf(false) }
    var priceRateEdited by remember(initial) { mutableStateOf(false) }
    var extraBodyJsonEdited by remember(initial) { mutableStateOf(false) }
    val validation = remember(name, baseUrl, protocol, customProtocolId, billingKind, priceRateText, extraBodyJson) {
        validateProviderForm(name, baseUrl, protocol, customProtocolId, billingKind, priceRateText, extraBodyJson)
    }
    val proxyError = remember(proxyUrl) {
        if (proxyUrl.isBlank()) null else runCatching { validateProviderProxyUrl(proxyUrl) }.exceptionOrNull()?.message
    }
    val balanceUrlError = remember(balanceMode, balanceUrl) {
        if (balanceMode != "custom" || balanceUrl.isBlank()) null
        else runCatching { validateProviderBaseUrl(balanceUrl) }.exceptionOrNull()?.message
    }
    val nameError = validation.nameError.takeIf { nameEdited || saveAttempted }
    val baseUrlError = validation.baseUrlError.takeIf { baseUrlEdited || saveAttempted }
    val customProtocolError = validation.customProtocolError.takeIf { customProtocolEdited || saveAttempted }
    val priceRateError = validation.priceRateError.takeIf { priceRateEdited || saveAttempted }
    val extraBodyJsonError = validation.extraBodyJsonError.takeIf { extraBodyJsonEdited || saveAttempted }
    val formFullyValid = validation.isValid && proxyError == null && balanceUrlError == null
    val validationSummary = if (saveAttempted && !formFullyValid) {
        listOfNotNull(validation.nameError, validation.baseUrlError, validation.customProtocolError,
            validation.priceRateError, validation.extraBodyJsonError, proxyError, balanceUrlError).joinToString("\n")
    } else null

    fun applyParsedDraft(draft: ParsedProviderDraft) {
        if (draft.name.isNotBlank() && (name.isBlank() || initial == null)) name = draft.name.take(80)
        if (draft.baseUrl.isNotBlank()) {
            baseUrl = draft.baseUrl
            detectedSetup = null
        }
        if (draft.protocol != null) {
            protocol = draft.protocol
            autoDetectProtocol = false
            customProtocolId = ""
        } else {
            autoDetectProtocol = true
        }
        if (draft.authMode != null) {
            authMode = draft.authMode
            authManuallySelected = true
        }
        if (draft.apiKey.isNotBlank()) {
            apiKey = draft.apiKey
            clearKey = false
        }
        if (draft.chatUrl.isNotBlank()) chatUrl = draft.chatUrl
        if (draft.responsesUrl.isNotBlank()) responsesUrl = draft.responsesUrl
        if (draft.anthropicUrl.isNotBlank()) anthropicUrl = draft.anthropicUrl
        if (draft.geminiUrl.isNotBlank()) geminiUrl = draft.geminiUrl
        if (draft.models.isNotEmpty()) {
            draft.models.forEach { m -> if (m !in models) models.add(m) }
        }
        if (draft.modelMap.isNotEmpty()) {
            val merged = parseModelMap(modelMapText) + draft.modelMap
            modelMapText = formatPairs(merged, " -> ")
        }
        if (draft.headers.isNotEmpty()) {
            val merged = parsePairs(headersText, ':') + draft.headers
            headersText = formatPairs(merged, ": ")
        }
        if (draft.queryParams.isNotEmpty()) {
            val merged = parsePairs(queryText, '=') + draft.queryParams
            queryText = formatPairs(merged, "=")
        }
        if (draft.extraBodyJson.isNotBlank()) extraBodyJson = draft.extraBodyJson
        draft.balanceConfig?.let { bc ->
            balanceMode = bc.mode
            balanceUrl = bc.url
            balanceMethod = bc.method
            balanceJsonPath = bc.jsonPath
            balanceCurrency = bc.currency
        }
        if (draft.billingKind.isNotBlank()) billingKind = draft.billingKind
        draft.priceRate?.let { priceRateText = it.toString() }
        statusError = false
        statusText = buildString {
            append("已从「${draft.sourceLabel}」智能填入配置")
            if (draft.warning.isNotBlank()) append("（${draft.warning}）")
        }
    }

    LaunchedEffect(initial, importedDraft) {
        if (importedDraft != null) {
            applyParsedDraft(importedDraft)
        } else if (initial == null) {
            val clipText = runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
            }.getOrDefault("")
            detectedClipboardDraft = runCatching { parsePastedProvider(clipText) }.getOrNull()
        }
    }

    fun ensureKeyMetaIndex(idx: Int): ProviderKeyMeta {
        while (keyMetaList.size <= idx) keyMetaList.add(ProviderKeyMeta())
        return keyMetaList[idx]
    }

    fun syncBillingDefaults(kind: String) {
        billingKind = kind
        priceRateText = if (kind in setOf("plan", "free")) "0.0" else if (priceRateText == "0.0" || priceRateText == "0" || priceRateText.isBlank()) "1.0" else priceRateText
    }

    fun addBackupKeyInput() {
        val entries = newBackupKey.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (entries.isEmpty()) return
        for (entry in entries) {
            if (entry !in backupKeys && backupKeys.size < 31) backupKeys.add(entry)
        }
        newBackupKey = ""
        clearKey = false
    }

    fun resolvedPool(): List<String>? {
        if (clearKey) return emptyList()
        val existingPrimary = if (apiKey.isBlank()) initial?.let { app.settings.providerApiKey(it.id) } else apiKey.trim()
        val pendingExtras = newBackupKey.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val extras = (backupKeys + pendingExtras).distinct()
        val combined = buildList {
            if (!existingPrimary.isNullOrBlank()) add(existingPrimary)
            extras.forEach { if (it !in this) add(it) }
        }
        val hadPool = (initial?.keyPoolCount ?: 0) > 1
        return if (apiKey.isNotBlank() || extras.isNotEmpty() || hadPool) combined else null
    }

    fun parseModelProtocols(text: String): Map<String, String> =
        parseModelMap(text).filterValues { v -> ProviderProtocol.entries.any { it.id == v } }

    fun draftProvider(): CustomProvider {
        val effectiveRate = if (billingKind in setOf("plan", "free")) 0.0
        else priceRateText.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 1.0
        val cleanExtra = extraBodyJson.trim()
        if (cleanExtra.isNotEmpty()) org.json.JSONObject(cleanExtra) // 校验合法 JSON 对象
        val totalKeySlots = (if ((initial?.hasApiKey == true && !clearKey) || apiKey.isNotBlank()) 1 else 0) + backupKeys.size
        val trimmedKeyMeta = keyMetaList.take(maxOf(1, totalKeySlots))
        return CustomProvider(
            id = id,
            name = name.trim().ifEmpty { protocol.shortLabel },
            protocol = protocol,
            baseUrl = validateProviderBaseUrl(baseUrl),
            authMode = authMode,
            models = models.distinct(),
            modelMap = parseModelMap(modelMapText),
            modelEfforts = modelEfforts.filterKeys { it in models }.toMap(),
            modelServiceTiers = initial?.modelServiceTiers.orEmpty(),
            modelCapabilities = modelCapabilities.filterKeys { it in models }.filterValues { !it.isEmpty }.toMap(),
            headers = parsePairs(headersText, ':'),
            queryParams = parsePairs(queryText, '='),
            hasApiKey = (initial?.hasApiKey == true && !clearKey) || apiKey.isNotBlank() || backupKeys.isNotEmpty(),
            chatUrl = if (protocol == ProviderProtocol.OPENAI_CHAT) "" else chatUrl.trim(),
            responsesUrl = if (protocol == ProviderProtocol.OPENAI_RESPONSES) "" else responsesUrl.trim(),
            anthropicUrl = if (protocol == ProviderProtocol.ANTHROPIC_MESSAGES) "" else anthropicUrl.trim(),
            geminiUrl = if (protocol == ProviderProtocol.GOOGLE_GEMINI) "" else geminiUrl.trim(),
            extraBodyJson = cleanExtra,
            requestOptions = requestOptions.build(),
            billingKind = billingKind,
            priceRate = effectiveRate,
            anthropicAuthFallback = anthropicAuthFallback,
            enabled = initial?.enabled ?: true,
            customProtocolId = customProtocolId.trim(),
            autoDetectProtocol = autoDetectProtocol && customProtocolId.isBlank(),
            proxyUrl = validateProviderProxyUrl(proxyUrl),
            forceHttp1 = forceHttp1,
            insecureTls = insecureTls,
            timeoutSec = (timeoutSecText.toIntOrNull() ?: 0).coerceIn(0, 600),
            maxImages = (maxImagesText.toIntOrNull() ?: 0).coerceIn(0, 200),
            customUserAgent = customUserAgent.trim(),
            learnedAnthropicAuth = learnedAnthropicAuth,
            passReplyHeaders = passReplyHeadersText.split(',', '\n').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct(),
            keyMeta = trimmedKeyMeta,
            balanceConfig = ProviderBalanceConfig(
                mode = balanceMode,
                url = if (balanceMode == "custom") balanceUrl.trim() else "",
                method = balanceMethod,
                jsonPath = balanceJsonPath.trim(),
                currency = balanceCurrency.trim().ifEmpty { "USD" },
            ),
            modelProtocols = parseModelProtocols(modelProtocolsText),
        )
    }

    fun setupSignature(): String = org.json.JSONObject()
        .put("baseUrl", validateProviderBaseUrl(baseUrl)).put("protocol", protocol.id)
        .put("autoDetect", autoDetectProtocol).put("customProtocol", customProtocolId).put("authMode", authMode.id)
        .put("headers", org.json.JSONObject(parsePairs(headersText, ':'))).put("query", org.json.JSONObject(parsePairs(queryText, '=')))
        .put("proxyUrl", proxyUrl).put("insecureTls", insecureTls).put("forceHttp1", forceHttp1)
        .put("apiKey", apiKey).put("clearKey", clearKey).put("pool", org.json.JSONArray(resolvedPool().orEmpty()))
        .toString()

    suspend fun preparedProvider(): CustomProvider {
        val draft = draftProvider()
        if (!autoDetectProtocol || customProtocolId.isNotBlank() || suggestProtocolForUrl(baseUrl) != null ||
            (initial != null && initial.baseUrl == draft.baseUrl && initial.protocol == draft.protocol)) return draft.normalizedEndpoints(previous = initial)
        val signature = setupSignature()
        detectedSetup?.takeIf { it.first == signature }?.second?.let {
            return draft.copy(
                protocol = it.protocol,
                baseUrl = it.baseUrl,
                authMode = it.authMode,
                chatUrl = it.chatUrl.ifBlank { draft.chatUrl },
                responsesUrl = it.responsesUrl.ifBlank { draft.responsesUrl },
                anthropicUrl = it.anthropicUrl.ifBlank { draft.anthropicUrl },
                geminiUrl = it.geminiUrl.ifBlank { draft.geminiUrl },
            ).normalizedEndpoints(previous = initial)
        }
        check(runtime.ready) { "启动运行环境后可自动识别此地址，或手动选择接口协议" }
        statusError = false
        statusText = "正在并发探测四协议与可用端点…"
        val result = app.conversations.detectProvider(draft, apiKey.ifBlank { null }, resolvedPool())
        check(setupSignature() == signature) { "配置已更改，请重新检测" }
        val resolvedProto = ProviderProtocol.of(result.getString("protocol"))
        val discovered = result.optJSONObject("discoveredEndpoints")
        val autoChat = if (resolvedProto == ProviderProtocol.OPENAI_CHAT) "" else draft.chatUrl.ifBlank { discovered?.optString("openai_chat").orEmpty() }
        val autoResp = if (resolvedProto == ProviderProtocol.OPENAI_RESPONSES) "" else draft.responsesUrl.ifBlank { discovered?.optString("openai_responses").orEmpty() }
        val autoAnth = if (resolvedProto == ProviderProtocol.ANTHROPIC_MESSAGES) "" else draft.anthropicUrl.ifBlank { discovered?.optString("anthropic_messages").orEmpty() }
        val autoGem = if (resolvedProto == ProviderProtocol.GOOGLE_GEMINI) "" else draft.geminiUrl.ifBlank { discovered?.optString("google_gemini").orEmpty() }
        val resolved = draft.copy(
            protocol = resolvedProto,
            baseUrl = result.getString("baseUrl"),
            authMode = ProviderAuthMode.of(result.getString("authMode")),
            chatUrl = autoChat,
            responsesUrl = autoResp,
            anthropicUrl = autoAnth,
            geminiUrl = autoGem,
        ).normalizedEndpoints(previous = initial)
        protocol = resolved.protocol
        authMode = resolved.authMode
        if (autoChat.isNotBlank()) chatUrl = autoChat
        if (autoResp.isNotBlank()) responsesUrl = autoResp
        if (autoAnth.isNotBlank()) anthropicUrl = autoAnth
        if (autoGem.isNotBlank()) geminiUrl = autoGem
        detectedSetup = Triple(setupSignature(), resolved, result)
        return resolved
    }

    GaliaisSheet(onDismissRequest = { if (!busy) onDismiss() }) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp, top = 2.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        if (initial == null) "添加自定义服务商" else "编辑服务商",
                        style = MaterialTheme.typography.titleLarge,
                        color = G.ink,
                    )
                    Text(
                        if (initial == null) "智能粘贴识别或完全自定义任意端点与协议" else formatProviderHost(initial.baseUrl),
                        style = MaterialTheme.typography.labelSmall,
                        color = G.inkSubtle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = { if (!busy) onDismiss() }) {
                    Icon(GaliaisIcons.Close, contentDescription = "关闭", tint = G.inkMuted, modifier = Modifier.size(18.dp))
                }
            }
            Hairline()

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .heightIn(max = 580.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SmartPasteImportBanner(
                    detectedClipboardDraft = if (initial == null) detectedClipboardDraft else null,
                    onApplyDraft = { draft ->
                        applyParsedDraft(draft)
                        detectedClipboardDraft = null
                    },
                    onOpenManualPaste = { showSmartPasteDialog = true },
                )

                // 卡片 1：基础连接与认证
                CrispCard(padding = PaddingValues(13.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(11.dp)) {
                        Text("基础连接与鉴权", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, color = G.ink)
                        GaliaisTextField(
                    value = name,
                    onValueChange = { name = it.take(80); nameEdited = true },
                    label = { Text("服务商名称") },
                    isError = nameError != null,
                    supportingText = if (nameError != null) { { Text(nameError, color = G.danger) } } else null,
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )

                // 协议选择器
                Box {
                    val activeTranslator = pluginTranslators.firstOrNull { "plugin:${it.id}" == customProtocolId }
                    val protoLabel = if (customProtocolId.startsWith("plugin:")) {
                        "插件协议：${activeTranslator?.name ?: customProtocolId.removePrefix("plugin:")}"
                    } else if (autoDetectProtocol) "自动识别" else protocol.label
                    PickerField(
                        label = "接口协议",
                        value = protoLabel,
                        onClick = { protocolMenu = true },
                        modifier = Modifier.semantics { customProtocolError?.let { error(it) } },
                    )
                    GaliaisDropdownMenu(expanded = protocolMenu, onDismissRequest = { protocolMenu = false }, matchAnchorWidth = true) {
                        Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            GaliaisMenuRow(
                                title = "自动识别",
                                subtitle = "根据地址匹配，必要时在线检测",
                                selected = autoDetectProtocol && customProtocolId.isBlank(),
                                onClick = {
                                    customProtocolEdited = true
                                    autoDetectProtocol = true
                                    customProtocolId = ""
                                    protocol = suggestProtocolForUrl(baseUrl) ?: ProviderProtocol.OPENAI_CHAT
                                    if (!authManuallySelected) authMode = suggestedProviderAuth(baseUrl, protocol)
                                    protocolMenu = false
                                },
                            )
                            ProviderProtocol.entries.forEach { item ->
                                GaliaisMenuRow(
                                    title = item.label,
                                    selected = !autoDetectProtocol && customProtocolId.isBlank() && protocol == item,
                                    onClick = {
                                        customProtocolEdited = true
                                        protocol = item
                                        autoDetectProtocol = false
                                        customProtocolId = ""
                                        authMode = item.defaultAuth
                                        protocolMenu = false
                                    },
                                )
                            }
                            if (pluginTranslators.isNotEmpty()) {
                                MenuDivider()
                                pluginTranslators.forEach { tr ->
                                    val wire = "plugin:${tr.id}"
                                    GaliaisMenuRow(
                                        title = "插件：${tr.name} ($wire)",
                                        subtitle = tr.description.ifBlank { "由插件 ${tr.pluginId} 热注册" },
                                        selected = customProtocolId == wire,
                                        onClick = {
                                            customProtocolEdited = true
                                            customProtocolId = wire
                                            autoDetectProtocol = false
                                            protocolMenu = false
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
                customProtocolError?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = G.danger)
                }
                val activePluginTranslator = remember(pluginTranslators, customProtocolId) {
                    pluginTranslators.firstOrNull { "plugin:${it.id}" == customProtocolId }
                }
                Text(
                    if (customProtocolId.startsWith("plugin:")) "由插件协议转换（$customProtocolId）"
                    else if (autoDetectProtocol) "填写地址与 API Key 后自动匹配协议。" else protocol.hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = G.inkSubtle,
                )
                if (customProtocolId.startsWith("plugin:") && activePluginTranslator == null) {
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.warningTint) {
                        Text(
                            "插件协议（$customProtocolId）未加载，请启用对应插件或切换协议。",
                            style = MaterialTheme.typography.bodySmall,
                            color = G.warning,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        )
                    }
                }

                GaliaisTextField(
                    value = baseUrl,
                    onValueChange = { raw ->
                        baseUrlEdited = true
                        val next = raw.trim()
                        if (next != baseUrl) {
                            baseUrl = next
                            detectedSetup = null
                            if (autoDetectProtocol) {
                                protocol = suggestProtocolForUrl(next) ?: ProviderProtocol.OPENAI_CHAT
                                if (!authManuallySelected) authMode = suggestedProviderAuth(next, protocol)
                            }
                            // 修改主 Base URL 时清空预设自带的多协议覆盖端点，防止旧厂商地址静默劫持请求。
                            responsesUrl = ""
                            chatUrl = ""
                            anthropicUrl = ""
                            geminiUrl = ""
                        }
                    },
                    label = { Text("服务商地址") },
                    placeholder = { Text("api.example.com") },
                    isError = baseUrlError != null,
                    supportingText = {
                        Text(baseUrlError ?: "支持域名、基础地址或完整接口地址", color = if (baseUrlError != null) G.danger else G.inkMuted)
                    },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                val detected = detectedSetup?.takeIf { runCatching { it.first == setupSignature() }.getOrDefault(false) }?.second
                val endpointPreview = when {
                    customProtocolId.startsWith("plugin:") -> ""
                    detected != null -> detected.protocol.resolvedEndpointPreview(detected.baseUrl)
                    autoDetectProtocol && suggestProtocolForUrl(baseUrl) == null -> ""
                    else -> protocol.resolvedEndpointPreview(baseUrl,
                        preserveBase = initial?.baseUrl?.trim()?.trimEnd('/') == baseUrl.trim().trimEnd('/'))
                }.let { preview ->
                    if (requestOptions.streamMode == "non_stream") preview.replace(":streamGenerateContent", ":generateContent") else preview
                }
                if (endpointPreview.isNotEmpty()) {
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                endpointPreview,
                                fontFamily = Mono,
                                fontSize = 11.sp,
                                color = G.inkMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            CompactActionButton(text = "批量改主机", onClick = { showOriginRewriteDialog = true })
                        }
                    }
                }
                suggestedProtocol?.let { suggested ->
                    Surface(
                        onClick = {
                            protocol = suggested
                            customProtocolId = ""
                            authMode = suggested.defaultAuth
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = D.shape(8.dp),
                        color = G.accentContainer,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                "检测到该地址更匹配「${suggested.label}」，点击切换",
                                style = MaterialTheme.typography.labelSmall,
                                color = G.onAccentContainer,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.weight(1f),
                            )
                            Text("切换 →", style = MaterialTheme.typography.labelSmall, color = G.accent, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                // 认证方式
                Box {
                    PickerField(
                        label = "认证方式",
                        value = authMode.label,
                        onClick = { authMenu = true },
                    )
                    GaliaisDropdownMenu(expanded = authMenu, onDismissRequest = { authMenu = false }, matchAnchorWidth = true) {
                        Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            ProviderAuthMode.entries.forEach { item ->
                                GaliaisMenuRow(
                                    title = item.label,
                                    selected = authMode == item,
                                    onClick = { authMode = item; authManuallySelected = true; authMenu = false },
                                )
                            }
                        }
                    }
                }

                if (authMode != ProviderAuthMode.NONE) {
                    GaliaisTextField(
                        value = apiKey,
                        onValueChange = { apiKey = it.trim(); if (it.isNotBlank()) clearKey = false },
                        label = { Text(if (initial?.hasApiKey == true && !clearKey) "API Key（留空保留原密钥）" else "API Key") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            if (apiKey.isNotEmpty()) {
                                IconButton(
                                    onClick = { showKey = !showKey },
                                    modifier = Modifier.sizeIn(minWidth = 44.dp, minHeight = 44.dp).semantics {
                                        role = Role.Button
                                        contentDescription = if (showKey) "隐藏 API Key" else "显示 API Key"
                                    },
                                ) {
                                    Icon(
                                        if (showKey) GaliaisIcons.EyeOff else GaliaisIcons.Eye,
                                        contentDescription = null,
                                        tint = G.inkMuted,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (initial?.hasApiKey == true && apiKey.isBlank()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(D.shape(8.dp))
                                .toggleable(clearKey, role = Role.Checkbox) { clearKey = it }
                                .padding(horizontal = 4.dp, vertical = 6.dp),
                        ) {
                            GaliaisCheckbox(clearKey)
                            Text("清除已保存的密钥", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                        }
                    }
                }
                    }
                }

                // 卡片 2：模型列表与在线检测
                CrispCard(padding = PaddingValues(13.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("已启用模型（${models.size}）", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, color = G.ink, modifier = Modifier.weight(1f))
                            if (models.isNotEmpty() || lastRemoteCatalog.isNotEmpty()) {
                                CompactActionButton(text = if (lastRemoteCatalog.isNotEmpty()) "选择模型 (${models.size}/${lastRemoteCatalog.size})" else "管理已选 (${models.size})", tonal = true, onClick = { managingSelectedModels = true })
                            }
                            if (models.size >= 2) {
                                CompactActionButton(text = "清空", onClick = { models.clear() })
                            }
                        }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GaliaisTextField(
                        value = newModel,
                        onValueChange = { newModel = it; modelInputError = null },
                        label = { Text("手动添加模型 ID") },
                        isError = modelInputError != null,
                        supportingText = if (modelInputError != null) { { Text(modelInputError.orEmpty(), color = G.danger) } } else null,
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.weight(1f),
                    )
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(if (newModel.isNotBlank()) G.accent else G.surfaceSubtle)
                            .semantics { contentDescription = "添加模型" }
                            .clickable(enabled = newModel.isNotBlank(), role = Role.Button) {
                                val (updated, added) = addUniqueModelId(models, newModel)
                                if (added) {
                                    models.add(updated.last())
                                    newModel = ""
                                    modelInputError = null
                                } else {
                                    modelInputError = "模型 ID 已存在"
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            GaliaisIcons.Add,
                            contentDescription = null,
                            tint = if (newModel.isNotBlank()) G.onAccent else G.inkSubtle,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                if (models.isEmpty()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = D.shape(9.dp),
                        color = G.surfaceSubtle,
                        border = BorderStroke(0.5.dp, G.border),
                    ) {
                        Text(
                            "尚未选择模型，可拉取列表勾选或手动添加。",
                            style = MaterialTheme.typography.bodySmall,
                            color = G.inkMuted,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        )
                    }
                } else {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(D.shape(10.dp))
                            .clickable(role = Role.Button) { managingSelectedModels = true },
                        shape = D.shape(10.dp),
                        color = G.surfaceSubtle,
                        border = BorderStroke(0.75.dp, G.border),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            val previewModels = models.take(4)
                            previewModels.forEach { m ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        m,
                                        modifier = Modifier.weight(1f),
                                        fontFamily = Mono,
                                        fontSize = 12.sp,
                                        color = G.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Box(
                                        modifier = Modifier
                                            .size(22.dp)
                                            .clip(CircleShape)
                                            .clickable(role = Role.Button) { models.remove(m) },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(GaliaisIcons.Close, contentDescription = "移除模型 $m", tint = G.inkMuted, modifier = Modifier.size(11.dp))
                                    }
                                }
                            }
                            if (models.size > previewModels.size) {
                                Hairline(Modifier.padding(vertical = 2.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        "另有 ${models.size - previewModels.size} 个已选模型（共 ${models.size} 个）",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = G.accent,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        "点击管理 / 勾选 →",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = G.accent,
                                    )
                                }
                            }
                        }
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryPillButton(
                        text = "拉取并选择模型",
                        enabled = runtime.ready && !busy && baseUrl.isNotBlank(),
                        onClick = {
                            busy = true; statusText = null
                            scope.launch {
                                try {
                                    val prepared = preparedProvider()
                                    val res = detectedSetup?.takeIf { it.first == setupSignature() }?.third
                                        ?: app.conversations.testProvider(prepared, apiKey.ifBlank { null }, resolvedPool())
                                    val ms = res.optInt("latencyMs")
                                    val suggestedUrl = res.optString("suggestedBaseUrl").trim()
                                    val autoNote = res.optString("autoFixNote").trim()
                                    if (suggestedUrl.isNotBlank() && suggestedUrl != baseUrl) {
                                        suggestedFixUrl = suggestedUrl to autoNote.ifBlank { "探测到可用地址：$suggestedUrl" }
                                    } else {
                                        suggestedFixUrl = null
                                    }
                                    val learned = res.optString("learnedAnthropicAuth").trim()
                                    if (learned in setOf("bearer", "x-api-key")) learnedAnthropicAuth = learned
                                    val remoteArr = res.optJSONArray("models")
                                    val list = buildList {
                                        if (remoteArr != null) {
                                            for (i in 0 until remoteArr.length()) {
                                                val m = remoteArr.optString(i).trim()
                                                if (m.isNotEmpty()) add(m)
                                            }
                                        }
                                    }
                                    val fetchedCaps = parseModelCatalogCapabilities(res.optJSONArray("catalog"))
                                    fetchedCaps.forEach { (id, capability) ->
                                        if (id in list) {
                                            val existing = modelCapabilities[id]
                                            modelCapabilities[id] = existing?.mergedWith(capability) ?: capability
                                        }
                                    }
                                    if (list.isEmpty()) {
                                        statusText = "连接正常（${ms}ms），未返回模型列表，可手动添加"
                                        statusError = false
                                    } else {
                                        lastRemoteCatalog = list
                                        fetchedModels = list
                                        statusText = "已拉取 ${list.size} 个模型（${ms}ms），请按需勾选"
                                        statusError = false
                                    }
                                } catch (error: Exception) { statusText = "连接失败：${error.message}"; statusError = true }
                                busy = false
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    SecondaryPillButton(
                        text = "推理实测 Ping",
                        enabled = runtime.ready && !busy && baseUrl.isNotBlank(),
                        onClick = {
                            busy = true; statusText = null
                            scope.launch {
                                try {
                                    val res = app.conversations.pingProvider(preparedProvider(), apiKey.ifBlank { null }, models.firstOrNull(), resolvedPool())
                                    val m = res.optString("mappedModel").ifBlank { res.optString("model") }
                                    val ttft = res.optInt("ttftMs")
                                    val ms = res.optInt("latencyMs")
                                    val prev = res.optString("preview")
                                    statusText = "实测成功（$m）· TTFT ${ttft}ms / 总 ${ms}ms" + if (prev.isNotBlank()) " · 「$prev」" else ""
                                    statusError = false
                                } catch (error: Exception) { statusText = "推理实测失败：${error.message}"; statusError = true }
                                busy = false
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryPillButton(
                        text = "一键诊断与修复",
                        enabled = runtime.ready && !busy && baseUrl.isNotBlank(),
                        onClick = {
                            busy = true; statusText = null; diagnosticsReport = null
                            scope.launch {
                                try {
                                    val draft = draftProvider()
                                    val rep = app.conversations.diagnoseProvider(draft, apiKey.ifBlank { null }, resolvedPool(), models.firstOrNull())
                                    diagnosticsReport = rep
                                    rep.optJSONObject("balance")?.takeIf { it.optBoolean("ok") }?.let { b ->
                                        balancePreview = ProviderBalanceSnapshot(
                                            ok = true,
                                            display = b.optString("display"),
                                            source = b.optString("source"),
                                            unlimited = b.optBoolean("unlimited"),
                                        )
                                    }
                                    val remoteArr = rep.optJSONArray("models")
                                    if (remoteArr != null && remoteArr.length() > 0) {
                                        lastRemoteCatalog = buildList {
                                            for (i in 0 until remoteArr.length()) {
                                                val m = remoteArr.optString(i).trim()
                                                if (m.isNotEmpty()) add(m)
                                            }
                                        }
                                    }
                                } catch (error: Exception) {
                                    statusText = "诊断失败：${error.message}"
                                    statusError = true
                                }
                                busy = false
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    SecondaryPillButton(
                        text = "单模型协议矩阵",
                        enabled = runtime.ready && !busy && baseUrl.isNotBlank() && !customProtocolId.startsWith("plugin:"),
                        onClick = {
                            busy = true; statusText = null
                            scope.launch {
                                try {
                                    val draft = draftProvider()
                                    val probeModels = models.take(16).ifEmpty { lastRemoteCatalog.filterNot(::isNonChatNoiseModel).take(8) }
                                    val res = app.conversations.probeProviderMatrix(draft, apiKey.ifBlank { null }, resolvedPool(), probeModels)
                                    matrixProbeResult = res
                                } catch (error: Exception) {
                                    statusText = "协议矩阵探测失败：${error.message}"
                                    statusError = true
                                }
                                busy = false
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                }

                suggestedFixUrl?.let { (fixUrl, note) ->
                    Surface(
                        onClick = {
                            baseUrl = fixUrl
                            detectedSetup = null
                            suggestedFixUrl = null
                            statusError = false
                            statusText = "已自动切换地址为 $fixUrl"
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = D.shape(9.dp),
                        color = G.accentContainer,
                    ) {
                        Row(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(note, style = MaterialTheme.typography.labelSmall, color = G.onAccentContainer, modifier = Modifier.weight(1f))
                            Text("应用 →", style = MaterialTheme.typography.labelSmall, color = G.accent, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                diagnosticsReport?.let { rep ->
                    ProviderDiagnosticsResultCard(
                        report = rep,
                        onApplyFixes = { fixes ->
                            fixes.optString("suggestedBaseUrl").trim().takeIf { it.isNotEmpty() }?.let { baseUrl = it; detectedSetup = null }
                            fixes.optString("suggestedAuthMode").trim().takeIf { it.isNotEmpty() }?.let { authMode = ProviderAuthMode.of(it); authManuallySelected = true }
                            fixes.optString("learnedAnthropicAuth").trim().takeIf { it in setOf("bearer", "x-api-key") }?.let {
                                learnedAnthropicAuth = it
                                if (protocol == ProviderProtocol.ANTHROPIC_MESSAGES) authMode = ProviderAuthMode.of(it)
                            }
                            fixes.optJSONObject("discoveredEndpoints")?.let { eps ->
                                eps.optString("openai_chat").trim().takeIf { it.isNotEmpty() && protocol != ProviderProtocol.OPENAI_CHAT }?.let { chatUrl = it }
                                eps.optString("openai_responses").trim().takeIf { it.isNotEmpty() && protocol != ProviderProtocol.OPENAI_RESPONSES }?.let { responsesUrl = it }
                                eps.optString("anthropic_messages").trim().takeIf { it.isNotEmpty() && protocol != ProviderProtocol.ANTHROPIC_MESSAGES }?.let { anthropicUrl = it }
                                eps.optString("google_gemini").trim().takeIf { it.isNotEmpty() && protocol != ProviderProtocol.GOOGLE_GEMINI }?.let { geminiUrl = it }
                            }
                            if (fixes.optBoolean("insecureTls", false)) insecureTls = true
                            if (fixes.optBoolean("suggestNonStream", false)) requestOptions.streamMode = "non_stream"
                            statusError = false
                            statusText = "已应用诊断建议的自动修复项"
                        },
                        onDismiss = { diagnosticsReport = null },
                    )
                }

                if (!runtime.ready) {
                    Text("启动运行环境后可在线拉取模型与推理实测。", style = MaterialTheme.typography.bodySmall, color = G.inkSubtle)
                }
                if (busy) {
                    GaliaisProgressBar(thin = true)
                }
                (validationSummary ?: statusText)?.let {
                    val isError = validationSummary != null || statusError
                    Surface(
                        Modifier.fillMaxWidth(),
                        shape = D.shape(10.dp),
                        color = if (isError) G.dangerTint else G.successTint,
                    ) {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = if (isError) G.danger else G.success, modifier = Modifier.padding(10.dp))
                    }
                }
                    }
                }

                // 卡片 3：模型能力
                CrispCard(padding = PaddingValues(13.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("模型能力", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, color = G.ink)
                        Text(
                            "上下文窗口、输出上限、输入类型和推理强度会写入 OpenCode / Pi / OMP 的原生配置；留空则按模型名自动识别。",
                            style = MaterialTheme.typography.bodySmall,
                            color = G.inkMuted,
                        )
                        if (models.isEmpty()) {
                            Text("请先添加或拉取模型。", style = MaterialTheme.typography.bodySmall, color = G.inkSubtle)
                        } else {
                            LaunchedEffect(models.toList()) {
                                if (capabilityModel !in models) capabilityModel = models.first()
                            }
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                items(models.distinct(), key = { it }) { model ->
                                    SelectableChip(
                                        text = model,
                                        selected = model == capabilityModel,
                                        onClick = { capabilityModel = model },
                                    )
                                }
                            }
                            val inferred = remember(capabilityModel) { inferModelCapability(capabilityModel) }
                            val explicit = modelCapabilities[capabilityModel]
                            val shown = explicit ?: inferred
                            var contextText by remember(capabilityModel, explicit?.contextWindow) {
                                mutableStateOf(shown.contextWindow?.toString().orEmpty())
                            }
                            var maxOutputText by remember(capabilityModel, explicit?.maxOutputTokens) {
                                mutableStateOf(shown.maxOutputTokens?.toString().orEmpty())
                            }
                            var inputTypes by remember(capabilityModel, explicit?.inputTypes) {
                                mutableStateOf(shown.inputTypes)
                            }
                            var reasoningFlag by remember(capabilityModel, explicit?.supportsReasoning) {
                                mutableStateOf(shown.supportsReasoning)
                            }
                            fun commitCapability(
                                context: String,
                                output: String,
                                inputs: List<String>,
                                reasoning: Boolean?,
                            ) {
                                modelCapabilities[capabilityModel] = ModelCapability(
                                    contextWindow = context.toLongOrNull()?.takeIf { it > 0 },
                                    maxOutputTokens = output.toLongOrNull()?.takeIf { it > 0 },
                                    inputTypes = ModelCapability.normalizeInputTypes(inputs),
                                    supportsReasoning = reasoning,
                                )
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                GaliaisTextField(
                                    value = contextText,
                                    onValueChange = { raw ->
                                        contextText = raw.filter(Char::isDigit).take(10)
                                        commitCapability(contextText, maxOutputText, inputTypes, reasoningFlag)
                                    },
                                    label = { Text("上下文窗口 tokens") },
                                    placeholder = { Text("自动") },
                                    singleLine = true,
                                    shape = D.fieldShape,
                                    colors = galiaisTextFieldColors(),
                                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                                    modifier = Modifier.weight(1f),
                                )
                                GaliaisTextField(
                                    value = maxOutputText,
                                    onValueChange = { raw ->
                                        maxOutputText = raw.filter(Char::isDigit).take(10)
                                        commitCapability(contextText, maxOutputText, inputTypes, reasoningFlag)
                                    },
                                    label = { Text("最大输出 tokens") },
                                    placeholder = { Text("自动") },
                                    singleLine = true,
                                    shape = D.fieldShape,
                                    colors = galiaisTextFieldColors(),
                                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Text("输入类型", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                ModelCapability.INPUT_TYPES.forEach { kind ->
                                    val active = kind in inputTypes
                                    SelectableChip(
                                        text = kind,
                                        selected = active,
                                        onClick = {
                                            inputTypes = ModelCapability.normalizeInputTypes(
                                                if (active) inputTypes - kind else inputTypes + kind,
                                            )
                                            commitCapability(contextText, maxOutputText, inputTypes, reasoningFlag)
                                        },
                                    )
                                }
                            }
                            AgentOptionChips(
                                title = "推理支持",
                                options = listOf(null to "自动", "true" to "支持", "false" to "不支持"),
                                selected = reasoningFlag?.toString(),
                                onSelect = { value ->
                                    reasoningFlag = value?.toBooleanStrictOrNull()
                                    commitCapability(contextText, maxOutputText, inputTypes, reasoningFlag)
                                },
                            )
                            Text("可选推理强度", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                            val effortPool = remember(currentSettings.customReasoningEfforts) {
                                (REASONING_EFFORT_VALUES + currentSettings.customReasoningEfforts).distinct()
                            }
                            val selectedEfforts = modelEfforts[capabilityModel].orEmpty()
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                effortPool.forEach { effort ->
                                    val active = effort in selectedEfforts
                                    SelectableChip(
                                        text = effort,
                                        selected = active,
                                        onClick = {
                                            modelEfforts[capabilityModel] = if (active) {
                                                selectedEfforts - effort
                                            } else {
                                                selectedEfforts + effort
                                            }
                                        },
                                    )
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SecondaryPillButton("按模型名识别", onClick = {
                                    val next = inferModelCapability(capabilityModel)
                                    modelCapabilities[capabilityModel] = next
                                    modelEfforts.remove(capabilityModel)
                                })
                                SecondaryPillButton("恢复自动", onClick = {
                                    modelCapabilities.remove(capabilityModel)
                                    modelEfforts.remove(capabilityModel)
                                })
                            }
                        }
                    }
                }

                // 卡片 4：默认绑定 Agent
                CrispCard(padding = PaddingValues(13.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("设为默认服务商", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, color = G.ink)
                        AgentRouteBindingRow(
                            isCodex = setCodexDefault,
                            isClaude = setClaudeDefault,
                            isAgy = setAgyDefault,
                            onToggleCodex = { setCodexDefault = !setCodexDefault },
                            onToggleClaude = { setClaudeDefault = !setClaudeDefault },
                            onToggleAgy = { setAgyDefault = !setAgyDefault },
                        )
                    }
                }

                val mapCount = remember(modelMapText) { parseModelMap(modelMapText).size }
                ProviderAccordionCard(
                    title = "模型别名映射",
                    subtitle = "将请求模型名改写为上游模型（支持 *）",
                    badge = if (mapCount > 0) "已配 $mapCount 条" else null,
                    icon = GaliaisIcons.SwapHoriz,
                    initiallyOpen = modelMapText.isNotBlank(),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("每行「原模型 -> 目标模型」，支持 *。", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                        val firstModel = models.firstOrNull().orEmpty()
                        if (firstModel.isNotBlank()) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                TagPill("Claude 别名 → $firstModel", fg = G.claude, bg = G.claudeTint, onClick = {
                                    val snippet = "claude-opus-* -> $firstModel\nclaude-sonnet-* -> $firstModel\nclaude-haiku-* -> $firstModel"
                                    modelMapText = if (modelMapText.isBlank()) snippet else "$modelMapText\n$snippet"
                                })
                                TagPill("GPT/Codex 别名 → $firstModel", fg = G.codex, bg = G.codexTint, onClick = {
                                    val snippet = "gpt-* -> $firstModel"
                                    modelMapText = if (modelMapText.isBlank()) snippet else "$modelMapText\n$snippet"
                                })
                            }
                        }
                        GaliaisTextField(
                            value = modelMapText,
                            onValueChange = { modelMapText = it },
                            label = { Text("模型映射表（如 claude-sonnet-* -> deepseek-chat）") },
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                val modelProtoCount = remember(modelProtocolsText) { parseModelProtocols(modelProtocolsText).size }
                val extraEndpointCount = listOf(
                    if (protocol == ProviderProtocol.OPENAI_RESPONSES) "" else responsesUrl,
                    if (protocol == ProviderProtocol.OPENAI_CHAT) "" else chatUrl,
                    if (protocol == ProviderProtocol.ANTHROPIC_MESSAGES) "" else anthropicUrl,
                    if (protocol == ProviderProtocol.GOOGLE_GEMINI) "" else geminiUrl,
                ).count { it.isNotBlank() } + modelProtoCount
                ProviderAccordionCard(
                    title = "多协议直通端点与每模型协议",
                    subtitle = "独立协议地址 + 按模型固定协议路由（支持 * 通配符）",
                    badge = if (extraEndpointCount > 0) "已配 $extraEndpointCount 项" else null,
                    icon = GaliaisIcons.Link,
                    initiallyOpen = modelProtoCount > 0,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (protocol != ProviderProtocol.OPENAI_RESPONSES) {
                            GaliaisTextField(value = responsesUrl, onValueChange = { responsesUrl = it.trim() }, label = { Text("OpenAI Responses 地址") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
                        }
                        if (protocol != ProviderProtocol.OPENAI_CHAT) {
                            GaliaisTextField(value = chatUrl, onValueChange = { chatUrl = it.trim() }, label = { Text("OpenAI Chat 兼容地址") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
                        }
                        if (protocol != ProviderProtocol.ANTHROPIC_MESSAGES) {
                            GaliaisTextField(value = anthropicUrl, onValueChange = { anthropicUrl = it.trim() }, label = { Text("Anthropic Messages 地址") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
                        }
                        if (protocol != ProviderProtocol.GOOGLE_GEMINI) {
                            GaliaisTextField(value = geminiUrl, onValueChange = { geminiUrl = it.trim() }, label = { Text("Google Gemini 地址") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
                        }
                        Hairline()
                        Text("单模型协议路由（每行「模型或通配符 -> 协议ID」，也可点击上方「单模型协议矩阵」自动探测）", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            TagPill("claude-* -> anthropic", fg = G.claude, bg = G.claudeTint, onClick = {
                                val line = "claude-* -> anthropic_messages"
                                modelProtocolsText = if (modelProtocolsText.isBlank()) line else "$modelProtocolsText\n$line"
                            })
                            TagPill("gpt-5* -> responses", fg = G.codex, bg = G.codexTint, onClick = {
                                val line = "gpt-5* -> openai_responses"
                                modelProtocolsText = if (modelProtocolsText.isBlank()) line else "$modelProtocolsText\n$line"
                            })
                            TagPill("gemini-* -> gemini", fg = G.accent, bg = G.accentContainer, onClick = {
                                val line = "gemini-* -> google_gemini"
                                modelProtocolsText = if (modelProtocolsText.isBlank()) line else "$modelProtocolsText\n$line"
                            })
                        }
                        GaliaisTextField(
                            value = modelProtocolsText,
                            onValueChange = { modelProtocolsText = it },
                            label = { Text("每模型协议表（如 claude-* -> anthropic_messages）") },
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                if (!customProtocolId.startsWith("plugin:")) {
                    ProviderRequestOptionsEditor(requestOptions, initial?.requestOptions?.configured == true, !busy)
                }

                val hasAdvancedCustom = backupKeys.isNotEmpty() || headersText.isNotBlank() || queryText.isNotBlank() || extraBodyJson.isNotBlank() || billingKind.isNotBlank()
                val advBadgeCount = listOf(backupKeys.isNotEmpty(), billingKind.isNotBlank(), extraBodyJson.isNotBlank(), headersText.isNotBlank(), queryText.isNotBlank()).count { it }
                ProviderAccordionCard(
                    title = "多 Key 池与请求定制",
                    subtitle = "备用 Key、计费倍率、请求体与请求头",
                    badge = if (advBadgeCount > 0) "已配 $advBadgeCount 项" else null,
                    icon = GaliaisIcons.Gear,
                    initiallyOpen = hasAdvancedCustom,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (authMode != ProviderAuthMode.NONE) {
                            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("密钥池精细策略（主 + ${backupKeys.size} 备，异常自动切换）", style = MaterialTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.weight(1f))
                                    if (runtime.ready && backupKeys.isNotEmpty() && !busy) {
                                        CompactActionButton(text = "探测各 Key 模型", tonal = true, onClick = {
                                            busy = true; statusText = null
                                            scope.launch {
                                                try {
                                                    val res = app.conversations.probeProviderKeyModels(draftProvider(), apiKey.ifBlank { null }, resolvedPool())
                                                    val keysArr = res.optJSONArray("keys")
                                                    var bound = 0
                                                    if (keysArr != null) {
                                                        for (i in 0 until keysArr.length()) {
                                                            val kObj = keysArr.optJSONObject(i) ?: continue
                                                            val recArr = kObj.optJSONArray("recommendedModels")
                                                            if (kObj.optBoolean("isSubset", false) && recArr != null && recArr.length() > 0) {
                                                                val subset = buildList {
                                                                    for (j in 0 until recArr.length()) {
                                                                        recArr.optString(j).trim().takeIf { it.isNotEmpty() }?.let { add(it) }
                                                                    }
                                                                }
                                                                val cur = ensureKeyMetaIndex(i)
                                                                keyMetaList[i] = cur.copy(models = subset)
                                                                bound++
                                                            }
                                                        }
                                                    }
                                                    statusError = false
                                                    statusText = if (bound > 0) "已为 $bound 个分组 Key 自动绑定其专属模型子集" else "所有 Key 返回的模型一致（无需拆分绑定）"
                                                } catch (e: Exception) {
                                                    statusError = true
                                                    statusText = "探测多 Key 模型失败：${e.message}"
                                                }
                                                busy = false
                                            }
                                        })
                                    }
                                }
                                val primaryMasked = when {
                                    apiKey.isNotBlank() -> maskApiKey(apiKey)
                                    initial?.hasApiKey == true && !clearKey -> "已保存主密钥"
                                    else -> ""
                                }
                                if (primaryMasked.isNotEmpty()) {
                                    val meta0 = keyMetaList.getOrNull(0) ?: ProviderKeyMeta()
                                    ProviderKeyMetaItemEditor(
                                        index = 0,
                                        maskedKey = primaryMasked,
                                        meta = meta0,
                                        onChange = { updated -> ensureKeyMetaIndex(0); keyMetaList[0] = updated },
                                    )
                                }
                                backupKeys.forEachIndexed { idx, secret ->
                                    val metaIdx = idx + 1
                                    val meta = keyMetaList.getOrNull(metaIdx) ?: ProviderKeyMeta()
                                    ProviderKeyMetaItemEditor(
                                        index = metaIdx,
                                        maskedKey = maskApiKey(secret),
                                        meta = meta,
                                        onChange = { updated -> ensureKeyMetaIndex(metaIdx); keyMetaList[metaIdx] = updated },
                                        onRemove = {
                                            backupKeys.removeAt(idx)
                                            if (metaIdx < keyMetaList.size) keyMetaList.removeAt(metaIdx)
                                        },
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    GaliaisTextField(
                                        value = newBackupKey,
                                        onValueChange = { newBackupKey = it },
                                        label = { Text("新增备用 Key（支持多行粘贴）") },
                                        singleLine = false,
                                        maxLines = 2,
                                        visualTransformation = PasswordVisualTransformation(),
                                        shape = D.fieldShape,
                                        colors = galiaisTextFieldColors(),
                                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                                        modifier = Modifier.weight(1f),
                                    )
                                    SecondaryPillButton("加入", enabled = newBackupKey.isNotBlank(), onClick = ::addBackupKeyInput)
                                }
                            }
                            Hairline()
                        }
                        AgentOptionChips(
                            title = "计费类型（用于用量中心估算）",
                            options = listOf("" to "自动", "plan" to "订阅套餐", "payg" to "按量计费", "free" to "免费"),
                            selected = billingKind,
                            onSelect = { syncBillingDefaults(it ?: ""); priceRateEdited = true },
                        )
                        if (billingKind !in setOf("plan", "free")) {
                            GaliaisTextField(
                                value = priceRateText,
                                onValueChange = { priceRateText = it.trim(); priceRateEdited = true },
                                label = { Text("费用倍率（默认 1.0，中转折扣可填 0.5）") },
                                isError = priceRateError != null,
                                supportingText = if (priceRateError != null) { { Text(priceRateError, color = G.danger) } } else null,
                                singleLine = true,
                                shape = D.fieldShape,
                                colors = galiaisTextFieldColors(),
                                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Hairline()
                        GaliaisTextField(
                            value = extraBodyJson,
                            onValueChange = { extraBodyJson = it; extraBodyJsonEdited = true },
                            label = { Text("默认请求体 JSON（支持 !key 强制覆写与变量）") },
                            isError = extraBodyJsonError != null,
                            supportingText = {
                                Text(
                                    extraBodyJsonError ?: "普通键仅补缺，\"!键名\" 强制覆写；值支持 \${sessionId} / \${threadId} / \${subagentId} / \${model}",
                                    color = if (extraBodyJsonError != null) G.danger else G.inkMuted,
                                )
                            },
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text("一键客户端请求头模板（应对校验指纹的中转站）", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            PROVIDER_HEADER_TEMPLATES.forEach { tpl ->
                                TagPill(tpl.label, fg = G.accent, bg = G.accentContainer, onClick = {
                                    val merged = parsePairs(headersText, ':') + tpl.headers
                                    headersText = formatPairs(merged, ": ")
                                })
                            }
                        }
                        GaliaisTextField(
                            value = headersText,
                            onValueChange = { headersText = it },
                            label = { Text("自定义请求头（每行 Key: Value，支持 \${sessionId} 变量）") },
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        GaliaisTextField(
                            value = queryText,
                            onValueChange = { queryText = it },
                            label = { Text("查询参数（每行 key=value，如 api-version）") },
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                ProviderNetworkResilienceSection(
                    proxyUrl = proxyUrl,
                    onProxyUrlChange = { proxyUrl = it },
                    proxyError = proxyError,
                    forceHttp1 = forceHttp1,
                    onForceHttp1Change = { forceHttp1 = it },
                    insecureTls = insecureTls,
                    onInsecureTlsChange = { insecureTls = it },
                    timeoutSecText = timeoutSecText,
                    onTimeoutSecChange = { timeoutSecText = it },
                    maxImagesText = maxImagesText,
                    onMaxImagesChange = { maxImagesText = it },
                    customUserAgent = customUserAgent,
                    onCustomUserAgentChange = { customUserAgent = it },
                    passReplyHeadersText = passReplyHeadersText,
                    onPassReplyHeadersChange = { passReplyHeadersText = it },
                    anthropicAuthFallback = anthropicAuthFallback,
                    onAnthropicAuthFallbackChange = { anthropicAuthFallback = it },
                    learnedAnthropicAuth = learnedAnthropicAuth,
                    onClearLearnedAuth = { learnedAnthropicAuth = "" },
                )

                ProviderBalanceConfigSection(
                    mode = balanceMode,
                    onModeChange = { balanceMode = it },
                    url = balanceUrl,
                    onUrlChange = { balanceUrl = it },
                    urlError = balanceUrlError,
                    method = balanceMethod,
                    onMethodChange = { balanceMethod = it },
                    jsonPath = balanceJsonPath,
                    onJsonPathChange = { balanceJsonPath = it },
                    currency = balanceCurrency,
                    onCurrencyChange = { balanceCurrency = it },
                    runtimeReady = runtime.ready,
                    busy = busy,
                    balancePreview = balancePreview,
                    onQueryNow = {
                        busy = true
                        scope.launch {
                            try {
                                balancePreview = app.conversations.fetchProviderBalance(
                                    draftProvider(),
                                    apiKey.ifBlank { null },
                                    resolvedPool(),
                                    force = true,
                                )
                            } catch (e: Exception) {
                                balancePreview = ProviderBalanceSnapshot(ok = false, error = e.message ?: "查询失败")
                            }
                            busy = false
                        }
                    },
                )
            }

            Hairline()
            validationSummary?.let { errSummary ->
                Text(
                    errSummary.lineSequence().firstOrNull().orEmpty(),
                    style = MaterialTheme.typography.labelSmall,
                    color = G.danger,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SecondaryPillButton("取消", onClick = onDismiss, enabled = !busy)
                PrimaryPillButton(
                    text = "保存",
                    modifier = Modifier.weight(1f),
                    enabled = !busy,
                    onClick = save@{
                        saveAttempted = true
                        if (!formFullyValid) return@save
                        busy = true; statusText = null
                        scope.launch {
                            try {
                                val saved = preparedProvider()
                                app.conversations.saveProvider(saved, apiKey.ifBlank { null }, clearKey, resolvedPool())
                                if (setCodexDefault) app.settings.setCodexProvider(saved.id)
                                else if (currentSettings.codexProviderId == saved.id) app.settings.setCodexProvider(null)
                                if (setClaudeDefault) app.settings.setClaudeProvider(saved.id)
                                else if (currentSettings.claudeProviderId == saved.id) app.settings.setClaudeProvider(null)
                                if (setAgyDefault) app.settings.setAgentProvider("antigravity", saved.id)
                                else if (currentSettings.agentProviders["antigravity"] == saved.id) app.settings.setAgentProvider("antigravity", null)
                                onSaved(saved)
                            } catch (error: Exception) {
                                statusText = error.message
                                statusError = true
                            } finally {
                                busy = false
                            }
                        }
                    },
                )
            }
        }
    }

    if (showSmartPasteDialog) {
        SmartPasteInputDialog(
            onDismiss = { showSmartPasteDialog = false },
            onParsed = { draft ->
                applyParsedDraft(draft)
                showSmartPasteDialog = false
            },
        )
    }

    if (showOriginRewriteDialog) {
        OriginRewriteDialog(
            currentBaseUrl = baseUrl,
            onDismiss = { showOriginRewriteDialog = false },
            onApply = { newOrigin ->
                if (baseUrl.isNotBlank()) baseUrl = rewriteEndpointOrigin(baseUrl, newOrigin)
                if (chatUrl.isNotBlank()) chatUrl = rewriteEndpointOrigin(chatUrl, newOrigin)
                if (responsesUrl.isNotBlank()) responsesUrl = rewriteEndpointOrigin(responsesUrl, newOrigin)
                if (anthropicUrl.isNotBlank()) anthropicUrl = rewriteEndpointOrigin(anthropicUrl, newOrigin)
                if (geminiUrl.isNotBlank()) geminiUrl = rewriteEndpointOrigin(geminiUrl, newOrigin)
                detectedSetup = null
                showOriginRewriteDialog = false
                statusError = false
                statusText = "已批量将主机替换为 $newOrigin（保留各协议路径）"
            },
        )
    }

    matrixProbeResult?.let { matrix ->
        ProviderMatrixProbeDialog(
            result = matrix,
            onDismiss = { matrixProbeResult = null },
            onApplyRecommended = { recMap ->
                val merged = parseModelProtocols(modelProtocolsText) + recMap
                modelProtocolsText = formatPairs(merged, " -> ")
                matrixProbeResult = null
                statusError = false
                statusText = "已写入 ${recMap.size} 条单模型协议路由规则"
            },
        )
    }

    val activeModelPickerCatalog = fetchedModels ?: if (managingSelectedModels) (lastRemoteCatalog + models).distinct() else null
    activeModelPickerCatalog?.let { remote ->
        RemoteModelPickerDialog(
            remote = remote,
            existing = models.toSet(),
            onDismiss = {
                fetchedModels = null
                managingSelectedModels = false
            },
        ) { chosen ->
            val remoteSet = remote.map { it.trim() }.toHashSet()
            val manualKept = models.filterNot { it.trim() in remoteSet }
            models.clear()
            models.addAll((manualKept + chosen).distinct())
            fetchedModels = null
            managingSelectedModels = false
        }
    }
}

@Composable
internal fun RemoteModelPickerDialog(remote: List<String>, existing: Set<String>, onDismiss: () -> Unit, onConfirm: (List<String>) -> Unit) {
    val uniqueRemote = remember(remote) { remote.map { it.trim() }.filter { it.isNotEmpty() }.distinct() }
    val metadataById = remember(uniqueRemote) { uniqueRemote.associateWith { inferModelCatalogMetadata(it) } }
    val noiseCount = remember(metadataById) { metadataById.values.count { it.category == ModelCapabilityCategory.NON_CHAT } }
    var query by remember { mutableStateOf("") }
    var selectedOnly by remember { mutableStateOf(false) }
    var hideNoise by remember(noiseCount) { mutableStateOf(noiseCount > 0) }
    var capabilityFilter by remember { mutableStateOf("all") } // "all" | "reasoning" | "vision"
    val selected = remember(uniqueRemote) {
        mutableStateListOf<String>().apply {
            addAll(existing.map { it.trim() }.filter { it in uniqueRemote }.distinct())
        }
    }
    val filtered = remember(uniqueRemote, query, selectedOnly, hideNoise, capabilityFilter, selected.size) {
        val q = query.trim().lowercase()
        uniqueRemote.filter { id ->
            val meta = metadataById[id]
            if (selectedOnly && id !in selected) return@filter false
            if (hideNoise && meta?.category == ModelCapabilityCategory.NON_CHAT && id !in selected) return@filter false
            if (capabilityFilter == "reasoning" && meta?.supportsReasoning != true) return@filter false
            if (capabilityFilter == "vision" && meta?.supportsVision != true) return@filter false
            q.isEmpty() || id.lowercase().contains(q)
        }
    }
    val dynamicFamilies = remember(uniqueRemote) {
        inferRemoteModelFamilies(uniqueRemote.filterNot(::isNonChatNoiseModel)).ifEmpty { listOf("gpt", "claude", "gemini", "deepseek", "qwen") }
    }
    GaliaisSheetScaffold(
        title = "选择与管理模型",
        subtitle = buildString {
            append("已勾选 ${selected.size} / 共 ${uniqueRemote.size} 个模型")
            if (noiseCount > 0 && hideNoise) append("（已隐藏 $noiseCount 个非对话模型）")
        },
        onDismiss = onDismiss,
        scrollable = false,
        footer = {
            SecondaryPillButton("取消", onClick = onDismiss)
            PrimaryPillButton(
                text = "保存所选 (${selected.size})",
                modifier = Modifier.weight(1f),
                enabled = true,
                onClick = { onConfirm(selected.toList()) },
            )
        },
    ) {
        SearchBar(
            value = query,
            onValueChange = { query = it },
            placeholder = "按模型 ID 或系列搜索…",
        )
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            item(key = "selected-only", contentType = "chip") {
                SelectableChip(
                    text = "仅看已选 (${selected.size})",
                    selected = selectedOnly,
                    onClick = { selectedOnly = !selectedOnly },
                )
            }
            if (noiseCount > 0) {
                item(key = "hide-noise", contentType = "chip") {
                    SelectableChip(
                        text = if (hideNoise) "隐藏非对话 ($noiseCount)" else "含非对话 ($noiseCount)",
                        selected = hideNoise,
                        onClick = { hideNoise = !hideNoise },
                    )
                }
            }
            item(key = "cap-reasoning", contentType = "chip") {
                SelectableChip(
                    text = "推理",
                    selected = capabilityFilter == "reasoning",
                    onClick = { capabilityFilter = if (capabilityFilter == "reasoning") "all" else "reasoning" },
                )
            }
            item(key = "cap-vision", contentType = "chip") {
                SelectableChip(
                    text = "视觉",
                    selected = capabilityFilter == "vision",
                    onClick = { capabilityFilter = if (capabilityFilter == "vision") "all" else "vision" },
                )
            }
            items(dynamicFamilies, key = { "fam:$it" }, contentType = { "chip" }) { family ->
                SelectableChip(
                    text = family,
                    selected = query.equals(family, ignoreCase = true),
                    onClick = { query = if (query.equals(family, ignoreCase = true)) "" else family },
                )
            }
            item(key = "select-all", contentType = "action") {
                CompactActionButton(text = "全选筛选结果", tonal = true, onClick = {
                    val existingSelection = selected.toHashSet()
                    selected.addAll(filtered.filterNot(existingSelection::contains))
                })
            }
            if (selected.isNotEmpty()) {
                item(key = "clear-all", contentType = "action") {
                    CompactActionButton(text = "取消全选", onClick = { selected.clear() })
                }
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            items(filtered, key = { it }, contentType = { "model-row" }) { id ->
                val checked = id in selected
                val alreadyAdded = id in existing
                val meta = metadataById[id]
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(D.shape(9.dp))
                        .background(if (checked) G.accentContainer.copy(alpha = if (G.dark) 0.25f else 0.45f) else G.surfaceSubtle.copy(alpha = 0.35f))
                        .toggleable(checked, role = Role.Checkbox) { if (it) selected.add(id) else selected.remove(id) }
                        .padding(vertical = 8.dp, horizontal = 10.dp),
                ) {
                    GaliaisCheckbox(checked)
                    Text(
                        id,
                        fontFamily = Mono,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = if (checked) FontWeight.Medium else FontWeight.Normal,
                        color = G.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (meta != null) {
                        if (meta.contextLabel.isNotBlank()) {
                            TagPill(meta.contextLabel, fg = G.inkMuted, bg = G.surface)
                        }
                        if (meta.supportsReasoning) {
                            TagPill("推理", fg = G.accent, bg = G.accentContainer)
                        }
                        if (meta.supportsVision) {
                            TagPill("视觉", fg = G.codex, bg = G.codexTint)
                        }
                        if (meta.category == ModelCapabilityCategory.NON_CHAT) {
                            TagPill("非对话", fg = G.inkSubtle, bg = G.surface)
                        }
                    }
                    if (alreadyAdded) {
                        TagPill("已有", fg = G.inkSubtle, bg = G.surface)
                    }
                }
            }
        }
    }
}
