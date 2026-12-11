package com.galiais.agent.engine.debug

import android.app.ActivityManager
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.Environment
import android.os.PowerManager
import android.os.Process
import android.os.StatFs
import android.provider.Settings
import com.galiais.agent.BuildConfig
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.arr
import com.galiais.agent.engine.jsonOf
import com.galiais.agent.engine.str
import com.galiais.agent.ui.SmartRefreshRateController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.Locale

/**
 * Android 宿主手机全栈调试采集器：
 * - 无特权即可采集：电池电流/功率/温度、刷新率与动画档位、JVM/Native 内存、磁盘、权限矩阵、本进程 logcat、已装应用、本地缓存；
 * - 具备无障碍 / Shizuku / Root 时自动解锁：全系统 logcat & dmesg、系统进程与服务、监听端口、UI 层级树、getprop、wm size/density。
 */
internal class DebugAndroidCollector(private val app: GaliaisApplication) {

    fun collectMetrics(targetId: String = "android-host"): DebugMetricSnapshot {
        val batIntent = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
        val status = batIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = batIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val tempC = (batIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        val voltageMv = batIntent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0

        val bm = app.getSystemService(BatteryManager::class.java)
        val rawCurrent = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: Int.MIN_VALUE
        val currentMa: Float? = if (rawCurrent != Int.MIN_VALUE && rawCurrent != 0) {
            if (kotlin.math.abs(rawCurrent) > 10_000) rawCurrent / 1000f else rawCurrent.toFloat()
        } else null
        val absMa = currentMa?.let { kotlin.math.abs(it) }
        val powerW = if (absMa != null && voltageMv > 0) (absMa * (voltageMv / 1000f) / 1000f) else null

        val am = app.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(mi)
        val totalMb = mi.totalMem / (1024L * 1024L)
        val availMb = mi.availMem / (1024L * 1024L)
        val usedMb = (totalMb - availMb).coerceAtLeast(0L)
        val jvmUsedMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024L * 1024L)
        val nativeMb = Debug.getNativeHeapAllocatedSize() / (1024L * 1024L)

        val refreshDiag = SmartRefreshRateController.diagnostics()
        val tierLabel = when (refreshDiag.tier.name) {
            "INTERACTIVE_HIGH" -> "高刷交互"
            "CONTENT_SMOOTH" -> "60Hz 流式"
            "AMBIENT_LOW" -> "30Hz 常驻"
            else -> "0 FPS 静止"
        }

        val stat = StatFs(Environment.getDataDirectory().absolutePath)
        val freeGb = stat.availableBytes / (1024.0 * 1024.0 * 1024.0)

        val currentText = when {
            absMa == null -> "未知"
            charging -> "+%.0f mA".format(Locale.US, absMa)
            else -> "-%.0f mA".format(Locale.US, absMa)
        }
        val powerSub = buildString {
            if (powerW != null) append("%.2fW · ".format(Locale.US, powerW))
            append("%.1f°C · ".format(Locale.US, tempC))
            append(
                when {
                    status == BatteryManager.BATTERY_STATUS_FULL -> "已充满"
                    charging -> "充电中"
                    plugged > 0 -> "外接电源/未充"
                    else -> "电池供电"
                },
            )
        }

        val cards = listOf(
            DebugMetricCard(
                label = "充放电电流",
                value = currentText,
                sub = powerSub,
                accentTone = when {
                    tempC >= 43f -> "danger"
                    charging -> "ok"
                    absMa != null && absMa >= 900f -> "warn"
                    else -> "neutral"
                },
            ),
            DebugMetricCard(
                label = "刷新率档位",
                value = tierLabel,
                sub = "动画订阅:${if (refreshDiag.hasAmbientSubscribers) "活跃" else "空闲"} · 聚焦:${if (refreshDiag.windowFocused) "是" else "否"}",
                accentTone = if (refreshDiag.tier.name == "IDLE") "ok" else "accent",
            ),
            DebugMetricCard(
                label = "内存占用",
                value = "${usedMb}/${totalMb} MB",
                sub = "App JVM ${jvmUsedMb}M · Native ${nativeMb}M",
                accentTone = if (mi.lowMemory) "danger" else "neutral",
            ),
            DebugMetricCard(
                label = "电量与存储",
                value = "${pct.coerceAtLeast(0)}%",
                sub = "可用存储 %.1f GB".format(Locale.US, freeGb),
                accentTone = if (freeGb < 2.0) "warn" else "ok",
            ),
        )

        return DebugMetricSnapshot(
            timestampMs = System.currentTimeMillis(),
            targetId = targetId,
            cards = cards,
            batteryCurrentMa = if (absMa != null) (if (charging) absMa else -absMa) else null,
            batteryPowerW = powerW,
            batteryTempC = tempC,
            batteryPercent = pct,
            batteryCharging = charging,
            refreshTier = tierLabel,
            memUsedMb = usedMb,
            memTotalMb = totalMb,
            rawSummary = "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ABI ${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}",
        )
    }

    suspend fun runHealthCheck(): List<DebugHealthCheckItem> = withContext(Dispatchers.IO) {
        val out = mutableListOf<DebugHealthCheckItem>()
        val settings = app.settings.state.value
        val activeMode = settings.effectiveRuntimeMode
        val isProot = activeMode == RUNTIME_MODE_PROOT
        val runtimeSnap = app.runtime.snapshot.value
        val env = app.runtime.environment.value
        val mobile = app.mobileUse.refreshStatus()

        // 1. 宿主设备与电源/保活状态
        val pm = app.getSystemService(PowerManager::class.java)
        val ignoringDoze = pm?.isIgnoringBatteryOptimizations(app.packageName) == true
        out += DebugHealthCheckItem(
            category = "Android 宿主",
            title = "设备与版本",
            status = DebugCheckStatus.INFO,
            summary = "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            detail = "Solbraid ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · Fork ${BuildConfig.FORK_VERSION_NAME} (${BuildConfig.FORK_VERSION_CODE}) · ABI ${Build.SUPPORTED_ABIS.joinToString()}",
        )
        out += DebugHealthCheckItem(
            category = "Android 宿主",
            title = "电池优化白名单 (Doze)",
            status = if (ignoringDoze) DebugCheckStatus.OK else DebugCheckStatus.WARN,
            summary = if (ignoringDoze) "已豁免电池优化，后台任务更稳定" else "受系统 Doze 限制，熄屏长任务可能被挂起",
            actionHint = if (ignoringDoze) null else "建议在系统电池设置中设为「无限制」",
        )

        val stat = StatFs(Environment.getDataDirectory().absolutePath)
        val freeBytes = stat.availableBytes
        val freeGb = freeBytes / (1024.0 * 1024.0 * 1024.0)
        out += DebugHealthCheckItem(
            category = "Android 宿主",
            title = "设备可用存储",
            status = when {
                freeGb < 1.0 -> DebugCheckStatus.FAIL
                freeGb < 3.0 -> DebugCheckStatus.WARN
                else -> DebugCheckStatus.OK
            },
            summary = "剩余 %.2f GB".format(Locale.US, freeGb),
        )

        // 2. 特权与操控权限矩阵
        val privSummary = buildList {
            if (mobile.rootAvailable) add("Root")
            if (mobile.shizukuAlive && mobile.shizukuGranted) add("Shizuku")
            if (mobile.accessibilityConnected) add("无障碍")
            if (Settings.System.canWrite(app)) add("写系统设置")
        }
        val shizukuReady = mobile.shizukuAlive && mobile.shizukuGranted
        out += DebugHealthCheckItem(
            category = "权限矩阵",
            title = "Android 深度调试能力",
            status = if (mobile.rootAvailable || shizukuReady) DebugCheckStatus.OK else DebugCheckStatus.INFO,
            summary = if (privSummary.isEmpty()) "纯沙盒只读模式（本 App 内全功能可用）" else "已就绪：${privSummary.joinToString(" · ")}",
            actionHint = if (!mobile.rootAvailable && !shizukuReady) "授权 Shizuku 或 Root 可解锁全系统 logcat / dmesg / 进程 / 端口与包管理" else null,
        )

        // Android 12+ 幻影进程检测（有 Root/Shizuku 时检测真实值）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (mobile.rootAvailable || shizukuReady)) {
            val res = runCatching {
                app.mobileUse.runDebugPrivilegedCommand("device_config get activity_manager max_phantom_processes", timeoutSec = 5)
            }.getOrNull()
            val raw = res?.stdout?.trim().orEmpty()
            val limit = raw.toIntOrNull()
            val phantomOk = limit == null || limit >= 256 || raw.equals("null", ignoreCase = true)
            out += DebugHealthCheckItem(
                category = "Android 宿主",
                title = "幻影进程限制 (Android 12+)",
                status = if (phantomOk) DebugCheckStatus.OK else DebugCheckStatus.WARN,
                summary = if (raw.isBlank()) "未读取到上限" else "max_phantom_processes = $raw",
                actionHint = if (!phantomOk) "建议放宽上限，防止系统强杀机内 Linux / Agent 子进程" else null,
            )
        }

        // 3. 网络状态
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val netLabel = when {
            caps == null -> "离线"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "以太网"
            else -> "其他网络"
        }
        val hasVpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        out += DebugHealthCheckItem(
            category = "网络",
            title = "当前网络链路",
            status = if (caps != null) DebugCheckStatus.OK else DebugCheckStatus.FAIL,
            summary = if (hasVpn) "$netLabel · 已开启 VPN" else netLabel,
        )

        // 4. 机内运行环境 & 三大 Agent 通道
        out += DebugHealthCheckItem(
            category = "机内环境",
            title = if (isProot) "免 Root PRoot 运行环境" else "Root chroot 运行环境",
            status = when {
                runtimeSnap.ready && app.runtime.hubAvailable -> DebugCheckStatus.OK
                runtimeSnap.ready -> DebugCheckStatus.WARN
                else -> DebugCheckStatus.INFO
            },
            summary = when {
                runtimeSnap.ready && app.runtime.hubAvailable -> "运行中 · Agent Hub 在线"
                runtimeSnap.ready -> "运行中 · Agent Hub 异常"
                else -> "未启动（${runtimeSnap.message}）"
            },
            detail = "组件完整度：${if (env.fullyInstalled) "Ubuntu · Node 完整" else "部分待补齐"}",
        )

        if (runtimeSnap.ready) {
            runCatching { app.conversations.fetchProviderHealth() }.onSuccess { map ->
                val cool = map.values.sumOf { it.coolingCount }
                out += DebugHealthCheckItem(
                    category = "AI 引擎栈",
                    title = "本地协议网关",
                    status = if (cool == 0) DebugCheckStatus.OK else DebugCheckStatus.WARN,
                    summary = if (cool == 0) "在线 · ${map.size} 个服务商已挂载" else "在线 · $cool 个密钥冷却中",
                )
            }.onFailure { err ->
                out += DebugHealthCheckItem("AI 引擎栈", "本地协议网关", DebugCheckStatus.FAIL, "异常：${err.message}")
            }

            runCatching {
                app.runtime.requestObject(EngineKind.CLAUDE, "session/list", jsonOf("limit" to 1, "offset" to 0))
            }.onSuccess {
                out += DebugHealthCheckItem("AI 引擎栈", "Claude Code 桥接", DebugCheckStatus.OK, "在线就绪")
            }.onFailure { err ->
                out += DebugHealthCheckItem("AI 引擎栈", "Claude Code 桥接", DebugCheckStatus.FAIL, "异常：${err.message}")
            }

            runCatching {
                app.runtime.requestObject(EngineKind.CODEX, "thread/list", jsonOf("limit" to 1))
            }.onSuccess {
                out += DebugHealthCheckItem("AI 引擎栈", "Codex 通道", DebugCheckStatus.OK, "在线就绪")
            }.onFailure { err ->
                out += DebugHealthCheckItem("AI 引擎栈", "Codex 通道", DebugCheckStatus.FAIL, "异常：${err.message}")
            }

            if (app.runtime.hubAvailable) {
                runCatching {
                    app.runtime.hubRequest("agents/status", jsonOf("agentId" to "antigravity"), timeoutMs = 10_000)
                }.onSuccess { res ->
                    val st = res.arr("statuses").optJSONObject(0)
                    val ok = st?.optBoolean("installed") == true && st.str("error").isNullOrBlank()
                    out += DebugHealthCheckItem(
                        category = "AI 引擎栈",
                        title = "Antigravity (${settings.antigravityTransport.uppercase()})",
                        status = if (ok) DebugCheckStatus.OK else DebugCheckStatus.WARN,
                        summary = if (ok) "在线 · ${st.str("version") ?: "已就绪"}" else (st?.str("error") ?: "未就绪"),
                    )
                }.onFailure { err ->
                    out += DebugHealthCheckItem("AI 引擎栈", "Antigravity", DebugCheckStatus.FAIL, "异常：${err.message}")
                }
            }
        }
        out
    }

    suspend fun readLogs(source: String = "app_logcat", lines: Int = 220): List<DebugLogEntry> = withContext(Dispatchers.IO) {
        val safeLines = lines.coerceIn(20, 600)
        when (source) {
            "system_logcat" -> {
                val res = app.mobileUse.runDebugPrivilegedCommand("logcat -d -v threadtime -t $safeLines", timeoutSec = 10)
                if (res != null && res.stdout.isNotBlank()) return@withContext DebugParsers.parseLogcat(res.stdout)
                // 回退本进程 logcat
                DebugParsers.parseLogcat(execLocalCommand(listOf("logcat", "-d", "-v", "threadtime", "-t", "$safeLines")))
            }
            "crash_logcat" -> {
                val res = app.mobileUse.runDebugPrivilegedCommand("logcat -b crash -d -v threadtime -t $safeLines", timeoutSec = 10)
                val text = res?.stdout?.takeIf { it.isNotBlank() }
                    ?: execLocalCommand(listOf("logcat", "-b", "crash", "-d", "-v", "threadtime", "-t", "$safeLines"))
                DebugParsers.parseLogcat(text)
            }
            "dmesg" -> {
                val res = app.mobileUse.runDebugPrivilegedCommand("dmesg | tail -n $safeLines", timeoutSec = 10)
                    ?: throw IllegalStateException("读取内核 dmesg 需要 Root 或 Shizuku 权限")
                DebugParsers.parseGenericLogs(res.stdout, defaultTag = "kernel")
            }
            else -> {
                val pid = Process.myPid()
                val text = execLocalCommand(listOf("logcat", "-d", "-v", "threadtime", "--pid=$pid", "-t", "$safeLines"))
                DebugParsers.parseLogcat(text)
            }
        }
    }

    suspend fun listProcesses(query: String = ""): List<DebugProcessInfo> = withContext(Dispatchers.IO) {
        val priv = app.mobileUse.runDebugPrivilegedCommand("ps -A -o PID,PPID,USER,%CPU,RSS,NAME,ARGS 2>/dev/null || ps -A -o PID,PPID,USER,RSS,NAME", timeoutSec = 10)
        val parsed = if (priv != null && priv.stdout.isNotBlank()) {
            DebugParsers.parseUnixPs(priv.stdout)
        } else {
            val myPid = Process.myPid()
            val nativeMb = Debug.getNativeHeapAllocatedSize() / (1024f * 1024f)
            val jvmMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024f * 1024f)
            listOf(
                DebugProcessInfo(
                    pid = myPid,
                    user = "u0_app",
                    memMb = nativeMb + jvmMb,
                    name = app.packageName,
                    command = "${app.packageName} (开启 Shizuku/Root 可查看全部系统进程)",
                ),
            )
        }
        val q = query.trim()
        val filtered = if (q.isEmpty()) parsed else parsed.filter {
            it.name.contains(q, ignoreCase = true) || it.command.contains(q, ignoreCase = true) || it.pid.toString() == q
        }
        filtered.sortedByDescending { it.memMb }.take(120)
    }

    suspend fun listPorts(): List<DebugPortInfo> = withContext(Dispatchers.IO) {
        val priv = app.mobileUse.runDebugPrivilegedCommand("ss -tulpn 2>/dev/null || netstat -tulpn 2>/dev/null", timeoutSec = 8)
        if (priv != null && priv.stdout.isNotBlank()) {
            val ss = DebugParsers.parseSsPorts(priv.stdout)
            if (ss.isNotEmpty()) return@withContext ss
        }
        val out = mutableListOf<DebugPortInfo>()
        runCatching { File("/proc/net/tcp").readText() }.getOrNull()?.let { out += DebugParsers.parseProcNetTcp(it, ipv6 = false) }
        runCatching { File("/proc/net/tcp6").readText() }.getOrNull()?.let { out += DebugParsers.parseProcNetTcp(it, ipv6 = true) }
        out.distinctBy { "${it.protocol}:${it.localAddress}:${it.port}" }.sortedBy { it.port }
    }

    suspend fun listServices(): List<DebugServiceInfo> = withContext(Dispatchers.IO) {
        val mobile = app.mobileUse.refreshStatus()
        val rt = app.runtime.snapshot.value
        val out = mutableListOf(
            DebugServiceInfo("VmRuntimeService", if (rt.ready) "running" else rt.state, rt.mode, rt.message),
            DebugServiceInfo("SolbraidAccessibilityService", if (mobile.accessibilityConnected) "running" else "stopped", "无障碍 UI 树"),
            DebugServiceInfo("ShizukuBridge", if (mobile.shizukuAlive && mobile.shizukuGranted) "running" else "stopped", "无线调试特权通道"),
            DebugServiceInfo("DynamicIslandCoordinator", if (app.settings.state.value.dynamicIsland.enabled) "running" else "disabled", "实况/灵动岛通知"),
        )
        val priv = app.mobileUse.runDebugPrivilegedCommand("dumpsys activity services | grep -E 'ServiceRecord\\{' | head -n 45", timeoutSec = 8)
        if (priv != null && priv.stdout.isNotBlank()) {
            val re = Regex("ServiceRecord\\{[^ ]+ [^ ]+ ([^}\\s]+)")
            priv.stdout.lineSequence().forEach { line ->
                val svc = re.find(line)?.groupValues?.get(1) ?: return@forEach
                out += DebugServiceInfo(name = svc, status = "running", subState = "Android Service")
            }
        }
        out
    }

    suspend fun listSystemProps(query: String = ""): List<DebugPropItem> = withContext(Dispatchers.IO) {
        val priv = app.mobileUse.runDebugPrivilegedCommand("getprop", timeoutSec = 8)
        val text = priv?.stdout?.takeIf { it.isNotBlank() } ?: execLocalCommand(listOf("getprop"))
        val all = DebugParsers.parseGetprop(text)
        val q = query.trim()
        val filtered = if (q.isEmpty()) all else all.filter {
            it.key.contains(q, ignoreCase = true) || it.value.contains(q, ignoreCase = true)
        }
        filtered.take(250)
    }

    suspend fun listInstalledApps(includeSystem: Boolean = false, query: String = ""): List<DebugAppPackageInfo> = withContext(Dispatchers.IO) {
        val pm = app.packageManager
        val pkgs = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(0)
            }
        }.getOrDefault(emptyList())
        val q = query.trim()
        pkgs.mapNotNull { pi ->
            val ai = pi.applicationInfo ?: return@mapNotNull null
            val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (!includeSystem && isSystem) return@mapNotNull null
            val label = runCatching { pm.getApplicationLabel(ai).toString() }.getOrDefault(pi.packageName)
            if (q.isNotEmpty() && !label.contains(q, ignoreCase = true) && !pi.packageName.contains(q, ignoreCase = true)) {
                return@mapNotNull null
            }
            DebugAppPackageInfo(
                packageName = pi.packageName,
                label = label,
                versionName = pi.versionName.orEmpty().ifBlank { "?" },
                versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong(),
                isSystem = isSystem,
                enabled = ai.enabled,
                uid = ai.uid,
            )
        }.sortedBy { it.label.lowercase(Locale.ROOT) }.take(200)
    }

    suspend fun forceStopApp(packageName: String): String {
        val safe = packageName.trim()
        require(Regex("^[A-Za-z0-9._]+$").matches(safe)) { "无效包名：$safe" }
        require(safe != app.packageName) { "不允许强制停止 Solbraid 自身" }
        val res = app.mobileUse.runDebugPrivilegedCommand("am force-stop $safe", timeoutSec = 8, mutating = true)
            ?: throw IllegalStateException("强制停止应用需要 Shizuku 或 Root 权限")
        check(res.exitCode == 0) { "执行失败：${res.stdout}" }
        return "已强制停止 $safe"
    }

    suspend fun dumpUiTree(): Pair<String, List<DebugUiNodeItem>> {
        val (pkg, nodes) = app.mobileUse.dumpUiTreeForDebug(140, com.galiais.agent.engine.mobile.MobileUseEngine.DisplayTarget.MAIN_DISPLAY)
        return pkg to nodes.map { n ->
            DebugUiNodeItem(
                index = n.index,
                depth = 0,
                className = n.className.substringAfterLast('.'),
                text = n.text,
                desc = n.contentDesc.ifBlank { n.resourceId.substringAfterLast('/') },
                bounds = "[${n.left},${n.top}][${n.right},${n.bottom}]",
                clickable = n.clickable,
            )
        }
    }

    suspend fun inspectDisplayAndAdb(): String = withContext(Dispatchers.IO) {
        val dm = app.resources.displayMetrics
        buildString {
            appendLine("屏幕尺寸：${dm.widthPixels} × ${dm.heightPixels} px · density=${dm.density} (${dm.densityDpi} dpi)")
            val adbEnabled = runCatching { Settings.Global.getInt(app.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1 }.getOrDefault(false)
            val wireless = runCatching { Settings.Global.getInt(app.contentResolver, "adb_wifi_enabled", 0) == 1 }.getOrDefault(false)
            appendLine("USB 调试：${if (adbEnabled) "已开启" else "未开启/无读取权限"} · 无线调试：${if (wireless) "已开启" else "未开启/未知"}")
            val wmOut = app.mobileUse.runDebugPrivilegedCommand("wm size && wm density && getprop service.adb.tcp.port", timeoutSec = 6)
            if (wmOut != null && wmOut.stdout.isNotBlank()) {
                appendLine(wmOut.stdout.trim())
            }
        }
    }

    suspend fun resetDisplayOverride(): String {
        val res = app.mobileUse.runDebugPrivilegedCommand("wm size reset && wm density reset", timeoutSec = 8, mutating = true)
            ?: throw IllegalStateException("还原分辨率/DPI 需要 Shizuku 或 Root 权限")
        check(res.exitCode == 0) { "还原失败：${res.stdout}" }
        return "已还原系统默认分辨率与 DPI"
    }

    suspend fun inspectCacheBuckets(): List<DebugCacheBucket> = withContext(Dispatchers.IO) {
        val candidates = listOf(
            Triple("snapshot-cache", "会话快照缓存", File(app.filesDir, "conversation-snapshots")),
            Triple("file-viewer", "文件预览暂存", File(app.cacheDir, "file-viewer")),
            Triple("draft-attachments", "草稿附件缓存", File(app.filesDir, "draft-attachments")),
            Triple("self-build-apks", "自更新暂存 APK", File(app.cacheDir, "self-build-apks")),
            Triple("http-image-cache", "应用通用缓存", app.cacheDir),
        )
        candidates.map { (id, label, dir) ->
            val (bytes, count) = dirStats(dir)
            DebugCacheBucket(id, label, dir.absolutePath, bytes, count, clearable = id != "http-image-cache")
        }
    }

    suspend fun clearCacheBucket(bucketId: String): Long = withContext(Dispatchers.IO) {
        val target = when (bucketId) {
            "snapshot-cache" -> File(app.filesDir, "conversation-snapshots")
            "file-viewer" -> File(app.cacheDir, "file-viewer")
            "draft-attachments" -> File(app.filesDir, "draft-attachments")
            "self-build-apks" -> File(app.cacheDir, "self-build-apks")
            else -> throw IllegalArgumentException("不支持清理的缓存项：$bucketId")
        }
        val (before, _) = dirStats(target)
        target.listFiles()?.forEach { it.deleteRecursively() }
        before
    }

    private fun dirStats(dir: File): Pair<Long, Int> {
        if (!dir.exists()) return 0L to 0
        var bytes = 0L
        var count = 0
        fun walk(f: File) {
            if (f.isFile) {
                bytes += f.length()
                count++
            } else if (f.isDirectory) {
                f.listFiles()?.forEach(::walk)
            }
        }
        walk(dir)
        return bytes to count
    }

    private fun execLocalCommand(cmd: List<String>): String {
        return runCatching {
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val out = BufferedReader(InputStreamReader(proc.inputStream)).use { br ->
                buildString {
                    var line: String?
                    var n = 0
                    while (br.readLine().also { line = it } != null && n < 800) {
                        appendLine(line)
                        n++
                    }
                }
            }
            proc.destroyForcibly()
            out
        }.getOrDefault("")
    }
}
