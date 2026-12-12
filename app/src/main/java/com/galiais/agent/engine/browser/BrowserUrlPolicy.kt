package com.galiais.agent.engine.browser

import java.net.InetAddress
import java.net.URI

/** Result of validating one browser navigation target. */
data class BrowserUrlPolicyResult(
    val allowed: Boolean,
    val normalizedUrl: String = "",
    val error: String = "",
    val tunnelPort: Int = 0,
    val loopback: Boolean = false,
    val privateHost: Boolean = false,
)

/**
 * Pure URL policy for the in-app browser.
 *
 * External cleartext HTTP is rejected because the app's network security config only
 * permits cleartext to loopback. Loopback targets are allowed and are expected to be
 * rewritten through the existing port tunnel before loading.
 */
object BrowserUrlPolicy {
    private val cleartextError =
        "Android 网络安全配置只允许 localhost 使用明文 HTTP；外部站点请使用 HTTPS，或通过 web_fetch 读取"
    private val privateHostError =
        "该地址属于私有网络（本机、局域网、链路本地或保留地址），默认禁止访问；如确需访问请在浏览器设置中开启「允许私有网络」"
    private val credentialsError = "浏览器地址不能包含用户名或密码"
    private val schemeError = "浏览器只允许 http(s) 地址"

    fun evaluate(raw: String, allowPrivateHosts: Boolean): BrowserUrlPolicyResult {
        val input = raw.trim()
        if (input.isEmpty()) {
            return BrowserUrlPolicyResult(false, error = "浏览器地址为空")
        }
        if (input.equals("about:blank", ignoreCase = true)) {
            return BrowserUrlPolicyResult(true, normalizedUrl = "about:blank")
        }
        val candidate = if (hasScheme(input)) input else guessScheme(input)
        val uri = try {
            URI(candidate)
        } catch (error: Exception) {
            return BrowserUrlPolicyResult(false, error = "浏览器地址格式无效：${error.message ?: candidate}")
        }
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme != "http" && scheme != "https") {
            return BrowserUrlPolicyResult(false, error = schemeError)
        }
        if (!uri.userInfo.isNullOrBlank()) {
            return BrowserUrlPolicyResult(false, error = credentialsError)
        }
        val host = uri.host?.trim()?.lowercase()?.removePrefix("[")?.removeSuffix("]").orEmpty()
        if (host.isEmpty()) {
            return BrowserUrlPolicyResult(false, error = "浏览器地址缺少主机名")
        }
        val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
        if (port !in 1..65535) {
            return BrowserUrlPolicyResult(false, error = "浏览器端口无效：$port")
        }
        val loopback = isLoopbackHost(host)
        val privateHost = !loopback && isPrivateHost(host)
        val isCleartext = scheme == "http"
        if (isCleartext && !loopback) {
            return BrowserUrlPolicyResult(false, error = cleartextError, privateHost = privateHost)
        }
        if (privateHost && !allowPrivateHosts) {
            return BrowserUrlPolicyResult(false, error = privateHostError, privateHost = true)
        }
        if (!loopback && looksPrivateSuffix(host) && !allowPrivateHosts) {
            return BrowserUrlPolicyResult(false, error = privateHostError, privateHost = true)
        }
        val normalized = buildNormalized(uri, scheme, host, port)
        return BrowserUrlPolicyResult(
            allowed = true,
            normalizedUrl = normalized,
            tunnelPort = if (loopback) port else 0,
            loopback = loopback,
            privateHost = privateHost,
        )
    }

    fun hostOf(raw: String): String = runCatching {
        val input = raw.trim()
        val candidate = if (hasScheme(input)) input else guessScheme(input)
        URI(candidate).host?.lowercase()?.removePrefix("[")?.removeSuffix("]").orEmpty()
    }.getOrDefault("")

    private fun hasScheme(value: String): Boolean = value.contains("://")

    private fun guessScheme(value: String): String {
        val hostPart = value.substringBefore('/').substringBefore('?').substringBefore('#').substringBefore(':').lowercase()
        val loopback = hostPart == "localhost" || hostPart == "127.0.0.1" || hostPart == "::1"
        return if (loopback) "http://$value" else "https://$value"
    }

    private fun buildNormalized(uri: URI, scheme: String, host: String, port: Int): String {
        val hostForUri = if (host.contains(':')) "[$host]" else host
        val defaultPort = if (scheme == "https") 443 else 80
        val portPart = if (port == defaultPort) "" else ":$port"
        val path = uri.rawPath?.takeIf { it.isNotBlank() } ?: "/"
        val query = uri.rawQuery?.let { "?$it" } ?: ""
        val fragment = uri.rawFragment?.let { "#$it" } ?: ""
        return "$scheme://$hostForUri$portPart$path$query$fragment"
    }

    private fun looksPrivateSuffix(host: String): Boolean =
        host == "localhost" || host.endsWith(".local") || host.endsWith(".internal") ||
            host.endsWith(".lan") || host.endsWith(".home") || host.endsWith(".corp")

    fun isLoopbackHost(host: String): Boolean {
        val clean = host.lowercase().removePrefix("[").removeSuffix("]")
        if (clean == "localhost" || clean == "::1" || clean == "0:0:0:0:0:0:0:1") return true
        if (clean.startsWith("127.")) {
            val parts = clean.split('.')
            return parts.size == 4 && parts.drop(1).all { it.toIntOrNull() in 0..255 }
        }
        return false
    }

    fun isPrivateHost(host: String): Boolean {
        val clean = host.lowercase().removePrefix("[").removeSuffix("]")
        if (isLoopbackHost(clean)) return true
        if (clean.contains(':')) return isPrivateIpv6(clean)
        if (!isIpv4Literal(clean)) return false
        val parts = clean.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return false
        val a = parts[0]
        val b = parts[1]
        return a == 0 || a == 10 || a == 127 || (a == 100 && b in 64..127) ||
            (a == 169 && b == 254) || (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) || a >= 224 || (a == 198 && b in 18..19) ||
            (a == 192 && b == 0) || (a == 198 && b == 51) || (a == 203 && b == 0)
    }

    /** Whether a resolved address is on the public internet. */
    fun isPublicAddress(address: InetAddress): Boolean {
        val bytes = address.address
        if (bytes.size == 4) {
            val a = bytes[0].toInt() and 0xff
            val b = bytes[1].toInt() and 0xff
            return !(a == 0 || a == 10 || a == 127 || (a == 100 && b in 64..127) ||
                (a == 169 && b == 254) || (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) || a >= 224 ||
                (a == 198 && b in 18..19) || (a == 192 && b == 0) ||
                (a == 198 && b == 51) || (a == 203 && b == 0))
        }
        if (bytes.size == 16) {
            val mapped = bytes.take(10).all { it.toInt() == 0 } &&
                (bytes[10].toInt() and 0xff) == 0xff && (bytes[11].toInt() and 0xff) == 0xff
            if (mapped) return isPublicAddress(InetAddress.getByAddress(bytes.copyOfRange(12, 16)))
            if (bytes.all { it.toInt() == 0 }) return false
            if (bytes.take(15).all { it.toInt() == 0 } && bytes[15].toInt() == 1) return false
            val first = bytes[0].toInt() and 0xff
            val second = bytes[1].toInt() and 0xff
            if (first == 0xfc || first == 0xfd) return false
            if (first == 0xfe && (second and 0xc0) == 0x80) return false
            if (first == 0xff) return false
            if (first == 0x20 && second == 0x01 && bytes[2].toInt() == 0x0d && (bytes[3].toInt() and 0xff) == 0xb8) return false
            return true
        }
        return false
    }

    private fun isIpv4Literal(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        return parts.all { part -> part.isNotEmpty() && part.toIntOrNull()?.let { it in 0..255 } == true }
    }

    private fun isPrivateIpv6(value: String): Boolean {
        return runCatching {
            val address = InetAddress.getByName(value)
            address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress ||
                address.isAnyLocalAddress || address.isMulticastAddress ||
                value.startsWith("fc") || value.startsWith("fd") || value.startsWith("fe80") ||
                value.startsWith("::ffff:127.") || value.startsWith("2001:db8")
        }.getOrDefault(true)
    }
}
