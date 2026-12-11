package com.galiais.agent.engine.debug

import android.os.Build
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.PcHostInfo
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.SshHostConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 跨系统调试工具箱总控仓库：
 * - 统一管理 Android 宿主 / 机内 Linux VM / 已配对电脑 (Windows·macOS·Linux) / SSH 主机的目标目录与权限能力集；
 * - 所有采集均为按需触发，页面离开自动停止，保证 0 后台耗电；
 * - 写入/变更动作强制要求确认 + 目标权限校验，敏感信息自动脱敏。
 */
class DebugToolboxRepository(private val app: GaliaisApplication) {
    private val android = DebugAndroidCollector(app)
    private val multiOs = DebugMultiOsExecutor(app)
    private val networkLab = DebugNetworkLab(app, multiOs)

    fun buildTargets(): List<DebugTarget> {
        val out = mutableListOf<DebugTarget>()
        val settings = app.settings.state.value
        val rt = app.runtime.snapshot.value
        val mobile = app.mobileUse.status.value

        // 1. 本机 Android 宿主
        val shizukuReady = mobile.shizukuAlive && mobile.shizukuGranted
        val androidPriv = when {
            mobile.rootAvailable -> DebugPrivilegeLevel.ROOT
            shizukuReady -> DebugPrivilegeLevel.SHIZUKU
            mobile.accessibilityConnected -> DebugPrivilegeLevel.ACCESSIBILITY
            else -> DebugPrivilegeLevel.SANDBOX
        }
        val androidCaps = buildSet {
            add(DebugCapability.HEALTH_CHECK)
            add(DebugCapability.LIVE_METRICS)
            add(DebugCapability.LIVE_LOGS)
            add(DebugCapability.PROCESSES)
            add(DebugCapability.SERVICES)
            add(DebugCapability.PORTS)
            add(DebugCapability.NETWORK_DIAG)
            add(DebugCapability.PACKAGES_APPS)
            add(DebugCapability.SYSTEM_PROPS)
            add(DebugCapability.AGENT_WIRETAP)
            add(DebugCapability.STORAGE_CACHE)
            add(DebugCapability.QUICK_SHELL)
            if (mobile.accessibilityConnected || mobile.rootAvailable || shizukuReady) {
                add(DebugCapability.UI_INSPECTOR)
            }
        }
        out += DebugTarget(
            id = "android-host",
            title = "手机本机",
            subtitle = "Android ${Build.VERSION.RELEASE} · ${androidPriv.label}",
            kind = DebugTargetKind.ANDROID_HOST,
            osKind = DebugOsKind.ANDROID,
            privilege = androidPriv,
            capabilities = androidCaps,
            online = true,
        )

        // 2. 机内 Linux 运行环境
        val vmMode = if (settings.effectiveRuntimeMode == RUNTIME_MODE_PROOT) "PRoot" else "Root"
        out += DebugTarget(
            id = "linux-vm",
            title = "机内 Linux",
            subtitle = "$vmMode · ${if (rt.ready) "运行中" else rt.message}",
            kind = DebugTargetKind.LINUX_VM,
            osKind = DebugOsKind.LINUX_VM,
            privilege = if (vmMode == "Root") DebugPrivilegeLevel.ROOT else DebugPrivilegeLevel.SANDBOX,
            capabilities = setOf(
                DebugCapability.HEALTH_CHECK,
                DebugCapability.LIVE_METRICS,
                DebugCapability.LIVE_LOGS,
                DebugCapability.PROCESSES,
                DebugCapability.PORTS,
                DebugCapability.NETWORK_DIAG,
                DebugCapability.SYSTEM_PROPS,
                DebugCapability.AGENT_WIRETAP,
                DebugCapability.QUICK_SHELL,
            ),
            online = rt.ready && app.runtime.hubAvailable,
        )

        // 3. 所有已配对电脑（Windows / macOS / Linux）
        val pings = app.computerUse.pings.value
        app.computerUse.hosts.value.forEach { host: PcHostInfo ->
            val ping = pings[host.id]
            val osKind = DebugOsKind.fromRaw(ping?.platform?.ifBlank { host.os } ?: host.os)
            val priv = when (host.permissionLevel) {
                "admin" -> DebugPrivilegeLevel.PC_ADMIN
                "operate" -> DebugPrivilegeLevel.PC_OPERATE
                else -> DebugPrivilegeLevel.PC_OBSERVE
            }
            out += DebugTarget(
                id = "pc:${host.id}",
                title = host.name.ifBlank { host.id },
                subtitle = "${osKind.label} · ${host.transportLabel}",
                kind = DebugTargetKind.PC_AGENT,
                osKind = osKind,
                privilege = priv,
                capabilities = setOf(
                    DebugCapability.HEALTH_CHECK,
                    DebugCapability.LIVE_METRICS,
                    DebugCapability.LIVE_LOGS,
                    DebugCapability.PROCESSES,
                    DebugCapability.SERVICES,
                    DebugCapability.PORTS,
                    DebugCapability.NETWORK_DIAG,
                    DebugCapability.UI_INSPECTOR,
                    DebugCapability.SYSTEM_PROPS,
                    DebugCapability.BROWSER_CDP,
                    DebugCapability.CONTAINERS,
                ),
                online = ping?.ok ?: rt.ready,
                latencyMs = ping?.latencyMs?.takeIf { it > 0 }?.toLong(),
                pcHost = host,
            )
        }

        // 4. 所有已保存 SSH 主机（支持无代理 Linux / macOS / BSD / Windows OpenSSH）
        app.envSsh.sshHosts.value.forEach { ssh: SshHostConfig ->
            val name = ssh.name.ifBlank { ssh.alias.ifBlank { ssh.host } }
            out += DebugTarget(
                id = "ssh:${ssh.id}",
                title = name,
                subtitle = "SSH · ${ssh.user}@${ssh.host}:${ssh.port}",
                kind = DebugTargetKind.SSH_HOST,
                osKind = DebugOsKind.LINUX,
                privilege = DebugPrivilegeLevel.SSH_USER,
                capabilities = setOf(
                    DebugCapability.HEALTH_CHECK,
                    DebugCapability.LIVE_METRICS,
                    DebugCapability.LIVE_LOGS,
                    DebugCapability.PROCESSES,
                    DebugCapability.SERVICES,
                    DebugCapability.PORTS,
                    DebugCapability.NETWORK_DIAG,
                    DebugCapability.SYSTEM_PROPS,
                    DebugCapability.CONTAINERS,
                    DebugCapability.QUICK_SHELL,
                ),
                online = true,
                sshHost = ssh,
            )
        }
        return out
    }

    fun collectAndroidMetricsSync(): DebugMetricSnapshot = android.collectMetrics()

    suspend fun collectMetrics(target: DebugTarget): DebugMetricSnapshot = when (target.kind) {
        DebugTargetKind.ANDROID_HOST -> withContext(Dispatchers.IO) { android.collectMetrics(target.id) }
        DebugTargetKind.LINUX_VM -> multiOs.collectVmMetrics(target.id)
        DebugTargetKind.PC_AGENT -> multiOs.collectPcMetrics(requireNotNull(target.pcHost), target.id)
        DebugTargetKind.SSH_HOST -> multiOs.collectSshMetrics(requireNotNull(target.sshHost), target.id)
    }

    suspend fun runHealthCheck(target: DebugTarget): List<DebugHealthCheckItem> = when (target.kind) {
        DebugTargetKind.ANDROID_HOST, DebugTargetKind.LINUX_VM -> android.runHealthCheck()
        DebugTargetKind.PC_AGENT -> multiOs.runPcHealthCheck(requireNotNull(target.pcHost))
        DebugTargetKind.SSH_HOST -> multiOs.runSshHealthCheck(requireNotNull(target.sshHost))
    }

    fun logSourcesFor(target: DebugTarget): List<Pair<String, String>> = when (target.kind) {
        DebugTargetKind.ANDROID_HOST -> listOf(
            "app_logcat" to "本应用 Logcat",
            "system_logcat" to "全系统 Logcat",
            "crash_logcat" to "崩溃缓冲",
            "dmesg" to "内核 dmesg",
        )
        DebugTargetKind.LINUX_VM -> listOf(
            "agent-hub" to "Agent Hub",
            "gateway" to "协议网关",
            "self-build" to "本机构建",
            "plugin" to "插件内核",
        )
        DebugTargetKind.PC_AGENT -> when (target.osKind) {
            DebugOsKind.WINDOWS -> listOf("system" to "Windows System", "application" to "Application")
            DebugOsKind.MACOS -> listOf("system" to "Unified Log (10m)")
            else -> listOf("system" to "journalctl / syslog", "dmesg" to "内核 dmesg")
        }
        DebugTargetKind.SSH_HOST -> listOf("journal" to "系统日志", "dmesg" to "内核 dmesg")
    }

    suspend fun readLogs(target: DebugTarget, source: String, lines: Int = 200): List<DebugLogEntry> = when (target.kind) {
        DebugTargetKind.ANDROID_HOST -> android.readLogs(source, lines)
        DebugTargetKind.LINUX_VM -> multiOs.readVmLogs(source, lines)
        DebugTargetKind.PC_AGENT -> multiOs.readPcLogs(requireNotNull(target.pcHost), source, lines)
        DebugTargetKind.SSH_HOST -> multiOs.readSshLogs(requireNotNull(target.sshHost), source, lines)
    }

    suspend fun listProcesses(target: DebugTarget, query: String = ""): List<DebugProcessInfo> = when (target.kind) {
        DebugTargetKind.ANDROID_HOST -> android.listProcesses(query)
        DebugTargetKind.LINUX_VM -> multiOs.listVmProcesses(query)
        DebugTargetKind.PC_AGENT -> multiOs.listPcProcesses(requireNotNull(target.pcHost), query)
        DebugTargetKind.SSH_HOST -> multiOs.listSshProcesses(requireNotNull(target.sshHost), query)
    }

    suspend fun killProcess(target: DebugTarget, pid: Int): String {
        require(pid > 1) { "禁止终止系统关键进程 PID=$pid" }
        return when (target.kind) {
            DebugTargetKind.ANDROID_HOST -> {
                val res = app.mobileUse.runDebugPrivilegedCommand("kill -TERM $pid", timeoutSec = 6, mutating = true)
                    ?: throw IllegalStateException("终止 Android 进程需要 Shizuku 或 Root 权限")
                check(res.exitCode == 0) { "终止失败：${res.stdout}" }
                "已发送 SIGTERM 至 PID=$pid"
            }
            DebugTargetKind.PC_AGENT -> multiOs.killPcProcess(requireNotNull(target.pcHost), pid)
            DebugTargetKind.SSH_HOST -> {
                val res = app.envSsh.execSshCommand(requireNotNull(target.sshHost), "kill -TERM $pid")
                check(res.exitCode == 0) { "远端终止失败：${res.stderr.ifBlank { res.stdout }}" }
                "已向远端进程 PID=$pid 发送 SIGTERM"
            }
            DebugTargetKind.LINUX_VM -> throw IllegalStateException("机内 Linux 进程请在终端或运行环境页面管理")
        }
    }

    suspend fun listPorts(target: DebugTarget): List<DebugPortInfo> = when (target.kind) {
        DebugTargetKind.ANDROID_HOST -> android.listPorts()
        DebugTargetKind.LINUX_VM -> multiOs.listVmPorts()
        DebugTargetKind.PC_AGENT -> multiOs.listPcPorts(requireNotNull(target.pcHost))
        DebugTargetKind.SSH_HOST -> multiOs.listSshPorts(requireNotNull(target.sshHost))
    }

    suspend fun listServices(target: DebugTarget): List<DebugServiceInfo> = when (target.kind) {
        DebugTargetKind.ANDROID_HOST -> android.listServices()
        DebugTargetKind.PC_AGENT -> multiOs.listPcServices(requireNotNull(target.pcHost))
        DebugTargetKind.SSH_HOST -> multiOs.listSshServices(requireNotNull(target.sshHost))
        DebugTargetKind.LINUX_VM -> emptyList()
    }

    suspend fun runNetworkTool(tool: String, input: String, target: DebugTarget): DebugNetworkResult = when (tool) {
        "dns" -> networkLab.runDnsLookup(input, target)
        "tcp" -> networkLab.runTcpProbe(input, target)
        "tls" -> networkLab.runTlsInspect(input, target)
        else -> networkLab.runHttpProbe(input, method = "GET", target = target)
    }

    suspend fun probeProviders(target: DebugTarget): List<DebugNetworkResult> = networkLab.probeConfiguredProviders(target)

    suspend fun listAndroidProps(query: String = ""): List<DebugPropItem> = android.listSystemProps(query)
    suspend fun listAndroidApps(includeSystem: Boolean, query: String = ""): List<DebugAppPackageInfo> =
        android.listInstalledApps(includeSystem, query)
    suspend fun forceStopAndroidApp(packageName: String): String = android.forceStopApp(packageName)
    suspend fun inspectAndroidDisplayAndAdb(): String = android.inspectDisplayAndAdb()
    suspend fun resetAndroidDisplay(): String = android.resetDisplayOverride()
    suspend fun inspectCacheBuckets(): List<DebugCacheBucket> = android.inspectCacheBuckets()
    suspend fun clearCacheBucket(bucketId: String): Long = android.clearCacheBucket(bucketId)

    suspend fun inspectUiTree(target: DebugTarget): Pair<String, List<DebugUiNodeItem>> = when (target.kind) {
        DebugTargetKind.ANDROID_HOST -> android.dumpUiTree()
        DebugTargetKind.PC_AGENT -> multiOs.inspectPcWindowsAndUi(requireNotNull(target.pcHost))
        else -> "当前目标不支持界面层级树" to emptyList()
    }

    suspend fun inspectDeepInfo(target: DebugTarget): String = when (target.kind) {
        DebugTargetKind.ANDROID_HOST -> android.inspectDisplayAndAdb()
        DebugTargetKind.LINUX_VM -> multiOs.inspectVmDeepInfo()
        DebugTargetKind.PC_AGENT -> multiOs.inspectPcDeepInfo(requireNotNull(target.pcHost))
        DebugTargetKind.SSH_HOST -> multiOs.inspectSshDeepInfo(requireNotNull(target.sshHost))
    }

    suspend fun listContainers(target: DebugTarget): List<DebugContainerInfo> = when (target.kind) {
        DebugTargetKind.PC_AGENT -> multiOs.listPcContainers(requireNotNull(target.pcHost))
        DebugTargetKind.SSH_HOST -> multiOs.listSshContainers(requireNotNull(target.sshHost))
        else -> emptyList()
    }

    suspend fun runPcBrowserCdp(target: DebugTarget, action: String, expression: String = ""): String {
        val host = requireNotNull(target.pcHost) { "请先选择一个已配对的电脑目标" }
        return multiOs.runPcBrowserCdp(host, action, expression)
    }

    fun buildDiagnosticReport(
        target: DebugTarget,
        checks: List<DebugHealthCheckItem>,
        metrics: DebugMetricSnapshot?,
        logs: List<DebugLogEntry>,
        extraNotes: String = "",
    ): String = DebugParsers.formatDiagnosticMarkdown(
        target = target,
        checks = checks,
        metrics = metrics,
        recentLogs = logs,
        wiretap = DebugWiretap.entriesFlow.value,
        extraNotes = extraNotes,
    )
}
