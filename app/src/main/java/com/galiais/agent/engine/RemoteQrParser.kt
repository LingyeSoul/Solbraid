package com.galiais.agent.engine

import androidx.compose.runtime.Immutable

import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest

/**
 * 桌面端扫码 / 链接解析结果（手机 -> 电脑桌面端）。
 */
@Immutable
sealed class ParsedRemoteQr {
    data class UpsertEndpoint(
        val label: String,
        val endpoint: RemoteEndpointConfig,
    ) : ParsedRemoteQr()

    @Immutable
    data class OpenWeb(
        val engine: String,
        val label: String,
        val webUrl: String,
        val detail: String,
    ) : ParsedRemoteQr()

    @Immutable
    data class PcAgentHint(
        val label: String,
        val detail: String,
        val raw: String,
    ) : ParsedRemoteQr()
}

/**
 * 纯 Kotlin 桌面端二维码 / URL / 配对信息解析器（与 runtime/remote-desktop-discovery.mjs 规则完全一致）。
 * 支持离线即时解析与单元测试，无需往返 Node 运行时。
 */
object RemoteQrParser {
    private val claudeCodePathRegex = Regex("""/code/((?:cse|session)_[A-Za-z0-9_-]+)/?""")
    private val claudeQuerySessionRegex = Regex("""(?:cse|session)_[A-Za-z0-9_-]+""")
    private val bareClaudeSessionRegex = Regex("""^((?:cse|session)_[A-Za-z0-9_-]{8,})$""")
    private val fragmentTokenRegex = Regex("""token=([^&]+)""")

    fun computeDesktopHostShortFingerprint(pubKey: String): String {
        val trimmed = pubKey.trim()
        require(trimmed.isNotEmpty()) { "公钥内容为空" }
        val digest = MessageDigest.getInstance("SHA-256").digest(trimmed.toByteArray(Charsets.UTF_8))
        val hex = digest.take(8).joinToString("") { "%02x".format(it) }
        return hex.chunked(4).joinToString("-")
    }

    fun officialWebService(raw: String): String? {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", true) || uri.rawUserInfo != null || uri.port !in setOf(-1, 443)) return null
        val host = uri.host?.lowercase() ?: return null
        if (!uri.rawAuthority.equals(host, true) && !uri.rawAuthority.equals("$host:443", true)) return null
        val path = uri.rawPath.orEmpty()
        if (!Regex("""(?:/[A-Za-z0-9._~-]*)*""").matches(path) || path.split('/').any { it == "." || it == ".." }) return null
        return when {
            host == "claude.ai" && (path == "/code" || path.startsWith("/code/")) -> "claude"
            host in setOf("chatgpt.com", "www.chatgpt.com") && (path == "/codex" || path.startsWith("/codex/")) -> "codex"
            host == "antigravity.google.com" && path in setOf("", "/", "/pair", "/pair/") -> "antigravity"
            else -> null
        }
    }

    fun parse(rawInput: String): ParsedRemoteQr {
        val raw = rawInput.trim()
        require(raw.isNotEmpty()) { "二维码内容为空" }

        // 1. JSON 格式（Solbraid 远端端点 / DesktopHost / PC Agent）
        if (raw.startsWith("{") && raw.endsWith("}")) {
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            if (obj != null) {
                val transport = obj.optString("transport").trim()
                if (transport in setOf("usb", "lan", "ssh", "relay") &&
                    obj.optString("token").isNotBlank() &&
                    obj.optString("kind").isBlank()
                ) {
                    return ParsedRemoteQr.PcAgentHint(
                        label = "Solbraid 电脑操控配对码",
                        detail = "识别到 Solbraid 电脑操控（PC Agent）配对信息，请前往「设置 → 电脑操控」导入。",
                        raw = raw,
                    )
                }
                val kindId = obj.optString("kind").trim().ifBlank { inferKindFromJson(obj) }
                val kind = RemoteEndpointKind.of(kindId)
                if (kind != null) {
                    val pubKey = obj.optString("desktopHostPubKey").ifBlank {
                        obj.optString("pubKey").ifBlank { obj.optString("publicKey") }
                    }.trim()
                    val fp = if (pubKey.isNotBlank()) computeDesktopHostShortFingerprint(pubKey) else ""
                    val token = obj.optString("bearerToken").ifBlank { obj.optString("token") }.trim()
                    val name = obj.optString("name").ifBlank {
                        obj.optString("title").ifBlank {
                            obj.optString("sshHost").ifBlank {
                                obj.optString("url").ifBlank { kind.label }
                            }
                        }
                    }.trim().take(80)
                    return ParsedRemoteQr.UpsertEndpoint(
                        label = name,
                        endpoint = RemoteEndpointConfig(
                            engine = kind.engine,
                            kind = kind,
                            name = name,
                            url = obj.optString("url").trim(),
                            socketPath = obj.optString("socketPath").trim(),
                            sshHost = obj.optString("sshHost").ifBlank { obj.optString("host") }.trim(),
                            sshUser = obj.optString("sshUser").ifBlank { obj.optString("user") }.trim(),
                            sshPort = obj.optInt("sshPort", obj.optInt("port", 22)).takeIf { it in 1..65535 } ?: 22,
                            remoteCwd = obj.optString("remoteCwd").ifBlank { obj.optString("cwd") }.trim(),
                            remoteBinary = obj.optString("remoteBinary").trim(),
                            sessionId = obj.optString("sessionId").trim(),
                            bearerToken = token,
                            accountAuth = obj.optBoolean("accountAuth", token.isBlank() && kind == RemoteEndpointKind.CLAUDE_CCR),
                            desktopHostPubKey = pubKey,
                            desktopHostFingerprint = fp,
                            localOnlyGuard = obj.optBoolean("localOnlyGuard", true),
                        ),
                    )
                }
            }
        }

        // 2. PEM 公钥（Antigravity DesktopHost）
        if (raw.contains("BEGIN PUBLIC KEY")) {
            val fp = computeDesktopHostShortFingerprint(raw)
            return ParsedRemoteQr.UpsertEndpoint(
                label = "Antigravity DesktopHost ($fp)",
                endpoint = RemoteEndpointConfig(
                    engine = "antigravity",
                    kind = RemoteEndpointKind.ANTIGRAVITY_DESKTOP_HOST,
                    name = "DesktopHost ${fp.take(9)}",
                    desktopHostPubKey = raw,
                    desktopHostFingerprint = fp,
                    localOnlyGuard = true,
                ),
            )
        }

        // 3. Claude Code Remote Control URL 或 cse_* / session_* ID
        val service = officialWebService(raw)
        val claudeSid = if (service == "claude") {
            val uri = URI(raw)
            val query = parseQueryParams(uri.rawQuery)
            claudeCodePathRegex.matchEntire(uri.rawPath)?.groupValues?.getOrNull(1)
                ?: (query["session"] ?: query["session_id"])?.takeIf { claudeQuerySessionRegex.matches(it) }
        } else bareClaudeSessionRegex.matchEntire(raw)?.groupValues?.getOrNull(1)
        if (!claudeSid.isNullOrBlank()) {
            return ParsedRemoteQr.UpsertEndpoint(
                label = "Claude 桌面会话 (${claudeSid.take(14)})",
                endpoint = RemoteEndpointConfig(
                    engine = "claude",
                    kind = RemoteEndpointKind.CLAUDE_CCR,
                    name = "Claude 桌面 · ${claudeSid.takeLast(6)}",
                    url = "https://api.anthropic.com",
                    sessionId = claudeSid,
                    accountAuth = true,
                    webUrl = "https://claude.ai/code/$claudeSid",
                    localOnlyGuard = true,
                ),
            )
        }

        // 4. Codex WebSocket URL (ws:// | wss://，支持 ?token= / #token=)
        if (raw.startsWith("ws://", ignoreCase = true) || raw.startsWith("wss://", ignoreCase = true)) {
            val uri = URI(raw)
            val queryParams = parseQueryParams(uri.rawQuery)
            val qToken = queryParams["token"] ?: queryParams["auth"] ?: ""
            val fragToken = uri.rawFragment?.let { fragmentTokenRegex.find(it)?.groupValues?.getOrNull(1) }
                ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
                ?: ""
            val bearerToken = qToken.ifBlank { fragToken }.trim()
            val filteredQuery = queryParams.filterKeys { it != "token" && it != "auth" }
                .entries.joinToString("&") { "${it.key}=${it.value}" }.ifBlank { null }
            val cleanUri = URI(uri.scheme, uri.userInfo, uri.host, uri.port, uri.path, filteredQuery, if (fragToken.isNotBlank()) null else uri.fragment)
            val cleanUrl = cleanUri.toString().trimEnd('/')
            val hostLabel = buildString {
                append(uri.host ?: cleanUrl)
                if (uri.port > 0) append(":${uri.port}")
            }
            return ParsedRemoteQr.UpsertEndpoint(
                label = "Codex 桌面 ($hostLabel)",
                endpoint = RemoteEndpointConfig(
                    engine = "codex",
                    kind = RemoteEndpointKind.CODEX_WS,
                    name = "Codex 桌面 · $hostLabel",
                    url = cleanUrl,
                    bearerToken = bearerToken,
                    localOnlyGuard = true,
                ),
            )
        }

        // 5. SSH URI (ssh://user@host:port/path?engine=codex|claude|antigravity)
        if (raw.startsWith("ssh://", ignoreCase = true)) {
            val uri = URI(raw)
            val host = uri.host?.trim().orEmpty()
            require(host.isNotEmpty()) { "SSH 链接缺少主机地址" }
            val queryParams = parseQueryParams(uri.rawQuery)
            val eng = queryParams["engine"]?.lowercase()?.takeIf { it in setOf("codex", "claude", "antigravity") } ?: "codex"
            val kind = when (eng) {
                "claude" -> RemoteEndpointKind.CLAUDE_SSH
                "antigravity" -> RemoteEndpointKind.ANTIGRAVITY_SSH
                else -> RemoteEndpointKind.CODEX_SSH
            }
            val user = uri.userInfo?.substringBefore(':')?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }.orEmpty()
            val port = uri.port.takeIf { it in 1..65535 } ?: 22
            val cwd = uri.path?.trim()?.takeIf { it.isNotBlank() && it != "/" }.orEmpty()
            val prefix = when (eng) {
                "claude" -> "Claude"
                "antigravity" -> "Antigravity"
                else -> "Codex"
            }
            return ParsedRemoteQr.UpsertEndpoint(
                label = "$prefix SSH ($host)",
                endpoint = RemoteEndpointConfig(
                    engine = eng,
                    kind = kind,
                    name = "$prefix · $host",
                    sshHost = host,
                    sshUser = user,
                    sshPort = port,
                    remoteCwd = cwd,
                    localOnlyGuard = true,
                ),
            )
        }

        // 6. Antigravity Remote Control / DesktopHost URL
        if (service == "antigravity" || raw.substringBefore("?").equals("antigravity://pair", true)) {
            val uri = runCatching { URI(raw) }.getOrNull()
            val queryParams = parseQueryParams(uri?.rawQuery)
            val pubKey = (queryParams["pubkey"] ?: queryParams["public_key"] ?: "").trim()
            val inst = (queryParams["instance"] ?: queryParams["name"] ?: "").trim()
            val name = if (inst.isNotBlank()) "Antigravity · $inst" else "Antigravity 桌面端"
            if (pubKey.isNotBlank()) {
                val fp = computeDesktopHostShortFingerprint(pubKey)
                return ParsedRemoteQr.UpsertEndpoint(
                    label = "$name ($fp)",
                    endpoint = RemoteEndpointConfig(
                        engine = "antigravity",
                        kind = RemoteEndpointKind.ANTIGRAVITY_DESKTOP_HOST,
                        name = name,
                        desktopHostPubKey = pubKey,
                        desktopHostFingerprint = fp,
                        webUrl = if (service == "antigravity") raw else "https://antigravity.google.com",
                        localOnlyGuard = true,
                    ),
                )
            }
            return ParsedRemoteQr.OpenWeb(
                engine = "antigravity",
                label = name,
                webUrl = if (service == "antigravity") raw else "https://antigravity.google.com",
                detail = "已识别 Antigravity 远控链接，可直接在浏览器中以同 Google 账号打开并控制电脑端。",
            )
        }

        // 7. ChatGPT Codex 远控链接
        if (service == "codex") {
            return ParsedRemoteQr.OpenWeb(
                engine = "codex",
                label = "ChatGPT Codex 远控",
                webUrl = raw,
                detail = "已识别 ChatGPT Codex 远控链接，可在浏览器中打开；若需在 Solbraid 对话中直连，请在电脑运行 codex app-server --listen ws://0.0.0.0:4500 或使用 SSH。",
            )
        }

        // 8. 通用 claude.ai/code 链接
        if (service == "claude") {
            return ParsedRemoteQr.OpenWeb(
                engine = "claude",
                label = "Claude Code 远控页",
                webUrl = raw,
                detail = "已识别 claude.ai/code 链接（未包含具体 session ID），可直接打开或点「刷新同账号桌面」自动发现会话。",
            )
        }

        throw IllegalArgumentException("未能识别该二维码格式（支持 Claude 远控链接、Codex ws(s)://、SSH URI、Antigravity 链接/公钥及 JSON 配置）")
    }

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        return rawQuery.split('&').mapNotNull { part ->
            val eq = part.indexOf('=')
            if (eq <= 0) return@mapNotNull null
            val k = runCatching { URLDecoder.decode(part.substring(0, eq), "UTF-8") }.getOrDefault(part.substring(0, eq))
            val v = runCatching { URLDecoder.decode(part.substring(eq + 1), "UTF-8") }.getOrDefault(part.substring(eq + 1))
            k to v
        }.toMap()
    }

    private fun inferKindFromJson(obj: JSONObject): String {
        val eng = obj.optString("engine").trim().lowercase()
        if (obj.optString("desktopHostPubKey").isNotBlank() ||
            obj.optString("pubKey").isNotBlank() ||
            obj.optString("publicKey").isNotBlank()
        ) return RemoteEndpointKind.ANTIGRAVITY_DESKTOP_HOST.id
        val sid = obj.optString("sessionId").trim()
        if (sid.startsWith("cse_", ignoreCase = true) || sid.startsWith("session_", ignoreCase = true)) {
            return RemoteEndpointKind.CLAUDE_CCR.id
        }
        val url = obj.optString("url").trim()
        if (url.startsWith("ws://", ignoreCase = true) || url.startsWith("wss://", ignoreCase = true)) {
            return RemoteEndpointKind.CODEX_WS.id
        }
        if (obj.optString("socketPath").isNotBlank()) return RemoteEndpointKind.CODEX_DAEMON.id
        if (obj.optString("sshHost").isNotBlank() || obj.optString("host").isNotBlank()) {
            return when (eng) {
                "claude" -> RemoteEndpointKind.CLAUDE_SSH.id
                "antigravity" -> RemoteEndpointKind.ANTIGRAVITY_SSH.id
                else -> RemoteEndpointKind.CODEX_SSH.id
            }
        }
        return ""
    }
}
