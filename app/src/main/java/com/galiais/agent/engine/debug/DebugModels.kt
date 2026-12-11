package com.galiais.agent.engine.debug

import androidx.compose.runtime.Immutable
import com.galiais.agent.engine.PcHostInfo
import com.galiais.agent.engine.SshHostConfig

enum class DebugTargetKind(val label: String) {
    ANDROID_HOST("手机本机"),
    LINUX_VM("机内 Linux"),
    PC_AGENT("电脑代理"),
    SSH_HOST("SSH 主机"),
}

enum class DebugOsKind(val label: String) {
    ANDROID("Android"),
    LINUX_VM("Ubuntu VM"),
    WINDOWS("Windows"),
    MACOS("macOS"),
    LINUX("Linux"),
    BSD("BSD"),
    UNKNOWN("未知系统"),
    ;

    companion object {
        fun fromRaw(raw: String?): DebugOsKind {
            val s = raw.orEmpty().trim().lowercase()
            return when {
                s.contains("darwin") || s.contains("mac") || s.contains("osx") -> MACOS
                s.contains("win") || s.contains("mingw") || s.contains("cygwin") -> WINDOWS
                s.contains("android") -> ANDROID
                s.contains("freebsd") || s.contains("openbsd") || s.contains("netbsd") || s.contains("bsd") -> BSD
                s.contains("linux") || s.contains("ubuntu") || s.contains("debian") -> LINUX
                else -> UNKNOWN
            }
        }
    }
}

enum class DebugPrivilegeLevel(val label: String, val canMutate: Boolean) {
    SANDBOX("沙盒只读", false),
    ACCESSIBILITY("无障碍", false),
    SHIZUKU("Shizuku", true),
    ROOT("Root", true),
    PC_OBSERVE("PC 只读", false),
    PC_OPERATE("PC 常规", true),
    PC_ADMIN("PC 管理", true),
    SSH_USER("SSH 远程", true),
}

enum class DebugCapability {
    HEALTH_CHECK,
    LIVE_METRICS,
    LIVE_LOGS,
    PROCESSES,
    SERVICES,
    PORTS,
    NETWORK_DIAG,
    UI_INSPECTOR,
    PACKAGES_APPS,
    SYSTEM_PROPS,
    BROWSER_CDP,
    CONTAINERS,
    AGENT_WIRETAP,
    STORAGE_CACHE,
    QUICK_SHELL,
}

enum class DebugCheckStatus(val badge: String) {
    OK("正常"),
    WARN("注意"),
    FAIL("异常"),
    INFO("信息"),
}

@Immutable
data class DebugTarget(
    val id: String,
    val title: String,
    val subtitle: String,
    val kind: DebugTargetKind,
    val osKind: DebugOsKind,
    val privilege: DebugPrivilegeLevel,
    val capabilities: Set<DebugCapability>,
    val online: Boolean = true,
    val latencyMs: Long? = null,
    val pcHost: PcHostInfo? = null,
    val sshHost: SshHostConfig? = null,
) {
    fun supports(cap: DebugCapability): Boolean = cap in capabilities
}

@Immutable
data class DebugHealthCheckItem(
    val category: String,
    val title: String,
    val status: DebugCheckStatus,
    val summary: String,
    val detail: String = "",
    val actionHint: String? = null,
)

@Immutable
data class DebugMetricCard(
    val label: String,
    val value: String,
    val sub: String = "",
    val accentTone: String = "neutral", // neutral | ok | warn | danger | accent
)

@Immutable
data class DebugMetricSnapshot(
    val timestampMs: Long,
    val targetId: String,
    val cards: List<DebugMetricCard>,
    val batteryCurrentMa: Float? = null,
    val batteryPowerW: Float? = null,
    val batteryTempC: Float? = null,
    val batteryPercent: Int? = null,
    val batteryCharging: Boolean? = null,
    val refreshTier: String? = null,
    val cpuPercent: Float? = null,
    val memUsedMb: Long? = null,
    val memTotalMb: Long? = null,
    val rawSummary: String = "",
)

@Immutable
data class DebugLogEntry(
    val id: Long,
    val timestamp: String,
    val level: String, // V / D / I / W / E
    val tag: String,
    val message: String,
)

@Immutable
data class DebugProcessInfo(
    val pid: Int,
    val ppid: Int = 0,
    val user: String = "",
    val cpuPercent: Float = 0f,
    val memMb: Float = 0f,
    val name: String,
    val command: String = "",
)

@Immutable
data class DebugPortInfo(
    val protocol: String,
    val localAddress: String,
    val port: Int,
    val state: String,
    val pid: Int? = null,
    val processName: String = "",
)

@Immutable
data class DebugServiceInfo(
    val name: String,
    val status: String,
    val subState: String = "",
    val description: String = "",
)

@Immutable
data class DebugNetworkResult(
    val tool: String,
    val target: String,
    val originLabel: String,
    val ok: Boolean,
    val totalMs: Long,
    val dnsMs: Long? = null,
    val tcpMs: Long? = null,
    val tlsMs: Long? = null,
    val ttfbMs: Long? = null,
    val httpStatus: Int? = null,
    val summary: String,
    val details: String = "",
    val certSummary: String? = null,
)

@Immutable
data class DebugAppPackageInfo(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val isSystem: Boolean,
    val enabled: Boolean,
    val uid: Int,
)

@Immutable
data class DebugPropItem(
    val key: String,
    val value: String,
)

@Immutable
data class DebugCacheBucket(
    val id: String,
    val label: String,
    val path: String,
    val bytes: Long,
    val fileCount: Int,
    val clearable: Boolean = true,
)

@Immutable
data class DebugContainerInfo(
    val id: String,
    val name: String,
    val image: String,
    val status: String,
    val ports: String = "",
)

@Immutable
data class DebugUiNodeItem(
    val index: Int,
    val depth: Int,
    val className: String,
    val text: String,
    val desc: String,
    val bounds: String,
    val clickable: Boolean,
)

@Immutable
data class DebugWiretapEntry(
    val seq: Long,
    val timestampMs: Long,
    val channel: String,
    val method: String,
    val durationMs: Long,
    val ok: Boolean,
    val requestSummary: String,
    val responseSummary: String,
    val errorMessage: String? = null,
)

/**
 * 统一敏感信息脱敏器：确保日志台、RPC 抓包台、导出诊断包与发送给 AI 的现场中绝不泄露密钥、令牌或私钥。
 */
object DebugRedactor {
    private val PEM_BLOCK_RE = Regex("-----BEGIN [A-Z0-9 ]+-----[\\s\\S]*?-----END [A-Z0-9 ]+-----")
    private val BEARER_RE = Regex("(?i)(authorization\\s*[:=]\\s*bearer\\s+|bearer\\s+)([A-Za-z0-9._\\-~+/=]{10,})")
    private val KNOWN_TOKEN_RE = Regex("\\b(sk-[A-Za-z0-9_\\-]{12,}|sk-ant-[A-Za-z0-9_\\-]{12,}|AIza[0-9A-Za-z_\\-]{20,}|gh[pousr]_[A-Za-z0-9]{16,}|xox[baprs]-[A-Za-z0-9\\-]{12,})\\b")
    private val KV_SECRET_RE = Regex(
        "(?i)(\"?(?:api[_-]?key|access[_-]?token|refresh[_-]?token|secret|password|passwd|relaySecret|cookie|set-cookie|token)\"?\\s*[:=]\\s*\"?)([^\"\\s,;\\]\\}]{6,})(\"?)",
    )
    private val BASE64_BLOB_RE = Regex("(?i)(\"(?:imageBase64|_mcpImageBase64|data|base64)\"\\s*:\\s*\")([A-Za-z0-9+/=]{120,})(\")")

    private val rpcFields = setOf("ok", "status", "code", "action", "params", "result", "error",
        "text", "clipboard", "password", "token", "data", "dataBase64", "imageBase64", "_mcpImageBase64")

    internal fun computerInputKind(method: String, params: Any?): String? {
        if (method != "computerUse/execute") return null
        return when ((params as? org.json.JSONObject)?.opt("action") as? String) {
            "keyboard" -> "keyboard"
            "clipboard" -> "clipboard"
            "screenshot" -> "screenshot"
            else -> null
        }
    }

    internal fun rpcSummary(method: String, payload: Any?, inputKind: String? = null): String {
        if (payload == null) return ""
        var remaining = if (method == "computerUse/execute") 32 else 24
        fun describe(value: Any?, depth: Int, key: String): String {
            remaining--
            return when (value) {
                is String -> "string(chars=${value.length})"
                is Boolean -> if (key == "ok") value.toString() else "boolean"
                is Number -> if (key == "code" && value is Int) value.toString() else "number"
                is org.json.JSONArray -> "array(items=${value.length()})"
                is org.json.JSONObject -> {
                    if (depth >= 4) return "object(fields=${value.length()})"
                    val fields = mutableListOf<String>()
                    val keys = value.keys()
                    while (remaining > 0 && keys.hasNext()) {
                        val name = keys.next()
                        val label = if (name.length <= 16 && name in rpcFields) name else "field"
                        fields += label + "=" + describe(value.opt(name), depth + 1, label)
                    }
                    if (keys.hasNext()) fields += "…"
                    fields.joinToString(prefix = "{", postfix = "}")
                }
                else -> "value"
            }
        }
        val shape = describe(payload, 0, "")
        return (if (inputKind == null) shape else "$inputKind $shape").take(1200)
    }

    fun redact(raw: String, maxLength: Int = 8192): String {
        if (raw.isEmpty()) return raw
        var out = raw
        out = PEM_BLOCK_RE.replace(out, "[REDACTED_PRIVATE_KEY]")
        out = BASE64_BLOB_RE.replace(out) { m ->
            "${m.groupValues[1]}[REDACTED_BASE64:${m.groupValues[2].length}B]${m.groupValues[3]}"
        }
        out = BEARER_RE.replace(out) { m -> "${m.groupValues[1]}[REDACTED_TOKEN]" }
        out = KNOWN_TOKEN_RE.replace(out) { m ->
            val v = m.value
            if (v.length <= 10) "[REDACTED]" else "${v.take(4)}…[REDACTED]"
        }
        out = KV_SECRET_RE.replace(out) { m ->
            val v = m.groupValues[2]
            if (v.startsWith("[REDACTED")) m.value
            else "${m.groupValues[1]}[REDACTED:${v.length}c]${m.groupValues[3]}"
        }
        return if (maxLength > 0 && out.length > maxLength) {
            out.take(maxLength) + "\n…[truncated ${out.length - maxLength} chars]"
        } else out
    }
}

/**
 * 跨操作系统只读诊断文本解析器（纯函数，全量单元测试覆盖 Android / Linux / macOS / Windows 各类标准输出）。
 */
object DebugParsers {
    private val LOGCAT_THREADTIME_RE = Regex("^(\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}:\\d{2}\\.\\d{3})\\s+\\d+\\s+\\d+\\s+([VDIWEAF])\\s+([^:]+):\\s*(.*)$")
    private val GETPROP_RE = Regex("^\\[([^\\]]+)]:\\s*\\[(.*)]$")
    private val PROC_NET_IPV4_RE = Regex("^([0-9A-Fa-f]{8}):([0-9A-Fa-f]{4})$")
    private val WIN_NETSTAT_RE = Regex("^\\s*(TCP|UDP)\\s+(\\S+):(\\d+)\\s+\\S+\\s+(\\S+)?\\s*(\\d+)?\\s*$", RegexOption.IGNORE_CASE)
    private val SS_LISTEN_RE = Regex("^\\s*(tcp|udp|tcp6|udp6)\\s+(\\S+)\\s+\\d+\\s+\\d+\\s+(\\S+)\\s+\\S+\\s*(.*)$", RegexOption.IGNORE_CASE)
    private val LSOF_LISTEN_RE = Regex("^(\\S+)\\s+(\\d+)\\s+\\S+\\s+\\S+\\s+(IPv[46])\\s+\\S+\\s+\\S+\\s+(TCP|UDP)\\s+([^\\s]+)(?:\\s+\\(([^)]+)\\))?.*$")

    fun parseLogcat(raw: String, startId: Long = 1L): List<DebugLogEntry> {
        if (raw.isBlank()) return emptyList()
        var seq = startId
        return raw.lineSequence().mapNotNull { line ->
            val trimmed = line.trimEnd()
            if (trimmed.isEmpty() || trimmed.startsWith("--------- beginning of")) return@mapNotNull null
            val m = LOGCAT_THREADTIME_RE.matchEntire(trimmed)
            if (m != null) {
                DebugLogEntry(
                    id = seq++,
                    timestamp = m.groupValues[1],
                    level = normalizeLogLevel(m.groupValues[2]),
                    tag = m.groupValues[3].trim(),
                    message = DebugRedactor.redact(m.groupValues[4], maxLength = 800),
                )
            } else {
                DebugLogEntry(
                    id = seq++,
                    timestamp = "",
                    level = inferLevel(trimmed),
                    tag = "sys",
                    message = DebugRedactor.redact(trimmed, maxLength = 800),
                )
            }
        }.toList()
    }

    fun parseGenericLogs(raw: String, defaultTag: String = "log", startId: Long = 1L): List<DebugLogEntry> {
        if (raw.isBlank()) return emptyList()
        var seq = startId
        return raw.lineSequence().mapNotNull { line ->
            val trimmed = line.trimEnd()
            if (trimmed.isEmpty()) return@mapNotNull null
            val level = inferLevel(trimmed)
            DebugLogEntry(
                id = seq++,
                timestamp = extractLeadingTimestamp(trimmed),
                level = level,
                tag = defaultTag,
                message = DebugRedactor.redact(trimmed, maxLength = 900),
            )
        }.toList()
    }

    fun parseGetprop(raw: String): List<DebugPropItem> {
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val m = GETPROP_RE.matchEntire(line.trim()) ?: return@mapNotNull null
            DebugPropItem(m.groupValues[1], DebugRedactor.redact(m.groupValues[2], maxLength = 300))
        }.sortedBy { it.key }.toList()
    }

    fun parseProcNetTcp(raw: String, ipv6: Boolean = false): List<DebugPortInfo> {
        if (raw.isBlank()) return emptyList()
        val out = mutableListOf<DebugPortInfo>()
        raw.lineSequence().drop(1).forEach { line ->
            val cols = line.trim().split(Regex("\\s+"))
            if (cols.size < 4 || cols[3] != "0A") return@forEach // 0A = TCP_LISTEN
            val local = cols[1]
            val colon = local.lastIndexOf(':')
            if (colon <= 0) return@forEach
            val port = local.substring(colon + 1).toIntOrNull(16) ?: return@forEach
            val addr = if (!ipv6) {
                val m = PROC_NET_IPV4_RE.matchEntire(local)
                if (m != null) {
                    val h = m.groupValues[1]
                    val b3 = h.substring(0, 2).toInt(16)
                    val b2 = h.substring(2, 4).toInt(16)
                    val b1 = h.substring(4, 6).toInt(16)
                    val b0 = h.substring(6, 8).toInt(16)
                    "$b0.$b1.$b2.$b3"
                } else "0.0.0.0"
            } else "::"
            out += DebugPortInfo(
                protocol = if (ipv6) "tcp6" else "tcp",
                localAddress = addr,
                port = port,
                state = "LISTEN",
            )
        }
        return out.distinctBy { "${it.protocol}:${it.localAddress}:${it.port}" }.sortedBy { it.port }
    }

    fun parseSsPorts(raw: String): List<DebugPortInfo> {
        if (raw.isBlank()) return emptyList()
        val out = mutableListOf<DebugPortInfo>()
        raw.lineSequence().forEach { line ->
            val m = SS_LISTEN_RE.matchEntire(line) ?: return@forEach
            val proto = m.groupValues[1].lowercase()
            val state = m.groupValues[2].uppercase()
            val local = m.groupValues[3]
            val extra = m.groupValues[4]
            val colon = local.lastIndexOf(':')
            if (colon <= 0) return@forEach
            val port = local.substring(colon + 1).toIntOrNull() ?: return@forEach
            val addr = local.substring(0, colon).removePrefix("[").removeSuffix("]")
            val procName = Regex("\"([^\"]+)\"").find(extra)?.groupValues?.get(1).orEmpty()
            val pid = Regex("pid=(\\d+)").find(extra)?.groupValues?.get(1)?.toIntOrNull()
            out += DebugPortInfo(proto, addr, port, state, pid, procName)
        }
        return out.distinctBy { "${it.protocol}:${it.port}:${it.pid}" }.sortedBy { it.port }
    }

    fun parseLsofPorts(raw: String): List<DebugPortInfo> {
        if (raw.isBlank()) return emptyList()
        val out = mutableListOf<DebugPortInfo>()
        raw.lineSequence().drop(1).forEach { line ->
            val m = LSOF_LISTEN_RE.matchEntire(line.trim()) ?: return@forEach
            val name = m.groupValues[1]
            val pid = m.groupValues[2].toIntOrNull()
            val ipVer = m.groupValues[3]
            val proto = m.groupValues[4].lowercase() + if (ipVer == "IPv6") "6" else ""
            val endpoint = m.groupValues[5]
            val state = m.groupValues[6].ifBlank { "LISTEN" }
            val colon = endpoint.lastIndexOf(':')
            if (colon <= 0) return@forEach
            val port = endpoint.substring(colon + 1).toIntOrNull() ?: return@forEach
            val addr = endpoint.substring(0, colon).removePrefix("[").removeSuffix("]")
            out += DebugPortInfo(proto, addr, port, state, pid, name)
        }
        return out.distinctBy { "${it.protocol}:${it.port}:${it.pid}" }.sortedBy { it.port }
    }

    fun parseWindowsNetstat(raw: String): List<DebugPortInfo> {
        if (raw.isBlank()) return emptyList()
        val out = mutableListOf<DebugPortInfo>()
        raw.lineSequence().forEach { line ->
            val m = WIN_NETSTAT_RE.matchEntire(line) ?: return@forEach
            val proto = m.groupValues[1].lowercase()
            val addr = m.groupValues[2].removePrefix("[").removeSuffix("]")
            val port = m.groupValues[3].toIntOrNull() ?: return@forEach
            val stateOrPid = m.groupValues[4]
            val maybePid = m.groupValues[5]
            val (state, pid) = if (proto == "udp") {
                "OPEN" to (stateOrPid.toIntOrNull() ?: maybePid.toIntOrNull())
            } else {
                stateOrPid.uppercase() to maybePid.toIntOrNull()
            }
            if (proto == "tcp" && state != "LISTENING") return@forEach
            out += DebugPortInfo(proto, addr, port, if (state == "LISTENING") "LISTEN" else state, pid)
        }
        return out.distinctBy { "${it.protocol}:${it.port}:${it.pid}" }.sortedBy { it.port }
    }

    fun parseUnixPs(raw: String): List<DebugProcessInfo> {
        if (raw.isBlank()) return emptyList()
        val out = mutableListOf<DebugProcessInfo>()
        raw.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("PID", ignoreCase = true) || trimmed.startsWith("USER", ignoreCase = true)) {
                return@forEach
            }
            // 格式: PID PPID USER %CPU RSS_KB COMM ARGS...
            val cols = trimmed.split(Regex("\\s+"), limit = 7)
            if (cols.size < 6) return@forEach
            val pid = cols[0].toIntOrNull() ?: return@forEach
            val ppid = cols[1].toIntOrNull() ?: 0
            val user = cols[2]
            val cpu = cols[3].toFloatOrNull() ?: 0f
            val rssKb = cols[4].toLongOrNull() ?: 0L
            val name = cols[5].substringAfterLast('/')
            val cmd = cols.getOrNull(6).orEmpty().ifBlank { name }
            out += DebugProcessInfo(
                pid = pid,
                ppid = ppid,
                user = user,
                cpuPercent = cpu,
                memMb = rssKb / 1024f,
                name = name,
                command = DebugRedactor.redact(cmd, maxLength = 240),
            )
        }
        return out
    }

    fun parseSystemdServices(raw: String): List<DebugServiceInfo> {
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("UNIT") || trimmed.startsWith("●")) return@mapNotNull null
            val cols = trimmed.split(Regex("\\s+"), limit = 5)
            if (cols.size < 4 || !cols[0].contains('.')) return@mapNotNull null
            DebugServiceInfo(
                name = cols[0],
                status = cols[2],
                subState = cols[3],
                description = cols.getOrNull(4).orEmpty(),
            )
        }.toList()
    }

    fun parseWindowsServices(raw: String): List<DebugServiceInfo> {
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size < 2) return@mapNotNull null
            val name = parts[0].trim()
            if (name.isEmpty()) return@mapNotNull null
            DebugServiceInfo(
                name = name,
                status = parts[1].trim(),
                subState = parts.getOrNull(2)?.trim().orEmpty(),
                description = parts.getOrNull(3)?.trim().orEmpty(),
            )
        }.toList()
    }

    fun parseLaunchctlServices(raw: String): List<DebugServiceInfo> {
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence().drop(1).mapNotNull { line ->
            val cols = line.trim().split(Regex("\\s+"), limit = 3)
            if (cols.size < 3) return@mapNotNull null
            val pid = cols[0]
            val exitCode = cols[1]
            val label = cols[2]
            val running = pid != "-" && pid.toIntOrNull() != null
            DebugServiceInfo(
                name = label,
                status = if (running) "running" else "loaded",
                subState = if (running) "pid=$pid" else "exit=$exitCode",
            )
        }.toList()
    }

    fun formatDiagnosticMarkdown(
        target: DebugTarget,
        checks: List<DebugHealthCheckItem>,
        metrics: DebugMetricSnapshot?,
        recentLogs: List<DebugLogEntry>,
        wiretap: List<DebugWiretapEntry>,
        extraNotes: String = "",
    ): String = buildString {
        appendLine("# Solbraid 调试诊断报告（已自动脱敏）")
        appendLine("- 目标：${target.title} (${target.osKind.label} · ${target.kind.label})")
        appendLine("- 权限档位：${target.privilege.label} | 状态：${if (target.online) "在线" else "离线"}${target.latencyMs?.let { " (${it}ms)" }.orEmpty()}")
        appendLine()
        if (metrics != null && metrics.cards.isNotEmpty()) {
            appendLine("## 实时指标")
            metrics.cards.forEach { c ->
                appendLine("- **${c.label}**：${c.value}${if (c.sub.isNotBlank()) "（${c.sub}）" else ""}")
            }
            appendLine()
        }
        if (checks.isNotEmpty()) {
            val okCount = checks.count { it.status == DebugCheckStatus.OK }
            appendLine("## 全景体检（$okCount/${checks.size} 项正常）")
            checks.forEach { item ->
                appendLine("- [${item.status.badge}] **${item.category} / ${item.title}**：${item.summary}")
                if (item.detail.isNotBlank()) appendLine("  - 详情：${DebugRedactor.redact(item.detail, 400)}")
            }
            appendLine()
        }
        if (wiretap.isNotEmpty()) {
            appendLine("## 最近 Agent RPC 抓包（${wiretap.size} 条）")
            wiretap.takeLast(15).forEach { e ->
                val st = if (e.ok) "OK" else "ERR(${e.errorMessage.orEmpty().take(80)})"
                appendLine("- `#${e.seq}` [${e.channel}] `${e.method}` ${e.durationMs}ms → $st")
            }
            appendLine()
        }
        if (recentLogs.isNotEmpty()) {
            appendLine("## 最近关键日志（${recentLogs.size} 条）")
            appendLine("```text")
            recentLogs.takeLast(40).forEach { l ->
                val ts = if (l.timestamp.isNotBlank()) "${l.timestamp} " else ""
                appendLine("$ts[${l.level}/${l.tag}] ${l.message}")
            }
            appendLine("```")
        }
        if (extraNotes.isNotBlank()) {
            appendLine()
            appendLine("## 补充信息")
            appendLine(DebugRedactor.redact(extraNotes, 4000))
        }
    }

    private fun normalizeLogLevel(ch: String): String = when (ch.uppercase()) {
        "V" -> "V"
        "D" -> "D"
        "I" -> "I"
        "W" -> "W"
        "E", "F", "A" -> "E"
        else -> "I"
    }

    private fun inferLevel(line: String): String {
        val low = line.lowercase()
        return when {
            low.contains("error") || low.contains("fatal") || low.contains("exception") || low.contains("panic") || low.contains("err:") -> "E"
            low.contains("warn") || low.contains("deprecated") -> "W"
            low.contains("debug") || low.contains("trace") -> "D"
            else -> "I"
        }
    }

    private fun extractLeadingTimestamp(line: String): String {
        val m = Regex("^(\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2}|\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}|[A-Z][a-z]{2}\\s+\\d{1,2}\\s+\\d{2}:\\d{2}:\\d{2})").find(line)
        return m?.groupValues?.get(1).orEmpty()
    }
}
