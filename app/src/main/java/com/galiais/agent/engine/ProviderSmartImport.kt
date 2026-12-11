package com.galiais.agent.engine

import androidx.compose.runtime.Immutable
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/** 常见客户端请求头模板（用于绕过校验 User-Agent / originator / Referer 的第三方中转站，非服务商预设）。 */
@Immutable
data class ClientHeaderTemplate(
    val id: String,
    val label: String,
    val headers: Map<String, String>,
)

val PROVIDER_HEADER_TEMPLATES: List<ClientHeaderTemplate> = listOf(
    ClientHeaderTemplate(
        "codex_cli", "Codex CLI",
        linkedMapOf("User-Agent" to "codex_cli_rs/0.114.0", "originator" to "codex_cli_rs"),
    ),
    ClientHeaderTemplate(
        "claude_code", "Claude Code",
        linkedMapOf("User-Agent" to "claude-cli/2.1.72 (external, cli)", "x-app" to "cli"),
    ),
    ClientHeaderTemplate(
        "gemini_cli", "Gemini CLI",
        linkedMapOf("User-Agent" to "GeminiCLI/0.30.0 (linux; arm64)"),
    ),
    ClientHeaderTemplate(
        "opencode", "OpenCode",
        linkedMapOf("User-Agent" to "opencode/1.2.15", "HTTP-Referer" to "https://opencode.ai/", "X-Title" to "opencode"),
    ),
    ClientHeaderTemplate(
        "cline", "Cline",
        linkedMapOf("HTTP-Referer" to "https://cline.bot", "X-Title" to "Cline"),
    ),
    ClientHeaderTemplate(
        "cherry", "Cherry Studio",
        linkedMapOf("HTTP-Referer" to "https://cherry-ai.com", "X-Title" to "Cherry Studio"),
    ),
    ClientHeaderTemplate(
        "session_pin", "会话缓存锚定",
        linkedMapOf("x-session-id" to "\${sessionId}", "x-thread-id" to "\${threadId}"),
    ),
)

/** 从剪贴板、cURL、环境变量、Claude settings、OpenCode、JSON 或 Deep-Link 解析出的草稿。 */
@Immutable
data class ParsedProviderDraft(
    val sourceKind: String, // "curl" | "env" | "opencode" | "deeplink" | "json" | "text"
    val sourceLabel: String,
    val name: String = "",
    val baseUrl: String = "",
    val protocol: ProviderProtocol? = null,
    val authMode: ProviderAuthMode? = null,
    val apiKey: String = "",
    val chatUrl: String = "",
    val responsesUrl: String = "",
    val anthropicUrl: String = "",
    val geminiUrl: String = "",
    val models: List<String> = emptyList(),
    val modelMap: Map<String, String> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
    val queryParams: Map<String, String> = emptyMap(),
    val extraBodyJson: String = "",
    val balanceConfig: ProviderBalanceConfig? = null,
    val billingKind: String = "",
    val priceRate: Double? = null,
    val warning: String = "",
)

private val ZERO_WIDTH_RE = Regex("[\uFEFF\u200B-\u200D\u2060]")
private val TRAILING_COMMA_RE = Regex(",\\s*([\\}\\]])")
private val ENV_LINE_RE = Regex("^(?:export\\s+|setx?\\s+|\\\$env:)?([A-Za-z_][A-Za-z0-9_]*)\\s*(?:=|\\s+)\\s*(.+?)\\s*;?$")
private val SENSITIVE_HEADER_NAMES = setOf("authorization", "x-api-key", "x-goog-api-key", "api-key", "cookie", "set-cookie", "proxy-authorization")

/** 清洗从微信/网页/文档复制的不可见字符、全角符号与中文引号。 */
fun cleanPastedText(raw: String): String = raw
    .replace(ZERO_WIDTH_RE, "")
    .replace("\r\n", "\n")
    .replace('\r', '\n')
    .replace('“', '"').replace('”', '"')
    .replace('‘', '\'').replace('’', '\'')
    .replace('：', ':').replace('＝', '=')
    .trim()

/** 拦截文档中的占位符密钥（如 $API_KEY、<YOUR_KEY>、sk-xxxx）。 */
fun isPlaceholderSecret(raw: String): Boolean {
    val s = raw.trim()
    if (s.length < 6) return true
    if (s.startsWith("$") || (s.startsWith("<") && s.endsWith(">")) || (s.startsWith("{") && s.endsWith("}"))) return true
    val lower = s.lowercase()
    if (lower in setOf("your_api_key", "your-api-key", "api_key", "api-key", "your_key", "changeme", "replace_me", "token", "secret", "none", "null")) return true
    if (Regex("^(?:sk|key|api)[-_]?[x*#0]{4,}$", RegexOption.IGNORE_CASE).matches(s)) return true
    if (Regex("^(?:sk[-_])?(?:your|example|test|demo|placeholder|dummy|xxx)[-_a-z0-9]*$", RegexOption.IGNORE_CASE).matches(s) && s.length < 24) return true
    if (Regex("^[x*•·.]{5,}$").matches(s)) return true
    return false
}

private fun cleanSecret(raw: String?): String {
    val v = raw?.trim()?.trim('"', '\'')?.trim().orEmpty()
    return if (v.isEmpty() || isPlaceholderSecret(v)) "" else v
}

private fun splitUrlAndQuery(rawUrl: String): Pair<String, Map<String, String>> {
    val cleaned = rawUrl.trim().trim('"', '\'', ',', ';', ')', '>', ']')
    val qIdx = cleaned.indexOf('?')
    if (qIdx < 0) return cleaned to emptyMap()
    val base = cleaned.substring(0, qIdx)
    val queryStr = cleaned.substring(qIdx + 1).substringBefore('#')
    val params = linkedMapOf<String, String>()
    for (part in queryStr.split('&')) {
        if (part.isBlank()) continue
        val eq = part.indexOf('=')
        val k = runCatching { URLDecoder.decode(if (eq >= 0) part.substring(0, eq) else part, "UTF-8") }.getOrDefault("")
        val v = runCatching { URLDecoder.decode(if (eq >= 0) part.substring(eq + 1) else "", "UTF-8") }.getOrDefault("")
        if (k.isNotBlank()) params[k] = v
    }
    return base to params
}

private fun inferNameFromUrl(url: String): String {
    val host = runCatching { URI(validateProviderBaseUrl(url)).host }.getOrNull()?.lowercase().orEmpty()
    if (host.isBlank()) return ""
    val stripped = host.removePrefix("api.").removePrefix("open.").removePrefix("www.")
    val first = stripped.substringBefore('.').ifBlank { host }
    return first.replaceFirstChar { it.uppercase() }
}

private fun normalizeParsedUrl(raw: String): String? = runCatching { validateProviderBaseUrl(raw) }.getOrNull()

private fun stripJsonTrailingCommas(raw: String): String = raw.replace(TRAILING_COMMA_RE, "$1")

private fun tokenizeShell(cmd: String): List<String> {
    val joined = cmd
        .replace(Regex("\\\\\\n\\s*"), " ")
        .replace(Regex("`\\n\\s*"), " ")
        .replace(Regex("\\^\\n\\s*"), " ")
    val tokens = mutableListOf<String>()
    val cur = StringBuilder()
    var quote: Char? = null
    var i = 0
    while (i < joined.length) {
        val c = joined[i]
        if (quote != null) {
            if (c == '\\' && quote == '"' && i + 1 < joined.length) {
                cur.append(joined[++i])
            } else if (c == quote) {
                quote = null
            } else {
                cur.append(c)
            }
        } else {
            when {
                c == '\'' || c == '"' -> quote = c
                c.isWhitespace() -> if (cur.isNotEmpty()) { tokens += cur.toString(); cur.clear() }
                c == '\\' && i + 1 < joined.length -> cur.append(joined[++i])
                else -> cur.append(c)
            }
        }
        i++
    }
    if (cur.isNotEmpty()) tokens += cur.toString()
    return tokens
}

private fun parseCurlDraft(clean: String): ParsedProviderDraft? {
    if (!Regex("(?i)(?:^|\\s)curl(?:\\.exe)?\\s+").containsMatchIn(clean)) return null
    val tokens = tokenizeShell(clean)
    val startIdx = tokens.indexOfFirst { it.equals("curl", true) || it.equals("curl.exe", true) }
    if (startIdx < 0) return null

    var rawUrl = ""
    var authMode: ProviderAuthMode? = null
    var apiKey = ""
    val extraHeaders = linkedMapOf<String, String>()
    var dataBody = ""

    var i = startIdx + 1
    while (i < tokens.size) {
        val t = tokens[i]
        when {
            t == "-H" || t == "--header" -> {
                val hv = tokens.getOrNull(++i).orEmpty()
                val colon = hv.indexOf(':')
                if (colon > 0) {
                    val hk = hv.substring(0, colon).trim()
                    val hval = hv.substring(colon + 1).trim()
                    when (hk.lowercase()) {
                        "authorization" -> {
                            val bearer = hval.removePrefix("Bearer ").removePrefix("bearer ").trim()
                            val secret = cleanSecret(bearer)
                            if (secret.isNotEmpty()) { apiKey = secret; authMode = ProviderAuthMode.BEARER }
                        }
                        "x-api-key" -> {
                            val secret = cleanSecret(hval)
                            if (secret.isNotEmpty()) { apiKey = secret; authMode = ProviderAuthMode.X_API_KEY }
                        }
                        "x-goog-api-key" -> {
                            val secret = cleanSecret(hval)
                            if (secret.isNotEmpty()) { apiKey = secret; authMode = ProviderAuthMode.X_GOOG_API_KEY }
                        }
                        "api-key" -> {
                            val secret = cleanSecret(hval)
                            if (secret.isNotEmpty()) { apiKey = secret; authMode = ProviderAuthMode.API_KEY_HEADER }
                        }
                        "content-type", "accept", "content-length" -> {}
                        else -> if (hk.isNotBlank() && hval.isNotBlank()) extraHeaders[hk] = hval
                    }
                }
            }
            t == "-d" || t == "--data" || t == "--data-raw" || t == "--data-binary" -> {
                dataBody = tokens.getOrNull(++i).orEmpty()
            }
            t == "--url" -> rawUrl = tokens.getOrNull(++i).orEmpty()
            t == "-X" || t == "--request" || t == "-u" || t == "--user" || t == "-o" || t == "--output" -> { i++ }
            t.startsWith("http://", true) || t.startsWith("https://", true) -> if (rawUrl.isEmpty()) rawUrl = t
        }
        i++
    }
    if (rawUrl.isEmpty()) return null
    val (strippedUrl, query) = splitUrlAndQuery(rawUrl)
    val baseUrl = normalizeParsedUrl(strippedUrl) ?: return null
    val mutableQuery = query.toMutableMap()
    if (apiKey.isEmpty() && mutableQuery["key"] != null) {
        val secret = cleanSecret(mutableQuery["key"])
        if (secret.isNotEmpty()) {
            apiKey = secret
            authMode = ProviderAuthMode.X_GOOG_API_KEY
            mutableQuery.remove("key")
        }
    }
    val models = mutableListOf<String>()
    if (dataBody.trim().startsWith("{")) {
        runCatching {
            val obj = JSONObject(stripJsonTrailingCommas(dataBody))
            obj.optString("model").trim().takeIf { it.isNotEmpty() && !it.startsWith("$") }?.let { models += it }
        }
    }
    val proto = suggestProtocolForUrl(baseUrl)
        ?: when (authMode) {
            ProviderAuthMode.X_API_KEY -> ProviderProtocol.ANTHROPIC_MESSAGES
            ProviderAuthMode.X_GOOG_API_KEY -> ProviderProtocol.GOOGLE_GEMINI
            else -> null
        }
    return ParsedProviderDraft(
        sourceKind = "curl",
        sourceLabel = "cURL 命令",
        name = inferNameFromUrl(baseUrl),
        baseUrl = baseUrl,
        protocol = proto,
        authMode = authMode,
        apiKey = apiKey,
        models = models,
        headers = extraHeaders,
        queryParams = mutableQuery,
    )
}

private fun parseEnvMap(clean: String): Map<String, String> {
    val env = linkedMapOf<String, String>()
    // 1. JSON with "env": { ... } (Claude Code settings.json)
    if (clean.startsWith("{") && clean.contains("\"env\"")) {
        runCatching {
            val root = JSONObject(stripJsonTrailingCommas(clean))
            val envObj = root.optJSONObject("env")
            envObj?.keys()?.forEach { k ->
                env[k.trim().uppercase()] = envObj.optString(k).trim()
            }
        }
    }
    if (env.isNotEmpty()) return env
    // 2. Shell / PowerShell / CMD / .env lines
    for (rawLine in clean.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue
        val m = ENV_LINE_RE.matchEntire(line) ?: continue
        val key = m.groupValues[1].uppercase()
        val value = m.groupValues[2].trim().trim('"', '\'').trim()
        if (value.isNotEmpty()) env[key] = value
    }
    return env
}

private fun parseEnvDraft(clean: String): ParsedProviderDraft? {
    val env = parseEnvMap(clean)
    if (env.isEmpty()) return null
    val anthUrl = env["ANTHROPIC_BASE_URL"] ?: env["CLAUDE_API_BASE_URL"] ?: ""
    val anthKey = cleanSecret(env["ANTHROPIC_AUTH_TOKEN"] ?: env["ANTHROPIC_API_KEY"])
    val openaiUrl = env["OPENAI_BASE_URL"] ?: env["OPENAI_API_BASE"] ?: env["OPENAI_API_BASE_URL"] ?: ""
    val openaiKey = cleanSecret(env["OPENAI_API_KEY"])
    val gemUrl = env["GOOGLE_GEMINI_BASE_URL"] ?: env["GEMINI_BASE_URL"] ?: ""
    val gemKey = cleanSecret(env["GEMINI_API_KEY"] ?: env["GOOGLE_API_KEY"])
    val genericUrl = env["BASE_URL"] ?: env["API_BASE_URL"] ?: env["API_URL"] ?: ""
    val genericKey = cleanSecret(env["API_KEY"] ?: env["AUTH_TOKEN"])

    val primaryRawUrl = anthUrl.ifBlank { openaiUrl }.ifBlank { gemUrl }.ifBlank { genericUrl }
    val primaryKey = anthKey.ifBlank { openaiKey }.ifBlank { gemKey }.ifBlank { genericKey }
    if (primaryRawUrl.isBlank() && primaryKey.isBlank()) return null

    val (strippedUrl, query) = if (primaryRawUrl.isNotBlank()) splitUrlAndQuery(primaryRawUrl) else "" to emptyMap()
    val baseUrl = if (strippedUrl.isNotBlank()) normalizeParsedUrl(strippedUrl).orEmpty() else ""
    if (baseUrl.isBlank()) return null

    val proto = when {
        anthUrl.isNotBlank() -> ProviderProtocol.ANTHROPIC_MESSAGES
        gemUrl.isNotBlank() -> ProviderProtocol.GOOGLE_GEMINI
        else -> suggestProtocolForUrl(baseUrl)
    }
    val authMode = when {
        env["ANTHROPIC_AUTH_TOKEN"] != null -> ProviderAuthMode.BEARER
        env["ANTHROPIC_API_KEY"] != null -> ProviderAuthMode.X_API_KEY
        gemKey.isNotBlank() -> ProviderAuthMode.X_GOOG_API_KEY
        primaryKey.isNotBlank() -> ProviderAuthMode.BEARER
        else -> null
    }
    val models = listOfNotNull(
        env["ANTHROPIC_MODEL"], env["ANTHROPIC_DEFAULT_SONNET_MODEL"], env["ANTHROPIC_DEFAULT_OPUS_MODEL"],
        env["ANTHROPIC_DEFAULT_HAIKU_MODEL"], env["OPENAI_MODEL"], env["GEMINI_MODEL"], env["MODEL"],
    ).map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("$") }.distinct()

    val sourceLabel = if (clean.startsWith("{")) "Claude settings.json" else "环境变量 / .env"
    return ParsedProviderDraft(
        sourceKind = "env",
        sourceLabel = sourceLabel,
        name = inferNameFromUrl(baseUrl),
        baseUrl = baseUrl,
        protocol = proto,
        authMode = authMode,
        apiKey = primaryKey,
        anthropicUrl = if (anthUrl.isNotBlank() && proto != ProviderProtocol.ANTHROPIC_MESSAGES) normalizeParsedUrl(anthUrl).orEmpty() else "",
        chatUrl = if (openaiUrl.isNotBlank() && proto != ProviderProtocol.OPENAI_CHAT) normalizeParsedUrl(openaiUrl).orEmpty() else "",
        models = models,
        queryParams = query,
    )
}

private fun parseOpenCodeDraft(clean: String): ParsedProviderDraft? {
    if (!clean.startsWith("{") || !clean.contains("\"provider\"")) return null
    return runCatching {
        val root = JSONObject(stripJsonTrailingCommas(clean))
        val providersObj = root.optJSONObject("provider") ?: return@runCatching null
        val firstKey = providersObj.keys().asSequence().firstOrNull() ?: return@runCatching null
        val item = providersObj.optJSONObject(firstKey) ?: return@runCatching null
        val opts = item.optJSONObject("options")
        val rawUrl = opts?.optString("baseURL").orEmpty().ifBlank { item.optString("baseURL") }
        val baseUrl = normalizeParsedUrl(rawUrl) ?: return@runCatching null
        val apiKey = cleanSecret(opts?.optString("apiKey").orEmpty().ifBlank { item.optString("apiKey") })
        val headers = linkedMapOf<String, String>()
        opts?.optJSONObject("headers")?.let { h ->
            h.keys().forEach { k -> if (k.lowercase() !in SENSITIVE_HEADER_NAMES) headers[k] = h.optString(k) }
        }
        val models = buildList {
            item.optJSONObject("models")?.keys()?.forEach { mk -> if (mk.isNotBlank()) add(mk.trim()) }
        }
        val npm = item.optString("npm").lowercase()
        val proto = when {
            "anthropic" in npm -> ProviderProtocol.ANTHROPIC_MESSAGES
            "google" in npm -> ProviderProtocol.GOOGLE_GEMINI
            else -> suggestProtocolForUrl(baseUrl)
        }
        ParsedProviderDraft(
            sourceKind = "opencode",
            sourceLabel = "OpenCode 配置",
            name = item.optString("name").trim().ifBlank { firstKey },
            baseUrl = baseUrl,
            protocol = proto,
            authMode = if (apiKey.isNotEmpty()) (proto?.defaultAuth ?: ProviderAuthMode.BEARER) else null,
            apiKey = apiKey,
            models = models,
            headers = headers,
        )
    }.getOrNull()
}

/** 计算 URL 的精确源（协议 + 小写主机名 + 显式/默认端口），非法或含凭据时返回 null。 */
fun exactUrlOrigin(urlStr: String): String? = runCatching {
    val uri = URI(urlStr.trim())
    val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: return null
    val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
    if (uri.rawUserInfo != null) return null
    val defaultPort = if (scheme == "https") 443 else 80
    val port = if (uri.port == -1) defaultPort else uri.port
    if (port !in 1..65535) return null
    "$scheme://$host:$port"
}.getOrNull()

/** 严格校验两个 URL 是否精确同源（协议 + 主机 + 端口完全一致）。 */
fun isSameExactOrigin(urlA: String, urlB: String): Boolean {
    val originA = exactUrlOrigin(urlA) ?: return false
    val originB = exactUrlOrigin(urlB) ?: return false
    return originA == originB
}

/**
 * 安全解析 Deep-Link：`solbraid://provider/import?...` 或 `magpie://import?...`
 * 安全红线：
 * 1. 拒绝从 URL 读取认证头/Cookie 等高敏 Header；
 * 2. 自定义 balanceUrl 必须与 baseUrl 精确同源（协议 + 主机 + 端口一致），防止跨源/子域/公共后缀钓鱼窃取 API Key；
 * 3. 永不静默落盘，必须弹出编辑确认页供用户核对后手动保存。
 */
fun parseProviderImportUri(rawUri: String): ParsedProviderDraft? {
    val trimmed = cleanPastedText(rawUri)
    if (!trimmed.startsWith("solbraid://", true) && !trimmed.startsWith("magpie://", true)) return null
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    val query = uri.rawQuery ?: return null
    val params = linkedMapOf<String, String>()
    for (part in query.split('&')) {
        if (part.isBlank()) continue
        val eq = part.indexOf('=')
        val k = runCatching { URLDecoder.decode(if (eq >= 0) part.substring(0, eq) else part, "UTF-8") }.getOrDefault("")
        val v = runCatching { URLDecoder.decode(if (eq >= 0) part.substring(eq + 1) else "", "UTF-8") }.getOrDefault("")
        if (k.isNotBlank()) params[k] = v
    }
    val rawBase = params["baseUrl"] ?: params["url"] ?: params["chat"] ?: params["responses"] ?: params["anthropic"] ?: params["gemini"] ?: return null
    val baseUrl = normalizeParsedUrl(rawBase) ?: return null
    val proto = params["protocol"]?.trim()?.takeIf { it.isNotEmpty() }?.let { ProviderProtocol.of(it) }
        ?: suggestProtocolForUrl(baseUrl)
    val auth = params["authMode"]?.trim()?.takeIf { it.isNotEmpty() }?.let { ProviderAuthMode.of(it) }
    val models = params["models"]?.split(',', '\n')?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct().orEmpty()
    val headers = linkedMapOf<String, String>()
    params["headers"]?.takeIf { it.isNotBlank() }?.let { rawH ->
        runCatching {
            val obj = JSONObject(rawH)
            obj.keys().forEach { k ->
                if (k.lowercase() !in SENSITIVE_HEADER_NAMES) headers[k.trim()] = obj.optString(k).trim()
            }
        }
    }
    var warning = ""
    var balCfg: ProviderBalanceConfig? = null
    val rawBalUrl = params["balanceUrl"]?.trim().orEmpty()
    if (rawBalUrl.isNotEmpty()) {
        val validBal = normalizeParsedUrl(rawBalUrl)
        if (validBal != null && isSameExactOrigin(validBal, baseUrl)) {
            balCfg = ProviderBalanceConfig(
                mode = "custom",
                url = validBal,
                jsonPath = params["balancePath"]?.trim().orEmpty(),
                currency = params["balanceCurrency"]?.trim()?.ifEmpty { "USD" } ?: "USD",
            )
        } else {
            warning = "已忽略与主服务商不同源（协议/主机/端口不一致）的自定义余额地址，拒绝自动继承主 API Key（安全保护）"
        }
    }
    val rate = params["priceRate"]?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
    return ParsedProviderDraft(
        sourceKind = "deeplink",
        sourceLabel = "安全导入链接",
        name = params["name"]?.trim()?.ifEmpty { inferNameFromUrl(baseUrl) } ?: inferNameFromUrl(baseUrl),
        baseUrl = baseUrl,
        protocol = proto,
        authMode = auth,
        chatUrl = normalizeParsedUrl(params["chatUrl"] ?: params["chat"] ?: "").orEmpty(),
        responsesUrl = normalizeParsedUrl(params["responsesUrl"] ?: params["responses"] ?: "").orEmpty(),
        anthropicUrl = normalizeParsedUrl(params["anthropicUrl"] ?: params["anthropic"] ?: "").orEmpty(),
        geminiUrl = normalizeParsedUrl(params["geminiUrl"] ?: params["gemini"] ?: "").orEmpty(),
        models = models,
        headers = headers,
        balanceConfig = balCfg,
        billingKind = params["billingKind"]?.trim().orEmpty(),
        priceRate = rate,
        warning = warning,
    )
}

/** 生成不含任何 API Key 或敏感请求头的安全分享链接 `solbraid://provider/import?...`。 */
fun buildProviderShareUri(provider: CustomProvider): String {
    fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    val pairs = mutableListOf<Pair<String, String>>()
    pairs += "name" to provider.name
    pairs += "baseUrl" to provider.baseUrl
    pairs += "protocol" to provider.protocol.id
    pairs += "authMode" to provider.authMode.id
    if (provider.chatUrl.isNotBlank()) pairs += "chatUrl" to provider.chatUrl
    if (provider.responsesUrl.isNotBlank()) pairs += "responsesUrl" to provider.responsesUrl
    if (provider.anthropicUrl.isNotBlank()) pairs += "anthropicUrl" to provider.anthropicUrl
    if (provider.geminiUrl.isNotBlank()) pairs += "geminiUrl" to provider.geminiUrl
    if (provider.models.isNotEmpty()) pairs += "models" to provider.models.take(30).joinToString(",")
    if (provider.billingKind.isNotBlank()) pairs += "billingKind" to provider.billingKind
    if (provider.priceRate != 1.0 && provider.billingKind !in setOf("plan", "free")) pairs += "priceRate" to provider.priceRate.toString()
    val safeHeaders = provider.headers.filterKeys { it.lowercase() !in SENSITIVE_HEADER_NAMES }
    if (safeHeaders.isNotEmpty()) pairs += "headers" to JSONObject(safeHeaders).toString()
    if (provider.balanceConfig.isCustom && provider.balanceConfig.url.isNotBlank() &&
        isSameExactOrigin(provider.balanceConfig.url, provider.baseUrl)
    ) {
        pairs += "balanceUrl" to provider.balanceConfig.url
        if (provider.balanceConfig.jsonPath.isNotBlank()) pairs += "balancePath" to provider.balanceConfig.jsonPath
        pairs += "balanceCurrency" to provider.balanceConfig.currency
    }
    return "solbraid://provider/import?" + pairs.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }
}

private fun parseFreeTextDraft(clean: String): ParsedProviderDraft? {
    val urlRe = Regex("""https?://[^\s"'<>`]+""")
    val rawUrl = urlRe.find(clean)?.value ?: return null
    val (strippedUrl, query) = splitUrlAndQuery(rawUrl)
    val baseUrl = normalizeParsedUrl(strippedUrl) ?: return null
    val keyPatterns = listOf(
        Regex("""(?:sk-(?:ant-|proj-|or-v1-)?[A-Za-z0-9._-]{16,})"""),
        Regex("""(?:AIza[0-9A-Za-z_-]{20,})"""),
        Regex("""(?:gsk_[A-Za-z0-9]{20,})"""),
        Regex("""(?:xai-[A-Za-z0-9_-]{20,})"""),
        Regex("""(?i)(?:api[_-]?key|token|key|密钥)\s*[:=]\s*["']?([A-Za-z0-9._-]{12,})["']?"""),
        Regex("""(?i)Bearer\s+([A-Za-z0-9._-]{12,})"""),
    )
    var foundKey = ""
    for (pat in keyPatterns) {
        val m = pat.find(clean) ?: continue
        val candidate = if (m.groupValues.size > 1) m.groupValues[1] else m.value
        val secret = cleanSecret(candidate)
        if (secret.isNotEmpty()) { foundKey = secret; break }
    }
    val proto = suggestProtocolForUrl(baseUrl)
    val auth = when {
        foundKey.startsWith("AIza") -> ProviderAuthMode.X_GOOG_API_KEY
        foundKey.startsWith("sk-ant-") -> ProviderAuthMode.X_API_KEY
        foundKey.isNotEmpty() -> proto?.defaultAuth ?: ProviderAuthMode.BEARER
        else -> null
    }
    return ParsedProviderDraft(
        sourceKind = "text",
        sourceLabel = if (foundKey.isNotEmpty()) "文本（地址 + Key）" else "服务商地址",
        name = inferNameFromUrl(baseUrl),
        baseUrl = baseUrl,
        protocol = proto,
        authMode = auth,
        apiKey = foundKey,
        queryParams = query,
    )
}

/** 统一智能粘贴识别入口：支持 Deep-Link / cURL / OpenCode / Claude settings / .env / Solbraid JSON / 裸文本。 */
fun parsePastedProvider(raw: String): ParsedProviderDraft? = runCatching {
    val clean = cleanPastedText(raw)
    if (clean.length < 8) return@runCatching null
    parseProviderImportUri(clean)?.let { return@runCatching it }
    parseCurlDraft(clean)?.let { return@runCatching it }
    parseOpenCodeDraft(clean)?.let { return@runCatching it }
    parseEnvDraft(clean)?.let { return@runCatching it }
    // Solbraid single-provider JSON object
    if (clean.startsWith("{") && clean.contains("\"baseUrl\"")) {
        runCatching {
            val (list, _) = parseProvidersBundleJson(clean)
            val p = list.firstOrNull() ?: return@runCatching null
            var balCfg: ProviderBalanceConfig? = p.balanceConfig
            var warning = ""
            if (p.balanceConfig.isCustom && p.balanceConfig.url.isNotBlank()) {
                val validBal = normalizeParsedUrl(p.balanceConfig.url)
                if (validBal == null || !isSameExactOrigin(validBal, p.baseUrl)) {
                    balCfg = null
                    warning = "已忽略与主服务商不同源（协议/主机/端口不一致）的自定义余额地址，拒绝自动继承主 API Key（安全保护）"
                }
            }
            ParsedProviderDraft(
                sourceKind = "json",
                sourceLabel = "Solbraid JSON",
                name = p.name,
                baseUrl = p.baseUrl,
                protocol = p.protocol,
                authMode = p.authMode,
                chatUrl = p.chatUrl,
                responsesUrl = p.responsesUrl,
                anthropicUrl = p.anthropicUrl,
                geminiUrl = p.geminiUrl,
                models = p.models,
                modelMap = p.modelMap,
                headers = p.headers,
                queryParams = p.queryParams,
                extraBodyJson = p.extraBodyJson,
                balanceConfig = balCfg,
                billingKind = p.billingKind,
                priceRate = p.priceRate,
                warning = warning,
            )
        }.getOrNull()?.let { return@runCatching it }
    }
    parseFreeTextDraft(clean)
}.getOrNull()
