package com.galiais.agent.engine.debug

import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.PcHostInfo
import com.galiais.agent.engine.SshHostConfig
import com.galiais.agent.engine.arr
import com.galiais.agent.engine.jsonOf
import com.galiais.agent.engine.objects
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 跨操作系统调试执行器：统一驱动
 * 1. 机内 Linux VM（debug RPC 命名空间）
 * 2. 已配对电脑 Windows / macOS / Linux（优先结构化 pc/debug，旧版代理自动平滑回退 pc/system|process|window|ui_tree|browser|shell）
 * 3. 无代理远程 SSH 主机（自动探测 Linux / macOS / BSD / Windows OpenSSH 并派发只读系统诊断指令）
 */
internal class DebugMultiOsExecutor(private val app: GaliaisApplication) {

    private val sshDetectedOs = ConcurrentHashMap<String, DebugOsKind>()

    // =========================================================================
    // 1. 机内 Linux VM
    // =========================================================================

    suspend fun collectVmMetrics(targetId: String = "linux-vm"): DebugMetricSnapshot = withContext(Dispatchers.IO) {
        if (!app.runtime.hubAvailable) {
            return@withContext DebugMetricSnapshot(
                timestampMs = System.currentTimeMillis(),
                targetId = targetId,
                cards = listOf(DebugMetricCard("运行环境", "未启动", app.runtime.snapshot.value.message, "warn")),
            )
        }
        val res = app.runtime.hubRequest("debug/metrics", jsonOf(), timeoutMs = 10_000)
        val load1 = res.optDouble("load1", 0.0)
        val memUsed = res.optLong("memUsedMb", 0L)
        val memTotal = res.optLong("memTotalMb", 0L)
        val diskFreeGb = res.optDouble("diskFreeGb", 0.0)
        val diskTotalGb = res.optDouble("diskTotalGb", 0.0)
        val heapMb = res.optLong("hubHeapMb", 0L)
        val procs = res.optInt("processCount", 0)
        val uptimeSec = res.optLong("uptimeSec", 0L)
        val cards = listOf(
            DebugMetricCard("VM 负载", "%.2f".format(Locale.US, load1), "进程数 $procs · 运行 ${formatUptime(uptimeSec)}", if (load1 > 4.0) "warn" else "ok"),
            DebugMetricCard("内存占用", "${memUsed}/${memTotal} MB", "Hub Node 堆 ${heapMb} MB", "neutral"),
            DebugMetricCard("磁盘剩余", "%.1f GB".format(Locale.US, diskFreeGb), "总容量 %.1f GB".format(Locale.US, diskTotalGb), if (diskFreeGb < 2.0) "warn" else "ok"),
            DebugMetricCard("运行模式", res.optString("mode", app.runtime.snapshot.value.mode).uppercase(Locale.US), res.optString("kernel", "Linux"), "accent"),
        )
        DebugMetricSnapshot(
            timestampMs = System.currentTimeMillis(),
            targetId = targetId,
            cards = cards,
            memUsedMb = memUsed,
            memTotalMb = memTotal,
            rawSummary = res.optString("osRelease", "Ubuntu Linux VM"),
        )
    }

    suspend fun listVmProcesses(query: String = ""): List<DebugProcessInfo> = withContext(Dispatchers.IO) {
        check(app.runtime.hubAvailable) { "请先启动机内运行环境" }
        val res = app.runtime.hubRequest("debug/processes", jsonOf("query" to query, "limit" to 100), timeoutMs = 10_000)
        res.arr("processes").objects().map { o ->
            DebugProcessInfo(
                pid = o.optInt("pid"),
                ppid = o.optInt("ppid"),
                user = o.optString("user"),
                cpuPercent = o.optDouble("cpu", 0.0).toFloat(),
                memMb = o.optDouble("memMb", 0.0).toFloat(),
                name = o.optString("name"),
                command = DebugRedactor.redact(o.optString("command"), 220),
            )
        }
    }

    suspend fun listVmPorts(): List<DebugPortInfo> = withContext(Dispatchers.IO) {
        check(app.runtime.hubAvailable) { "请先启动机内运行环境" }
        val res = app.runtime.hubRequest("debug/ports", jsonOf(), timeoutMs = 10_000)
        res.arr("ports").objects().map { o ->
            DebugPortInfo(
                protocol = o.optString("protocol", "tcp"),
                localAddress = o.optString("address", "127.0.0.1"),
                port = o.optInt("port"),
                state = o.optString("state", "LISTEN"),
                pid = o.optInt("pid", -1).takeIf { it > 0 },
                processName = o.optString("processName"),
            )
        }
    }

    suspend fun readVmLogs(source: String = "agent-hub", lines: Int = 200): List<DebugLogEntry> = withContext(Dispatchers.IO) {
        check(app.runtime.hubAvailable) { "请先启动机内运行环境" }
        val res = app.runtime.hubRequest("debug/logs", jsonOf("source" to source, "lines" to lines.coerceIn(20, 500)), timeoutMs = 10_000)
        val raw = res.optString("text")
        DebugParsers.parseGenericLogs(raw, defaultTag = source)
    }

    suspend fun inspectVmDeepInfo(): String = withContext(Dispatchers.IO) {
        check(app.runtime.hubAvailable) { "请先启动机内运行环境" }
        val res = app.runtime.hubRequest("debug/system", jsonOf(), timeoutMs = 10_000)
        DebugRedactor.redact(res.optString("summary").ifBlank { res.toString(2) }, 6000)
    }

    // =========================================================================
    // 2. 电脑端（Windows / macOS / Linux via pc-agent-native / pc-agent）
    // =========================================================================

    suspend fun collectPcMetrics(host: PcHostInfo, targetId: String): DebugMetricSnapshot = withContext(Dispatchers.IO) {
        check(app.runtime.hubAvailable) { "请先启动机内运行环境以连接电脑代理" }
        val ping = app.computerUse.pingHost(host.id)
        val info = runCatching { app.computerUse.getSystemInfo(host.id) }.getOrNull()
        val osName = info?.platform?.ifBlank { ping.platform } ?: host.osLabel
        val dbgInfo = runCatching { callPcDebugOrNull(host.id, "os_info") }.getOrNull()
        val memTotalMb = dbgInfo?.optLong("memTotalMb", 0L)?.takeIf { it > 0 }
        val memUsedMb = dbgInfo?.optLong("memUsedMb", 0L)?.takeIf { it >= 0 }
        val uptimeSec = dbgInfo?.optLong("uptimeSec", 0L) ?: 0L
        val cards = listOf(
            DebugMetricCard(
                label = "通道延迟",
                value = if (ping.ok) "${ping.latencyMs} ms" else "离线",
                sub = "${host.transportLabel}${if (ping.via.isNotBlank()) " · ${ping.via}" else ""}",
                accentTone = when {
                    !ping.ok -> "danger"
                    ping.latencyMs > 200 -> "warn"
                    else -> "ok"
                },
            ),
            DebugMetricCard(
                label = "系统平台",
                value = DebugOsKind.fromRaw(osName).label,
                sub = "${info?.hostname?.ifBlank { ping.hostname } ?: host.name} · ${info?.arch.orEmpty()}",
                accentTone = "accent",
            ),
            DebugMetricCard(
                label = "硬件与内存",
                value = if (memUsedMb != null && memTotalMb != null) "${memUsedMb}/${memTotalMb} MB" else "${info?.cpus ?: 0} 核",
                sub = buildString {
                    if (info != null && info.cpus > 0) append("${info.cpus} 核")
                    if (info != null && info.monitors.isNotEmpty()) append(" · ${info.monitors.size} 屏")
                    if (uptimeSec > 0) append(" · 运行 ${formatUptime(uptimeSec)}")
                },
                accentTone = "neutral",
            ),
            DebugMetricCard(
                label = "权限与安全",
                value = host.permissionLabel,
                sub = if (ping.emergencyStopActive) "已触发急停" else "代理正常 (${info?.engine?.ifBlank { host.engine }.orEmpty().ifBlank { "desktop" }})",
                accentTone = if (ping.emergencyStopActive) "danger" else "ok",
            ),
        )
        DebugMetricSnapshot(
            timestampMs = System.currentTimeMillis(),
            targetId = targetId,
            cards = cards,
            memUsedMb = memUsedMb,
            memTotalMb = memTotalMb,
            rawSummary = "${info?.hostname ?: host.name} · $osName ${info?.arch.orEmpty()}",
        )
    }

    suspend fun runPcHealthCheck(host: PcHostInfo): List<DebugHealthCheckItem> = withContext(Dispatchers.IO) {
        val out = mutableListOf<DebugHealthCheckItem>()
        if (!app.runtime.hubAvailable) {
            return@withContext listOf(DebugHealthCheckItem("电脑代理", "运行环境", DebugCheckStatus.FAIL, "请先启动本地运行环境"))
        }
        val ping = runCatching { app.computerUse.pingHost(host.id) }.getOrNull()
        if (ping == null || !ping.ok) {
            out += DebugHealthCheckItem(
                category = "链路连通",
                title = "${host.name} (${host.transportLabel})",
                status = DebugCheckStatus.FAIL,
                summary = ping?.error?.ifBlank { "无法连接电脑代理" } ?: "心跳超时",
                detail = "目标端点：${host.endpointSummary}",
                actionHint = if (host.transport == "usb") "请检查数据线与电脑端 adb reverse / solbraid-desktop 是否运行" else "请检查电脑防火墙与网络连通性",
            )
            return@withContext out
        }
        out += DebugHealthCheckItem(
            category = "链路连通",
            title = "${host.name} 心跳探测",
            status = if (ping.latencyMs < 250) DebugCheckStatus.OK else DebugCheckStatus.WARN,
            summary = "在线 · RTT ${ping.latencyMs}ms · 通道 ${ping.via.ifBlank { host.transportLabel }}",
            detail = "主机 ${ping.hostname} · 平台 ${ping.platform} · 权限 ${ping.permissionLevel}",
        )
        out += DebugHealthCheckItem(
            category = "安全策略",
            title = "急停与权限档位",
            status = if (ping.emergencyStopActive) DebugCheckStatus.WARN else DebugCheckStatus.OK,
            summary = if (ping.emergencyStopActive) "电脑端处于急停状态" else "权限档位：${host.permissionLabel}",
        )
        runCatching { app.computerUse.getSystemInfo(host.id) }.onSuccess { sys ->
            out += DebugHealthCheckItem(
                category = "系统资源",
                title = "CPU 与显示设备",
                status = DebugCheckStatus.OK,
                summary = "${sys.cpus} 核 · ${sys.monitors.size} 块显示器 · 引擎 ${sys.engine.ifBlank { "desktop" }}",
                detail = "用户：${sys.user} · 架构：${sys.platform}/${sys.arch}",
            )
        }
        out
    }

    suspend fun listPcProcesses(host: PcHostInfo, query: String = ""): List<DebugProcessInfo> = withContext(Dispatchers.IO) {
        app.computerUse.listProcesses(host.id, query).map { p ->
            DebugProcessInfo(
                pid = p.pid,
                cpuPercent = p.cpu.toFloat(),
                memMb = p.memPct.toFloat(),
                name = p.name,
                command = "${p.name} (MEM ${"%.1f".format(Locale.US, p.memPct)}%)",
            )
        }
    }

    suspend fun killPcProcess(host: PcHostInfo, pid: Int): String {
        app.computerUse.killProcess(host.id, pid)
        return "已请求结束电脑进程 PID=$pid"
    }

    private suspend fun callPcDebugOrNull(hostId: String, subAction: String, extra: Map<String, Any?> = emptyMap()): JSONObject? {
        if (!app.runtime.hubAvailable) return null
        val params = jsonOf("hostId" to hostId, "action" to subAction)
        extra.forEach { (k, v) -> if (v != null) params.put(k, v) }
        return runCatching {
            app.runtime.hubRequest("computerUse/execute", jsonOf("action" to "debug", "params" to params), timeoutMs = 15_000)
        }.getOrNull()
    }

    private suspend fun runPcReadOnlyShell(hostId: String, command: String, timeoutMs: Int = 12_000): String {
        val res = app.runtime.hubRequest(
            "computerUse/execute",
            jsonOf("action" to "shell", "params" to jsonOf("hostId" to hostId, "command" to command, "timeoutMs" to timeoutMs)),
            timeoutMs = (timeoutMs + 5000).toLong(),
        )
        return res.optString("stdout").ifBlank { res.optString("output") }
    }

    suspend fun listPcPorts(host: PcHostInfo): List<DebugPortInfo> = withContext(Dispatchers.IO) {
        val structured = callPcDebugOrNull(host.id, "ports")
        if (structured != null) {
            if (structured.has("ports")) {
                return@withContext structured.arr("ports").objects().map { o ->
                    DebugPortInfo(
                        protocol = o.optString("protocol", "tcp"),
                        localAddress = o.optString("address", "*"),
                        port = o.optInt("port"),
                        state = o.optString("state", "LISTEN"),
                        pid = o.optInt("pid", -1).takeIf { it > 0 },
                        processName = o.optString("processName"),
                    )
                }
            }
            val rawOut = structured.optString("raw")
            if (rawOut.isNotBlank()) {
                return@withContext when (DebugOsKind.fromRaw(structured.optString("platform", host.os))) {
                    DebugOsKind.WINDOWS -> DebugParsers.parseWindowsNetstat(rawOut)
                    DebugOsKind.MACOS -> DebugParsers.parseLsofPorts(rawOut)
                    else -> DebugParsers.parseSsPorts(rawOut)
                }
            }
        }
        val os = DebugOsKind.fromRaw(host.os)
        val out = when (os) {
            DebugOsKind.WINDOWS -> runPcReadOnlyShell(host.id, "netstat -ano")
            DebugOsKind.MACOS -> runPcReadOnlyShell(host.id, "lsof -nP -iTCP -sTCP:LISTEN")
            else -> runPcReadOnlyShell(host.id, "ss -tulpn 2>/dev/null || netstat -tulpn 2>/dev/null")
        }
        when (os) {
            DebugOsKind.WINDOWS -> DebugParsers.parseWindowsNetstat(out)
            DebugOsKind.MACOS -> DebugParsers.parseLsofPorts(out)
            else -> DebugParsers.parseSsPorts(out)
        }
    }

    suspend fun listPcServices(host: PcHostInfo): List<DebugServiceInfo> = withContext(Dispatchers.IO) {
        val structured = callPcDebugOrNull(host.id, "services")
        if (structured != null) {
            if (structured.has("services")) {
                return@withContext structured.arr("services").objects().map { o ->
                    DebugServiceInfo(
                        name = o.optString("name"),
                        status = o.optString("status"),
                        subState = o.optString("subState"),
                        description = o.optString("description"),
                    )
                }
            }
            val rawOut = structured.optString("raw")
            if (rawOut.isNotBlank()) {
                return@withContext when (DebugOsKind.fromRaw(structured.optString("platform", host.os))) {
                    DebugOsKind.WINDOWS -> DebugParsers.parseWindowsServices(rawOut)
                    DebugOsKind.MACOS -> DebugParsers.parseLaunchctlServices(rawOut)
                    else -> DebugParsers.parseSystemdServices(rawOut)
                }
            }
        }
        val os = DebugOsKind.fromRaw(host.os)
        val out = when (os) {
            DebugOsKind.WINDOWS -> runPcReadOnlyShell(
                host.id,
                "powershell -NoProfile -Command \"Get-Service | Select-Object -First 80 | ForEach-Object { \$_.Name + \\\"`t\\\" + \$_.Status + \\\"`t\\\" + \$_.StartType + \\\"`t\\\" + \$_.DisplayName }\"",
            )
            DebugOsKind.MACOS -> runPcReadOnlyShell(host.id, "launchctl list | head -n 80")
            else -> runPcReadOnlyShell(host.id, "systemctl list-units --type=service --no-pager --no-legend | head -n 80")
        }
        when (os) {
            DebugOsKind.WINDOWS -> DebugParsers.parseWindowsServices(out)
            DebugOsKind.MACOS -> DebugParsers.parseLaunchctlServices(out)
            else -> DebugParsers.parseSystemdServices(out)
        }
    }

    suspend fun readPcLogs(host: PcHostInfo, source: String = "system", lines: Int = 120): List<DebugLogEntry> = withContext(Dispatchers.IO) {
        val safeLines = lines.coerceIn(20, 300)
        val structured = callPcDebugOrNull(host.id, "logs", mapOf("source" to source, "lines" to safeLines))
        if (structured != null && structured.optString("text").isNotBlank()) {
            return@withContext DebugParsers.parseGenericLogs(structured.optString("text"), defaultTag = "${host.osLabel}/$source")
        }
        val os = DebugOsKind.fromRaw(host.os)
        val cmd = when (os) {
            DebugOsKind.WINDOWS -> {
                val logName = if (source.equals("application", ignoreCase = true)) "Application" else "System"
                "powershell -NoProfile -Command \"Get-WinEvent -LogName $logName -MaxEvents $safeLines | ForEach-Object { \$_.TimeCreated.ToString('MM-dd HH:mm:ss') + ' [' + \$_.LevelDisplayName + '/' + \$_.ProviderName + '] ' + (\$_.Message -replace '\\r?\\n',' ') }\""
            }
            DebugOsKind.MACOS -> "log show --last 10m --style compact 2>/dev/null | tail -n $safeLines"
            else -> if (source == "dmesg") "dmesg | tail -n $safeLines" else "journalctl -n $safeLines --no-pager 2>/dev/null || tail -n $safeLines /var/log/syslog 2>/dev/null"
        }
        DebugParsers.parseGenericLogs(runPcReadOnlyShell(host.id, cmd, timeoutMs = 15_000), defaultTag = "${os.label}/$source")
    }

    suspend fun inspectPcDeepInfo(host: PcHostInfo): String = withContext(Dispatchers.IO) {
        val structured = callPcDebugOrNull(host.id, "os_info")
        if (structured != null && structured.optString("summary").isNotBlank()) {
            return@withContext DebugRedactor.redact(structured.optString("summary"), 6000)
        }
        val os = DebugOsKind.fromRaw(host.os)
        val cmd = when (os) {
            DebugOsKind.WINDOWS -> "powershell -NoProfile -Command \"Get-CimInstance Win32_OperatingSystem | Select-Object Caption,Version,OSArchitecture,LastBootUpTime | Format-List; wsl -l -v 2>\$null; nvidia-smi --query-gpu=name,temperature.gpu,utilization.gpu,memory.used,memory.total --format=csv,noheader 2>\$null\""
            DebugOsKind.MACOS -> "sw_vers && uname -m && pmset -g batt 2>/dev/null && xcode-select -p 2>/dev/null && brew --version 2>/dev/null | head -n 2"
            else -> "cat /etc/os-release 2>/dev/null | head -n 6; uname -a; df -h /; nvidia-smi --query-gpu=name,temperature.gpu,utilization.gpu,memory.used,memory.total --format=csv,noheader 2>/dev/null || true"
        }
        val raw = runCatching { runPcReadOnlyShell(host.id, cmd) }.getOrElse { err ->
            val info = app.computerUse.getSystemInfo(host.id)
            "主机: ${info.hostname}\n系统: ${info.platform} (${info.arch})\nCPU: ${info.cpus} 核 · 显示器: ${info.monitors.size}\n用户: ${info.user}\n(只读详情回退原因: ${err.message})"
        }
        DebugRedactor.redact(raw, 6000)
    }

    suspend fun listPcContainers(host: PcHostInfo): List<DebugContainerInfo> = withContext(Dispatchers.IO) {
        val structured = callPcDebugOrNull(host.id, "containers")
        if (structured != null && structured.has("containers")) {
            return@withContext structured.arr("containers").objects().map { o ->
                DebugContainerInfo(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    image = o.optString("image"),
                    status = o.optString("status"),
                    ports = o.optString("ports"),
                )
            }
        }
        val out = runCatching {
            runPcReadOnlyShell(host.id, "docker ps -a --format \"{{.ID}}\t{{.Names}}\t{{.Image}}\t{{.Status}}\t{{.Ports}}\"")
        }.getOrDefault("")
        parseContainers(out)
    }

    suspend fun inspectPcWindowsAndUi(host: PcHostInfo): Pair<String, List<DebugUiNodeItem>> = withContext(Dispatchers.IO) {
        val windows = runCatching { app.computerUse.listWindows(host.id) }.getOrDefault(emptyList())
        val ui = runCatching {
            app.runtime.hubRequest(
                "computerUse/execute",
                jsonOf("action" to "ui_tree", "params" to jsonOf("hostId" to host.id, "maxNodes" to 100)),
                timeoutMs = 15_000,
            )
        }.getOrNull()
        val nodes = ui?.optJSONArray("nodes")?.objects()?.mapIndexed { idx, o ->
            DebugUiNodeItem(
                index = idx,
                depth = o.optInt("depth", 0),
                className = o.optString("role", o.optString("controlType", "Node")),
                text = o.optString("name", o.optString("title")),
                desc = o.optString("value"),
                bounds = o.optString("bounds"),
                clickable = o.optBoolean("clickable", true),
            )
        }.orEmpty()
        val header = buildString {
            appendLine("打开窗口 (${windows.size})：")
            windows.take(15).forEach { w ->
                appendLine("- [${if (w.active) "活跃" else "后台"}] ${w.title} (${w.process})")
            }
        }
        header to nodes
    }

    suspend fun runPcBrowserCdp(host: PcHostInfo, action: String, expression: String = ""): String = withContext(Dispatchers.IO) {
        check(app.runtime.hubAvailable) { "请先启动机内运行环境" }
        val params = jsonOf("hostId" to host.id, "action" to action)
        if (expression.isNotBlank()) params.put("expression", expression)
        val res = app.runtime.hubRequest(
            "computerUse/execute",
            jsonOf("action" to "browser", "params" to params),
            timeoutMs = 18_000,
        )
        DebugRedactor.redact(res.toString(2), 5000)
    }

    // =========================================================================
    // 3. 无代理远程 SSH 主机（自动适配 Linux / macOS / BSD / Windows OpenSSH）
    // =========================================================================

    suspend fun detectSshOs(host: SshHostConfig): DebugOsKind = withContext(Dispatchers.IO) {
        sshDetectedOs[host.id]?.let { return@withContext it }
        val res = runCatching {
            app.envSsh.execSshCommand(host, "uname -s 2>/dev/null || ver 2>nul")
        }.getOrNull()
        val kind = DebugOsKind.fromRaw(res?.stdout)
        if (kind != DebugOsKind.UNKNOWN) sshDetectedOs[host.id] = kind
        kind
    }

    suspend fun collectSshMetrics(host: SshHostConfig, targetId: String): DebugMetricSnapshot = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val os = detectSshOs(host)
        val rttMs = (System.nanoTime() - t0) / 1_000_000L
        val cmd = when (os) {
            DebugOsKind.WINDOWS -> "powershell -NoProfile -Command \"\$os=Get-CimInstance Win32_OperatingSystem; \$tot=[math]::Round(\$os.TotalVisibleMemorySize/1024); \$free=[math]::Round(\$os.FreePhysicalMemory/1024); Write-Output \\\"MEM=\$tot,\$free\\\"; hostname\""
            DebugOsKind.MACOS -> "echo HOST=\$(hostname); sysctl -n vm.loadavg 2>/dev/null; vm_stat 2>/dev/null | head -n 6; df -h / | tail -n 1"
            else -> "echo HOST=\$(hostname); echo LOAD=\$(cat /proc/loadavg 2>/dev/null | awk '{print \$1\" \"\$2\" \"\$3}'); free -m 2>/dev/null | awk '/Mem:/ {print \"MEM=\"\$2\",\"\$3}'; df -h / 2>/dev/null | tail -n 1"
        }
        val res = app.envSsh.execSshCommand(host, cmd)
        val out = res.stdout
        val load = Regex("LOAD=([^\\n]+)").find(out)?.groupValues?.get(1)?.trim().orEmpty()
        val memM = Regex("MEM=(\\d+),(\\d+)").find(out)
        val memTotal = memM?.groupValues?.get(1)?.toLongOrNull()
        val memSecond = memM?.groupValues?.get(2)?.toLongOrNull()
        val memUsed = if (memTotal != null && memSecond != null) {
            if (os == DebugOsKind.WINDOWS) (memTotal - memSecond).coerceAtLeast(0L) else memSecond
        } else null
        val diskLine = out.lines().lastOrNull { it.contains("%") }.orEmpty().trim()
        val hostLabel = host.name.ifBlank { host.alias.ifBlank { host.host } }
        val cards = listOf(
            DebugMetricCard("SSH 连通", "${rttMs} ms", "${host.user}@${host.host}:${host.port}", if (res.exitCode == 0) "ok" else "warn"),
            DebugMetricCard("远端系统", os.label, hostLabel, "accent"),
            DebugMetricCard("内存占用", if (memUsed != null && memTotal != null) "$memUsed/$memTotal MB" else "查看详情", if (load.isNotBlank()) "Load $load" else "", "neutral"),
            DebugMetricCard("根分区", diskLine.split(Regex("\\s+")).getOrNull(4) ?: "-", diskLine.take(40), "neutral"),
        )
        DebugMetricSnapshot(
            timestampMs = System.currentTimeMillis(),
            targetId = targetId,
            cards = cards,
            memUsedMb = memUsed,
            memTotalMb = memTotal,
            rawSummary = DebugRedactor.redact(out, 1500),
        )
    }

    suspend fun runSshHealthCheck(host: SshHostConfig): List<DebugHealthCheckItem> = withContext(Dispatchers.IO) {
        val test = app.envSsh.testSshHost(host)
        val hostLabel = host.name.ifBlank { host.alias.ifBlank { host.host } }
        val out = mutableListOf(
            DebugHealthCheckItem(
                category = "SSH 连通",
                title = "$hostLabel (${host.host}:${host.port})",
                status = if (test.ok) DebugCheckStatus.OK else DebugCheckStatus.FAIL,
                summary = if (test.ok) "连接正常 · ${test.latencyMs}ms" else (test.error.ifBlank { "连接失败" }),
                detail = test.remoteInfo,
            ),
        )
        if (test.ok) {
            val os = detectSshOs(host)
            out += DebugHealthCheckItem("远端系统", "操作系统探测", DebugCheckStatus.INFO, os.label)
        }
        out
    }

    suspend fun listSshProcesses(host: SshHostConfig, query: String = ""): List<DebugProcessInfo> = withContext(Dispatchers.IO) {
        val os = detectSshOs(host)
        val cmd = if (os == DebugOsKind.WINDOWS) {
            "powershell -NoProfile -Command \"Get-Process | Sort-Object WorkingSet64 -Descending | Select-Object -First 80 | ForEach-Object { '' + \$_.Id + ' 0 win 0 ' + [math]::Round(\$_.WorkingSet64/1024) + ' ' + \$_.ProcessName + ' ' + \$_.ProcessName }\""
        } else {
            "ps -eo pid,ppid,user,%cpu,rss,comm,args --sort=-rss 2>/dev/null | head -n 90 || ps -eo pid,ppid,user,%cpu,rss,comm,args | head -n 90"
        }
        val res = app.envSsh.execSshCommand(host, cmd)
        val all = DebugParsers.parseUnixPs(res.stdout)
        val q = query.trim()
        val filtered = if (q.isEmpty()) all else all.filter {
            it.name.contains(q, ignoreCase = true) || it.command.contains(q, ignoreCase = true) || it.pid.toString() == q
        }
        filtered.sortedByDescending { it.memMb }.take(100)
    }

    suspend fun listSshPorts(host: SshHostConfig): List<DebugPortInfo> = withContext(Dispatchers.IO) {
        val os = detectSshOs(host)
        val cmd = when (os) {
            DebugOsKind.WINDOWS -> "netstat -ano"
            DebugOsKind.MACOS -> "lsof -nP -iTCP -sTCP:LISTEN"
            else -> "ss -tulpn 2>/dev/null || netstat -tulpn 2>/dev/null"
        }
        val out = app.envSsh.execSshCommand(host, cmd).stdout
        when (os) {
            DebugOsKind.WINDOWS -> DebugParsers.parseWindowsNetstat(out)
            DebugOsKind.MACOS -> DebugParsers.parseLsofPorts(out)
            else -> DebugParsers.parseSsPorts(out)
        }
    }

    suspend fun listSshServices(host: SshHostConfig): List<DebugServiceInfo> = withContext(Dispatchers.IO) {
        val os = detectSshOs(host)
        val cmd = when (os) {
            DebugOsKind.WINDOWS -> "powershell -NoProfile -Command \"Get-Service | Select-Object -First 80 | ForEach-Object { \$_.Name + \\\"`t\\\" + \$_.Status + \\\"`t\\\" + \$_.StartType + \\\"`t\\\" + \$_.DisplayName }\""
            DebugOsKind.MACOS -> "launchctl list | head -n 80"
            else -> "systemctl list-units --type=service --no-pager --no-legend 2>/dev/null | head -n 80"
        }
        val out = app.envSsh.execSshCommand(host, cmd).stdout
        when (os) {
            DebugOsKind.WINDOWS -> DebugParsers.parseWindowsServices(out)
            DebugOsKind.MACOS -> DebugParsers.parseLaunchctlServices(out)
            else -> DebugParsers.parseSystemdServices(out)
        }
    }

    suspend fun readSshLogs(host: SshHostConfig, source: String = "journal", lines: Int = 120): List<DebugLogEntry> = withContext(Dispatchers.IO) {
        val safeLines = lines.coerceIn(20, 300)
        val os = detectSshOs(host)
        val cmd = when {
            os == DebugOsKind.WINDOWS -> "powershell -NoProfile -Command \"Get-WinEvent -LogName System -MaxEvents $safeLines | ForEach-Object { \$_.TimeCreated.ToString('MM-dd HH:mm:ss') + ' [' + \$_.LevelDisplayName + '] ' + (\$_.Message -replace '\\r?\\n',' ') }\""
            os == DebugOsKind.MACOS -> "log show --last 10m --style compact 2>/dev/null | tail -n $safeLines"
            source == "dmesg" -> "dmesg 2>/dev/null | tail -n $safeLines"
            else -> "journalctl -n $safeLines --no-pager 2>/dev/null || tail -n $safeLines /var/log/syslog /var/log/messages 2>/dev/null"
        }
        val out = app.envSsh.execSshCommand(host, cmd).stdout
        val hostLabel = host.name.ifBlank { host.alias.ifBlank { host.host } }
        DebugParsers.parseGenericLogs(out, defaultTag = "$hostLabel/$source")
    }

    suspend fun listSshContainers(host: SshHostConfig): List<DebugContainerInfo> = withContext(Dispatchers.IO) {
        val cmd = "docker ps -a --format '{{.ID}}\t{{.Names}}\t{{.Image}}\t{{.Status}}\t{{.Ports}}' 2>/dev/null || podman ps -a --format '{{.ID}}\t{{.Names}}\t{{.Image}}\t{{.Status}}\t{{.Ports}}' 2>/dev/null"
        parseContainers(app.envSsh.execSshCommand(host, cmd).stdout)
    }

    suspend fun inspectSshDeepInfo(host: SshHostConfig): String = withContext(Dispatchers.IO) {
        val os = detectSshOs(host)
        val cmd = when (os) {
            DebugOsKind.WINDOWS -> "powershell -NoProfile -Command \"Get-CimInstance Win32_OperatingSystem | Select-Object Caption,Version,OSArchitecture | Format-List; ipconfig\""
            DebugOsKind.MACOS -> "sw_vers && uname -a && df -h / && pmset -g batt 2>/dev/null"
            else -> "cat /etc/os-release 2>/dev/null | head -n 8; uname -a; df -h /; nvidia-smi --query-gpu=name,temperature.gpu,utilization.gpu,memory.used,memory.total --format=csv,noheader 2>/dev/null || true"
        }
        DebugRedactor.redact(app.envSsh.execSshCommand(host, cmd).stdout, 6000)
    }

    private fun parseContainers(raw: String): List<DebugContainerInfo> {
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val p = line.split('\t')
            if (p.size < 4) return@mapNotNull null
            DebugContainerInfo(
                id = p[0].trim(),
                name = p[1].trim(),
                image = p[2].trim(),
                status = p[3].trim(),
                ports = p.getOrNull(4)?.trim().orEmpty(),
            )
        }.toList()
    }

    private fun formatUptime(sec: Long): String {
        if (sec <= 0) return "-"
        val d = sec / 86400
        val h = (sec % 86400) / 3600
        val m = (sec % 3600) / 60
        return when {
            d > 0 -> "${d}天${h}小时"
            h > 0 -> "${h}小时${m}分"
            else -> "${m}分"
        }
    }
}
