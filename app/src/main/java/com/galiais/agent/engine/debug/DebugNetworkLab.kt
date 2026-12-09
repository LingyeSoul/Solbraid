package com.galiais.agent.engine.debug

import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.jsonOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * 跨视角网络与协议诊断实验室：
 * - 支持在手机本机直发（DNS / TCP / TLS 证书 / HTTP 耗时拆解 / AI 服务商拨测）；
 * - 也可路由到机内 Linux VM、已连 Windows/macOS/Linux 电脑或任意 SSH 主机端执行远端视角拨测。
 */
internal class DebugNetworkLab(private val app: GaliaisApplication) {

    suspend fun runDnsLookup(host: String, target: DebugTarget): DebugNetworkResult = withContext(Dispatchers.IO) {
        val cleanHost = extractHost(host)
        require(cleanHost.isNotBlank()) { "请输入有效的域名或主机名" }
        if (target.kind == DebugTargetKind.LINUX_VM && app.runtime.hubAvailable) {
            return@withContext runVmNetworkProbe("dns", cleanHost, target)
        }
        val started = System.nanoTime()
        runCatching {
            val addrs = InetAddress.getAllByName(cleanHost)
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            val lines = addrs.joinToString("\n") { "${it.hostAddress} (${it.canonicalHostName})" }
            DebugNetworkResult(
                tool = "DNS 解析",
                target = cleanHost,
                originLabel = target.title,
                ok = addrs.isNotEmpty(),
                totalMs = elapsedMs,
                dnsMs = elapsedMs,
                summary = "解析到 ${addrs.size} 条记录 · ${elapsedMs}ms",
                details = lines,
            )
        }.getOrElse { err ->
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            DebugNetworkResult("DNS 解析", cleanHost, target.title, false, elapsedMs, summary = "解析失败：${err.message}")
        }
    }

    suspend fun runTcpProbe(hostPort: String, target: DebugTarget): DebugNetworkResult = withContext(Dispatchers.IO) {
        val (host, port) = parseHostPort(hostPort, defaultPort = 443)
        if (target.kind == DebugTargetKind.LINUX_VM && app.runtime.hubAvailable) {
            return@withContext runVmNetworkProbe("tcp", "$host:$port", target)
        }
        val t0 = System.nanoTime()
        runCatching {
            val dnsStart = System.nanoTime()
            val addr = InetAddress.getByName(host)
            val dnsMs = (System.nanoTime() - dnsStart) / 1_000_000L
            val tcpStart = System.nanoTime()
            Socket().use { sock ->
                sock.connect(InetSocketAddress(addr, port), 5000)
            }
            val tcpMs = (System.nanoTime() - tcpStart) / 1_000_000L
            val totalMs = (System.nanoTime() - t0) / 1_000_000L
            DebugNetworkResult(
                tool = "TCP 拨测",
                target = "$host:$port",
                originLabel = target.title,
                ok = true,
                totalMs = totalMs,
                dnsMs = dnsMs,
                tcpMs = tcpMs,
                summary = "连通 ${addr.hostAddress}:$port · TCP ${tcpMs}ms",
                details = "IP: ${addr.hostAddress}\nDNS: ${dnsMs}ms\nTCP 握手: ${tcpMs}ms\n总耗时: ${totalMs}ms",
            )
        }.getOrElse { err ->
            val totalMs = (System.nanoTime() - t0) / 1_000_000L
            DebugNetworkResult("TCP 拨测", "$host:$port", target.title, false, totalMs, summary = "连接失败：${err.message}")
        }
    }

    suspend fun runTlsInspect(hostPort: String, target: DebugTarget): DebugNetworkResult = withContext(Dispatchers.IO) {
        val (host, port) = parseHostPort(hostPort, defaultPort = 443)
        if (target.kind == DebugTargetKind.LINUX_VM && app.runtime.hubAvailable) {
            return@withContext runVmNetworkProbe("tls", "$host:$port", target)
        }
        val t0 = System.nanoTime()
        runCatching {
            val dnsStart = System.nanoTime()
            val addr = InetAddress.getByName(host)
            val dnsMs = (System.nanoTime() - dnsStart) / 1_000_000L
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val tcpStart = System.nanoTime()
            var tcpMs = 0L
            var tlsMs = 0L
            var protocol = ""
            var cipher = ""
            var certDesc = ""
            Socket().use { raw ->
                raw.connect(InetSocketAddress(addr, port), 5000)
                tcpMs = (System.nanoTime() - tcpStart) / 1_000_000L
                val tlsStart = System.nanoTime()
                (factory.createSocket(raw, host, port, true) as SSLSocket).use { ssl ->
                    ssl.soTimeout = 5000
                    ssl.startHandshake()
                    tlsMs = (System.nanoTime() - tlsStart) / 1_000_000L
                    val sess = ssl.session
                    protocol = sess.protocol
                    cipher = sess.cipherSuite
                    val leaf = sess.peerCertificates.firstOrNull() as? X509Certificate
                    if (leaf != null) {
                        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
                        val daysLeft = ((leaf.notAfter.time - System.currentTimeMillis()) / 86_400_000L)
                        certDesc = buildString {
                            appendLine("Subject: ${leaf.subjectX500Principal.name}")
                            appendLine("Issuer: ${leaf.issuerX500Principal.name}")
                            appendLine("有效期: ${fmt.format(leaf.notBefore)} ~ ${fmt.format(leaf.notAfter)}（剩余 ${daysLeft} 天）")
                            appendLine("协议: $protocol · 套件: $cipher")
                        }
                    }
                }
            }
            val totalMs = (System.nanoTime() - t0) / 1_000_000L
            DebugNetworkResult(
                tool = "TLS 证书检视",
                target = "$host:$port",
                originLabel = target.title,
                ok = true,
                totalMs = totalMs,
                dnsMs = dnsMs,
                tcpMs = tcpMs,
                tlsMs = tlsMs,
                summary = "$protocol · TLS ${tlsMs}ms · 总计 ${totalMs}ms",
                details = certDesc.ifBlank { "协议: $protocol\n套件: $cipher" },
                certSummary = certDesc.trim(),
            )
        }.getOrElse { err ->
            val totalMs = (System.nanoTime() - t0) / 1_000_000L
            DebugNetworkResult("TLS 证书检视", "$host:$port", target.title, false, totalMs, summary = "握手失败：${err.message}")
        }
    }

    suspend fun runHttpProbe(rawUrl: String, method: String = "GET", target: DebugTarget): DebugNetworkResult = withContext(Dispatchers.IO) {
        val urlText = normalizeHttpUrl(rawUrl)
        if (target.kind == DebugTargetKind.LINUX_VM && app.runtime.hubAvailable) {
            return@withContext runVmNetworkProbe("http", urlText, target, method = method)
        }
        val t0 = System.nanoTime()
        runCatching {
            val conn = (URL(urlText).openConnection() as HttpURLConnection).apply {
                requestMethod = method.uppercase(Locale.US)
                connectTimeout = 7000
                readTimeout = 8000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Solbraid-DebugToolbox/1.0")
            }
            try {
                conn.connect()
                val connectMs = (System.nanoTime() - t0) / 1_000_000L
                val code = conn.responseCode
                val ttfbMs = (System.nanoTime() - t0) / 1_000_000L
                val stream = if (code in 200..399) conn.inputStream else conn.errorStream
                val preview = stream?.bufferedReader()?.use { br ->
                    val buf = CharArray(1200)
                    val n = br.read(buf)
                    if (n > 0) String(buf, 0, n) else ""
                }.orEmpty()
                val totalMs = (System.nanoTime() - t0) / 1_000_000L
                val tlsInfo = (conn as? HttpsURLConnection)?.let { runCatching { it.cipherSuite }.getOrNull() }
                val details = buildString {
                    appendLine("URL: $urlText")
                    appendLine("HTTP $code ${conn.responseMessage.orEmpty()}")
                    appendLine("Content-Type: ${conn.contentType.orEmpty()}")
                    if (!tlsInfo.isNullOrBlank()) appendLine("TLS Cipher: $tlsInfo")
                    appendLine("建连: ${connectMs}ms · TTFB: ${ttfbMs}ms · 总计: ${totalMs}ms")
                    if (preview.isNotBlank()) {
                        appendLine("\n--- 响应预览 ---")
                        appendLine(DebugRedactor.redact(preview, 900))
                    }
                }
                DebugNetworkResult(
                    tool = "HTTP 探针",
                    target = urlText,
                    originLabel = target.title,
                    ok = code in 200..399,
                    totalMs = totalMs,
                    tcpMs = connectMs,
                    ttfbMs = ttfbMs,
                    httpStatus = code,
                    summary = "HTTP $code · TTFB ${ttfbMs}ms",
                    details = details,
                )
            } finally {
                conn.disconnect()
            }
        }.getOrElse { err ->
            val totalMs = (System.nanoTime() - t0) / 1_000_000L
            DebugNetworkResult("HTTP 探针", urlText, target.title, false, totalMs, summary = "请求失败：${err.message}")
        }
    }

    suspend fun probeConfiguredProviders(target: DebugTarget): List<DebugNetworkResult> = withContext(Dispatchers.IO) {
        val providers = app.settings.state.value.providers.filter { it.enabled }
        val endpoints = if (providers.isEmpty()) {
            listOf(
                "OpenAI 官方" to "https://api.openai.com/v1/models",
                "Anthropic 官方" to "https://api.anthropic.com/v1/messages",
                "Google Gemini" to "https://generativelanguage.googleapis.com/",
            )
        } else {
            providers.map { p -> p.name to p.baseUrl.ifBlank { "https://api.openai.com" } }
        }
        endpoints.map { (name, url) ->
            val r = runHttpProbe(url, method = "HEAD", target = target)
            // AI 接口对无鉴权 HEAD 返回 401/403/405 均代表链路与 TLS 正常可达
            val reachable = r.httpStatus != null && r.httpStatus in 200..499
            r.copy(
                tool = "AI 服务商拨测",
                target = "$name ($url)",
                ok = reachable,
                summary = if (r.httpStatus != null) "$name · HTTP ${r.httpStatus} · ${r.ttfbMs ?: r.totalMs}ms" else "$name · ${r.summary}",
            )
        }
    }

    private suspend fun runVmNetworkProbe(
        mode: String,
        targetExpr: String,
        origin: DebugTarget,
        method: String = "GET",
    ): DebugNetworkResult {
        val t0 = System.nanoTime()
        return runCatching {
            val res = app.runtime.hubRequest(
                "debug/network",
                jsonOf("mode" to mode, "target" to targetExpr, "method" to method),
                timeoutMs = 15_000,
            )
            DebugNetworkResult(
                tool = "VM ${mode.uppercase()}",
                target = targetExpr,
                originLabel = origin.title,
                ok = res.optBoolean("ok", false),
                totalMs = res.optLong("totalMs", (System.nanoTime() - t0) / 1_000_000L),
                dnsMs = res.optLong("dnsMs", -1L).takeIf { it >= 0L },
                tcpMs = res.optLong("tcpMs", -1L).takeIf { it >= 0L },
                tlsMs = res.optLong("tlsMs", -1L).takeIf { it >= 0L },
                ttfbMs = res.optLong("ttfbMs", -1L).takeIf { it >= 0L },
                httpStatus = res.optInt("httpStatus", -1).takeIf { it > 0 },
                summary = res.optString("summary").ifBlank { if (res.optBoolean("ok")) "成功" else "失败" },
                details = DebugRedactor.redact(res.optString("details"), 3000),
                certSummary = res.optString("certSummary").takeIf { it.isNotBlank() },
            )
        }.getOrElse { err ->
            val totalMs = (System.nanoTime() - t0) / 1_000_000L
            DebugNetworkResult("VM ${mode.uppercase()}", targetExpr, origin.title, false, totalMs, summary = "VM 拨测失败：${err.message}")
        }
    }

    private fun extractHost(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.contains("://")) {
            return runCatching { URI(trimmed).host.orEmpty() }.getOrDefault(trimmed)
        }
        return trimmed.substringBefore('/').substringBefore(':')
    }

    private fun parseHostPort(raw: String, defaultPort: Int): Pair<String, Int> {
        val trimmed = raw.trim()
        if (trimmed.contains("://")) {
            val uri = runCatching { URI(trimmed) }.getOrNull()
            if (uri != null && !uri.host.isNullOrBlank()) {
                val p = if (uri.port > 0) uri.port else if (uri.scheme == "http") 80 else defaultPort
                return uri.host to p
            }
        }
        val clean = trimmed.substringBefore('/')
        val idx = clean.lastIndexOf(':')
        return if (idx > 0) {
            clean.substring(0, idx) to (clean.substring(idx + 1).toIntOrNull() ?: defaultPort)
        } else {
            clean to defaultPort
        }
    }

    private fun normalizeHttpUrl(raw: String): String {
        val t = raw.trim()
        require(t.isNotBlank()) { "请输入 URL" }
        return if (t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true)) t else "https://$t"
    }
}
