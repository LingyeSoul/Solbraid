package com.galiais.agent

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.runtime.Immutable
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.RUNTIME_MODE_ROOT
import com.galiais.agent.engine.mobile.ShizukuBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@Immutable
data class KeepAliveChannelProcess(
    val name: String,
    val pid: Int,
    val oomScoreAdj: Int,
    val cgroup: String,
    val escaped: Boolean,
    val rssKb: Long,
) {
    val rssMb: Double get() = rssKb / 1024.0
}

@Immutable
data class KeepAliveDiagnostics(
    val mode: String = RUNTIME_MODE_ROOT,
    val ignoringBatteryOptimizations: Boolean = false,
    val backgroundRestricted: Boolean = false,
    val rootAvailable: Boolean = false,
    val systemHardeningEnabled: Boolean = true,
    val appProcessHardened: Boolean = false,
    val appPid: Int = 0,
    val appOomScoreAdj: Int = 0,
    val sysWhitelisted: Boolean = false,
    val zeroBrickSafe: Boolean = true,
    val bootCircuitTripped: Boolean = false,
    val guardRunning: Boolean = false,
    val guardPid: Int = 0,
    val kernelWakelockHeld: Boolean = false,
    val activeTurnChannels: String = "",
    val kernelWakelockSupported: Boolean = false,
    val dozeWhitelisted: Boolean = false,
    val phantomKillerExempt: Boolean? = null,
    val bootDirAvailable: Boolean = false,
    val bootScriptInstalled: Boolean = false,
    val isSystemApp: Boolean = false,
    val isPersistentApp: Boolean = false,
    val modulesDirAvailable: Boolean = false,
    val systemModuleInstalled: Boolean = false,
    val systemModulePendingRemove: Boolean = false,
    val systemModuleMode: String = "none",
    val systemWhitelistMounted: Boolean = false,
    val liveCount: Int = 0,
    val cgroupEscaped: Boolean = false,
    val sampleCgroup: String = "",
    val oomProtected: Boolean = false,
    val channels: List<KeepAliveChannelProcess> = emptyList(),
    val shizukuInstalled: Boolean = false,
    val shizukuReady: Boolean = false,
    val androidWakeLockHeld: Boolean = false,
    val wifiLockHeld: Boolean = false,
    val inspectedAtMs: Long = 0L,
    val error: String? = null,
) {
    val totalRssMb: Double get() = channels.sumOf { it.rssKb } / 1024.0
    val chrootFullyHardened: Boolean
        get() = mode == RUNTIME_MODE_ROOT &&
            guardRunning &&
            (dozeWhitelisted || ignoringBatteryOptimizations) &&
            (liveCount == 0 || (cgroupEscaped && oomProtected))
    val prootHardened: Boolean
        get() = mode == RUNTIME_MODE_PROOT && ignoringBatteryOptimizations && !backgroundRestricted
}

/**
 * 解析 `chroot-keepalive.sh --status` 输出的 JSON（纯函数，便于单测校验）。
 */
internal fun parseChrootKeepAliveStatus(raw: String, base: KeepAliveDiagnostics): KeepAliveDiagnostics {
    val line = raw.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("{") && it.endsWith("}") }
        ?: return base.copy(error = "保活状态输出无效")
    val obj = runCatching { JSONObject(line) }.getOrNull() ?: return base.copy(error = "保活状态 JSON 解析失败")
    val arr = obj.optJSONArray("channels")
    val channels = buildList {
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                add(
                    KeepAliveChannelProcess(
                        name = c.optString("name"),
                        pid = c.optInt("pid"),
                        oomScoreAdj = c.optInt("oomScoreAdj"),
                        cgroup = c.optString("cgroup"),
                        escaped = c.optBoolean("escaped"),
                        rssKb = c.optLong("rssKb"),
                    ),
                )
            }
        }
    }
    val phantomRaw = obj.opt("phantomKillerExempt")
    val phantomExempt: Boolean? = when (phantomRaw) {
        is Boolean -> phantomRaw
        else -> null
    }
    return base.copy(
        rootAvailable = true,
        systemHardeningEnabled = obj.optBoolean("systemHardeningEnabled", true),
        appProcessHardened = obj.optBoolean("appProcessHardened", false),
        appPid = obj.optInt("appPid", 0),
        appOomScoreAdj = obj.optInt("appOomScoreAdj", 0),
        sysWhitelisted = obj.optBoolean("sysWhitelisted", false),
        zeroBrickSafe = obj.optBoolean("zeroBrickSafe", true),
        bootCircuitTripped = obj.optBoolean("bootCircuitTripped", false),
        guardRunning = obj.optBoolean("guardRunning", false),
        guardPid = obj.optInt("guardPid", 0),
        kernelWakelockHeld = obj.optBoolean("kernelWakelockHeld", false),
        activeTurnChannels = obj.optString("activeTurnChannels", ""),
        kernelWakelockSupported = obj.optBoolean("kernelWakelockSupported", false),
        dozeWhitelisted = obj.optBoolean("dozeWhitelisted", base.ignoringBatteryOptimizations) || base.ignoringBatteryOptimizations,
        phantomKillerExempt = phantomExempt,
        bootDirAvailable = obj.optBoolean("bootDirAvailable", false),
        bootScriptInstalled = obj.optBoolean("bootScriptInstalled", false),
        modulesDirAvailable = obj.optBoolean("modulesDirAvailable", false),
        systemModuleInstalled = obj.optBoolean("systemModuleInstalled", false),
        systemModulePendingRemove = obj.optBoolean("systemModulePendingRemove", false),
        systemModuleMode = obj.optString("systemModuleMode", "none").ifBlank { "none" },
        systemWhitelistMounted = obj.optBoolean("systemWhitelistMounted", false),
        liveCount = obj.optInt("liveCount", channels.size),
        cgroupEscaped = obj.optBoolean("cgroupEscaped", false),
        sampleCgroup = obj.optString("sampleCgroup", ""),
        oomProtected = obj.optBoolean("oomProtected", false),
        channels = channels,
        error = null,
    )
}

/**
 * 双轨系统级保活与低耗能管理器：
 * - Root chroot：驱动 `chroot-keepalive.sh`（cgroup 逃逸、oom_score_adj=-500、事件驱动零轮询按需内核 WakeLock、Doze/Netpolicy/AppOps/幻影进程豁免、service.d 开机预热）；
 * - 免 Root PRoot：电池优化豁免检测与直达 + 复用内置 Shizuku 执行 ADB 级 Doze/AppOps/幻影进程豁免 + 可复制 ADB 命令。
 */
object RuntimeKeepAliveManager {
    private const val SCRIPT_NAME = "chroot-keepalive.sh"
    private const val RUNTIME_ASSETS = "galiais/runtime"
    private const val BOOT_CHANNEL = "runtime-boot-wake"
    private const val BOOT_NOTIFICATION = 19

    fun isIgnoringBatteryOptimizations(context: Context): Boolean = runCatching {
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true
    }.getOrDefault(false)

    fun isBackgroundRestricted(context: Context): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true
        } else false
    }.getOrDefault(false)

    @Suppress("BatteryLife")
    fun buildIgnoreBatteryOptimizationsIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun buildBatterySettingsFallbackIntent(context: Context): Intent =
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun buildAppDetailsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** 仅调整本应用的后台权限，不改动整机 DeviceConfig 与子进程策略。 */
    fun adbShellBoostCommand(packageName: String = "com.galiais.agent"): String =
        "adb shell \"dumpsys deviceidle whitelist +$packageName && " +
            "cmd appops set $packageName RUN_IN_BACKGROUND allow && " +
            "cmd appops set $packageName RUN_ANY_IN_BACKGROUND allow && " +
            "cmd appops set $packageName WAKE_LOCK allow\""

    private const val HOST_DIR = "/data/local/solbraid-keepalive"

    internal fun trustedHostScriptCommand(
        context: Context,
        entry: String,
        arguments: List<String>,
        extraEnv: Map<String, String> = emptyMap(),
    ): String {
        require(entry in setOf(SCRIPT_NAME, "run-linux.sh", "self-update-watchdog.sh"))
        val envExports = buildString {
            for ((k, v) in extraEnv) {
                require(Regex("^[A-Za-z_][A-Za-z0-9_]*$").matches(k)) { "非法环境变量名：$k" }
                append("export ").append(k).append('=').append(shQuote(v)).append('\n')
            }
        }
        val entries = if (entry == SCRIPT_NAME) listOf(SCRIPT_NAME, "run-linux.sh") else listOf(entry)
        val isReadOnlyStatus = entry == SCRIPT_NAME && arguments.firstOrNull() == "--status"
        val migrate = if (entry == SCRIPT_NAME) {
            if (isReadOnlyStatus) {
                "/system/bin/sh $HOST_DIR/$SCRIPT_NAME --migrate-boot-entries >/dev/null 2>&1 || true"
            } else {
                "/system/bin/sh $HOST_DIR/$SCRIPT_NAME --migrate-boot-entries"
            }
        } else ""
        val apk = shQuote(context.applicationInfo.sourceDir)
        val b64Encoder = java.util.Base64.getMimeEncoder(76, byteArrayOf('\n'.code.toByte()))
        val deploy = buildString {
            for (name in entries) {
                val bytes = context.assets.open("$RUNTIME_ASSETS/$name").use { it.readBytes() }
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it) }
                appendLine("install_entry '$name' '$digest' <<'__SOLBRAID_ASSET_B64__'")
                appendLine(b64Encoder.encodeToString(bytes))
                appendLine("__SOLBRAID_ASSET_B64__")
            }
        }
        return """
            (
            set -eu
            export PATH=/system/bin
            ${androidHostEnvPrefix()}
            export SOLBRAID_APP_FILES=${shQuote(context.filesDir.absolutePath)}
            $envExports
            dir=$HOST_DIR
            test ! -L /data/local && test "${'$'}(stat -c %u /data/local)" = 0 || { echo "不可信的 /data/local 目录" >&2; exit 126; }
            _dl_gid=${'$'}(stat -c %g /data/local 2>/dev/null || echo 0)
            mode=${'$'}(stat -c %a /data/local)
            case "${'$'}mode" in ''|*[!0-7]*|*[2367]) echo "不可信的 /data/local 权限(${'$'}mode)" >&2; exit 126 ;; esac
            if [ "${'$'}_dl_gid" != 0 ]; then
                case "${'$'}mode" in *[2367]?) echo "不可信的 /data/local 组权限(${'$'}_dl_gid:${'$'}mode)" >&2; exit 126 ;; esac
            fi
            if [ ! -d "${'$'}dir" ]; then
                mkdir -m 700 "${'$'}dir" && chown 0:0 "${'$'}dir" && chmod 700 "${'$'}dir" || test -d "${'$'}dir"
            elif [ ! -L "${'$'}dir" ] && [ "${'$'}(stat -c %u "${'$'}dir" 2>/dev/null || echo 1)" = 0 ]; then
                chown 0:0 "${'$'}dir" 2>/dev/null || true
                chmod 700 "${'$'}dir" 2>/dev/null || true
            fi
            test ! -L "${'$'}dir" && case "${'$'}(stat -c %u:%g:%a "${'$'}dir" 2>/dev/null || echo missing)" in 0:0:700|0:0:0700) true ;; *) false ;; esac || {
                echo "宿主脚本目录权限异常(${'$'}(stat -c %u:%g:%a "${'$'}dir" 2>/dev/null || echo missing))" >&2
                exit 126
            }
            export TMPDIR="${'$'}dir"
            install_entry() {
                name=${'$'}1
                expected=${'$'}2
                dst="${'$'}dir/${'$'}name"
                test ! -L "${'$'}dst" && { test ! -e "${'$'}dst" || test -f "${'$'}dst"; } || {
                    echo "宿主脚本路径异常(${'$'}name)" >&2
                    exit 126
                }
                if [ -f "${'$'}dst" ]; then
                    case "${'$'}(stat -c %u:%g:%a "${'$'}dst" 2>/dev/null || echo missing)" in
                        0:0:700|0:0:0700)
                            actual=${'$'}(sha256sum "${'$'}dst")
                            [ "${'$'}{actual%% *}" != "${'$'}expected" ] || return 0
                            ;;
                    esac
                fi
                tmp=${'$'}(mktemp "${'$'}dir/.entry.XXXXXXXX")
                trap 'rm -f -- "${'$'}tmp"' EXIT
                if ! unzip -p $apk "assets/$RUNTIME_ASSETS/${'$'}name" > "${'$'}tmp" 2>/dev/null || [ ! -s "${'$'}tmp" ]; then
                    base64 -d > "${'$'}tmp"
                fi
                actual=${'$'}(sha256sum "${'$'}tmp")
                test "${'$'}{actual%% *}" = "${'$'}expected" || {
                    echo "宿主脚本校验失败(${'$'}name)" >&2
                    exit 126
                }
                chown 0:0 "${'$'}tmp"
                chmod 700 "${'$'}tmp"
                mv -f "${'$'}tmp" "${'$'}dst"
                trap - EXIT
            }
            $deploy
            $migrate
            exec /system/bin/sh "$HOST_DIR/$entry" ${arguments.joinToString(" ", transform = ::shQuote)}
            )
        """.trimIndent()
    }

    private data class ScriptResult(val code: Int, val stdout: String, val stderr: String)

    internal fun formatKeepAliveScriptFailure(
        actionLabel: String,
        code: Int,
        stdout: String,
        stderr: String,
    ): String {
        val detail = stderr.trim().ifBlank { stdout.trim() }.ifBlank { "exit $code" }
        return "$actionLabel：$detail"
    }

    private fun shQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

    /** 透传 app_process 所需的 Android 系统环境变量（供常驻 RootFsDaemon 的 env -i 壳执行 am/cmd/settings/device_config）。 */
    private fun androidHostEnvPrefix(): String {
        val envKeys = listOf(
            "ANDROID_ROOT", "ANDROID_DATA", "ANDROID_STORAGE", "EXTERNAL_STORAGE",
            "ANDROID_ART_ROOT", "ANDROID_I18N_ROOT", "ANDROID_TZDATA_ROOT",
            "BOOTCLASSPATH", "DEX2OATBOOTCLASSPATH", "SYSTEMSERVERCLASSPATH", "STANDALONE_SYSTEMSERVER_JARS",
        )
        return buildString {
            for (k in envKeys) {
                val v = System.getenv(k)
                if (!v.isNullOrEmpty()) append("export ").append(k).append('=').append(shQuote(v)).append("; ")
            }
        }
    }

    internal fun <T> tryDaemon(readOnly: Boolean, connect: () -> Boolean, execute: () -> T): T? {
        if (!readOnly && !runCatching(connect).getOrDefault(false)) return null
        return try {
            execute()
        } catch (error: Exception) {
            if (!readOnly) throw IllegalStateException("保活命令可能已提交，结果未知，请查询保活状态", error)
            null
        }
    }

    private fun runRootScript(context: Context, arguments: List<String>, timeoutSeconds: Long = 20): ScriptResult {
        val app = context.applicationContext as? GaliaisApplication
        if (app != null) {
            val cmdLine = trustedHostScriptCommand(context, SCRIPT_NAME, arguments)
            // 优先复用常驻单连接 RootFsDaemon，避免每次巡检/加固重复 fork su（~200ms 延迟与 Root 日志刷屏）
            val readOnly = arguments.firstOrNull() == "--status"
            // Probe with a harmless command. Once exec(command) begins, a write may have
            // reached the shell even if the daemon never returns an exit status.
            val daemonRes = tryDaemon(readOnly, connect = {
                app.fileManager.rootDaemon.exec(":", retryOnDisconnect = false, timeoutMs = 5_000L).exitCode == 0
            }) {
                app.fileManager.rootDaemon.exec(
                    script = cmdLine,
                    retryOnDisconnect = readOnly,
                    timeoutMs = (timeoutSeconds * 1000L).coerceAtLeast(5_000L),
                )
            }
            if (daemonRes != null) {
                return ScriptResult(
                    code = daemonRes.exitCode,
                    stdout = daemonRes.stdout,
                    stderr = if (daemonRes.exitCode == 0) "" else daemonRes.stdout.takeLast(500),
                )
            }
        }
        val managed = ManagedRootProcess(context, File(context.filesDir, "vm-runtime/$SCRIPT_NAME"), arguments)
        try {
            val input = managed.process.inputStream.bufferedReader(Charsets.UTF_8)
            managed.acknowledge(input)
            val outFut = CompletableFuture<String>()
            val errFut = CompletableFuture<String>()
            kotlin.concurrent.thread(isDaemon = true, name = "keepalive-stdout") {
                runCatching { outFut.complete(input.readText()) }.onFailure { outFut.completeExceptionally(it) }
            }
            kotlin.concurrent.thread(isDaemon = true, name = "keepalive-stderr") {
                runCatching { errFut.complete(managed.process.errorStream.bufferedReader(Charsets.UTF_8).readText()) }
                    .onFailure { errFut.completeExceptionally(it) }
            }
            check(managed.process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) { "Root 保活脚本执行超时" }
            return ScriptResult(
                code = managed.process.exitValue(),
                stdout = runCatching { outFut.get(4, TimeUnit.SECONDS) }.getOrDefault(""),
                stderr = runCatching { errFut.get(4, TimeUnit.SECONDS) }.getOrDefault(""),
            )
        } finally {
            managed.close()
        }
    }

    internal suspend fun inspect(
        context: Context,
        mode: String,
        rootAvailable: Boolean,
        shizuku: ShizukuBridge? = null,
        androidWakeLockHeld: Boolean = false,
        wifiLockHeld: Boolean = false,
    ): KeepAliveDiagnostics = withContext(Dispatchers.IO) {
        val ignoringBattery = isIgnoringBatteryOptimizations(context)
        val bgRestricted = isBackgroundRestricted(context)
        val appFlags = runCatching { context.applicationInfo.flags }.getOrDefault(0)
        val isSysApp = (appFlags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
        val isPersistApp = (appFlags and android.content.pm.ApplicationInfo.FLAG_PERSISTENT) != 0
        val shizukuSt = shizuku?.refreshStatus()
        var base = KeepAliveDiagnostics(
            mode = mode,
            ignoringBatteryOptimizations = ignoringBattery,
            backgroundRestricted = bgRestricted,
            rootAvailable = rootAvailable,
            dozeWhitelisted = ignoringBattery,
            isSystemApp = isSysApp,
            isPersistentApp = isPersistApp,
            shizukuInstalled = shizukuSt?.installed == true,
            shizukuReady = shizukuSt?.ready == true,
            androidWakeLockHeld = androidWakeLockHeld,
            wifiLockHeld = wifiLockHeld,
            inspectedAtMs = System.currentTimeMillis(),
        )
        if (mode == RUNTIME_MODE_ROOT && rootAvailable) {
            val res = runCatching { runRootScript(context, listOf("--status"), timeoutSeconds = 12) }.getOrNull()
            if (res != null && res.code == 0) {
                base = parseChrootKeepAliveStatus(res.stdout, base)
            } else if (res != null) {
                base = base.copy(error = formatKeepAliveScriptFailure("Root 状态读取失败", res.code, res.stdout, res.stderr))
            }
        } else if (mode == RUNTIME_MODE_PROOT && shizuku != null && shizukuSt?.ready == true) {
            val probeCmd = "m=\$(settings get global settings_enable_monitor_phantom_procs 2>/dev/null); " +
                "p=\$(device_config get activity_manager max_phantom_processes 2>/dev/null); " +
                "printf '%s|%s\\n' \"\$m\" \"\$p\""
            val probe = runCatching { shizuku.exec(probeCmd, timeoutSec = 8) }.getOrNull()
            if (probe != null && probe.exitCode == 0) {
                val parts = probe.stdout.trim().split('|')
                val mon = parts.getOrNull(0)?.trim().orEmpty()
                val maxp = parts.getOrNull(1)?.trim().orEmpty()
                val exempt = when {
                    mon == "false" || maxp == "2147483647" -> true
                    maxp.isNotEmpty() && maxp != "null" -> false
                    else -> null
                }
                base = base.copy(phantomKillerExempt = exempt)
            }
        }
        base
    }

    /** Root chroot 完整系统级加固（应用 Doze/Netpolicy/AppOps + 按需启动守卫 + Cgroup/OOM 加固）。 */
    fun applyRootSystemHardeningSync(
        context: Context,
        disablePhantomKiller: Boolean,
        startPowerGuard: Boolean,
    ): String {
        val phantomArg = if (disablePhantomKiller) "disable" else "restore"
        val pol = runRootScript(context, listOf("--apply-system-policy", phantomArg), timeoutSeconds = 18)
        check(pol.code == 0) { formatKeepAliveScriptFailure("应用系统保活策略失败", pol.code, pol.stdout, pol.stderr) }
        val polJson = runCatching {
            val line = pol.stdout.lineSequence().lastOrNull { it.trim().startsWith("{") } ?: "{}"
            JSONObject(line)
        }.getOrNull()
        if (startPowerGuard) {
            val g = runRootScript(context, listOf("--start-power-guard"), timeoutSeconds = 15)
            check(g.code == 0) { formatKeepAliveScriptFailure("启动唤醒锁守卫失败", g.code, g.stdout, g.stderr) }
        }
        val h = runRootScript(context, listOf("--harden-daemons"), timeoutSeconds = 15)
        check(h.code == 0) { formatKeepAliveScriptFailure("进程加固失败", h.code, h.stdout, h.stderr) }
        val hardenedCount = runCatching {
            val line = h.stdout.lineSequence().lastOrNull { it.trim().startsWith("{") } ?: "{}"
            JSONObject(line).optInt("hardenedCount", 0)
        }.getOrDefault(0)
        val dozeOk = polJson?.optBoolean("dozeWhitelist", false) == true
        val phantomDisabled = polJson?.optString("phantom") == "disabled"
        val items = buildList {
            if (dozeOk) add("Doze 白名单")
            if (startPowerGuard) add("唤醒锁守卫")
            if (phantomDisabled) add("解除幻影进程上限")
            if (hardenedCount > 0) add("已处理 $hardenedCount 通道")
        }
        return if (items.isNotEmpty()) {
            "已执行守护配置（${items.joinToString("、")}），请以诊断结果为准"
        } else {
            "已执行守护配置，请查看诊断结果"
        }
    }

    /** 开启或关闭运行时守护（关闭时撤销豁免并重置 OOM 优先级；已调整的 Cgroup 不会自动恢复）。 */
    fun setRootSystemHardeningSync(
        context: Context,
        enabled: Boolean,
        disablePhantomKiller: Boolean,
        startPowerGuard: Boolean,
    ): String {
        if (enabled) {
            return applyRootSystemHardeningSync(
                context = context,
                disablePhantomKiller = disablePhantomKiller,
                startPowerGuard = startPowerGuard,
            )
        }
        val res = runRootScript(context, listOf("--disable-system-hardening"), timeoutSeconds = 15)
        check(res.code == 0) { formatKeepAliveScriptFailure("关闭后台守护失败", res.code, res.stdout, res.stderr) }
        return "已停止加固并重置 OOM 优先级（已调整的 Cgroup 不会自动恢复）"
    }

    fun hardenHostOnlySync(context: Context): Boolean {
        val res = runRootScript(context, listOf("--harden-host"), timeoutSeconds = 10)
        return res.code == 0
    }

    fun hardenRunningDaemonsSync(context: Context): Int {
        val res = runRootScript(context, listOf("--harden-daemons"), timeoutSeconds = 12)
        if (res.code != 0) return 0
        return runCatching {
            val line = res.stdout.lineSequence().lastOrNull { it.trim().startsWith("{") } ?: "{}"
            JSONObject(line).optInt("hardenedCount", 0)
        }.getOrDefault(0)
    }

    fun setRootPowerGuardSync(context: Context, enabled: Boolean): Boolean {
        val flag = if (enabled) "--start-power-guard" else "--stop-power-guard"
        val res = runRootScript(context, listOf(flag), timeoutSeconds = 15)
        check(res.code == 0) { formatKeepAliveScriptFailure("切换内核守卫失败", res.code, res.stdout, res.stderr) }
        return enabled
    }

    fun setPhantomKillerRootSync(context: Context, disableLimit: Boolean): String {
        val modeArg = if (disableLimit) "disable" else "restore"
        val res = runRootScript(context, listOf("--apply-system-policy", modeArg), timeoutSeconds = 15)
        check(res.code == 0) { formatKeepAliveScriptFailure("更新幻影进程策略失败", res.code, res.stdout, res.stderr) }
        val payload = res.stdout.lineSequence().lastOrNull { it.trim().startsWith("{") }
            ?: error("未收到子进程策略处理结果")
        return when (JSONObject(payload).optString("phantom")) {
            "disabled" -> "已解除 Android 后台子进程上限"
            "restored" -> "已恢复修改前的子进程策略"
            else -> "未找到原设置记录，未改动子进程策略"
        }
    }

    fun setRootBootScriptSync(context: Context, install: Boolean): String {
        val flag = if (install) "--install-boot-script" else "--remove-boot-script"
        val res = runRootScript(context, listOf(flag), timeoutSeconds = 15)
        check(res.code == 0) { res.stderr.ifBlank { res.stdout.ifBlank { "更新开机自启脚本失败" } } }
        return if (install) "已安装 /data/adb/service.d 开机脚本" else "已卸载开机脚本"
    }

    fun installSystemModuleSync(context: Context, mode: String, customApkPath: String? = null): String {
        require(mode == "whitelist" || mode == "privapp") { "不支持的系统化模式：$mode" }
        val args = if (!customApkPath.isNullOrBlank()) {
            listOf("--install-system-module", mode, customApkPath)
        } else {
            listOf("--install-system-module", mode)
        }
        val res = runRootScript(context, args, timeoutSeconds = 35)
        check(res.code == 0) { res.stderr.ifBlank { res.stdout.ifBlank { "安装系统化模块失败" } } }
        val stagedUpdate = runCatching {
            val line = res.stdout.lineSequence().lastOrNull { it.trim().startsWith("{") } ?: "{}"
            JSONObject(line).optBoolean("stagedUpdate", false)
        }.getOrDefault(false)
        return when {
            mode == "privapp" && stagedUpdate -> "已暂存系统应用模块更新，重启设备后生效"
            mode == "privapp" -> "已安装 Systemless 系统应用模块（白名单与 priv-app），重启设备后生效"
            stagedUpdate -> "已暂存系统白名单模块更新，重启设备后生效"
            else -> "已安装 Systemless 系统白名单模块，重启设备后生效"
        }
    }

    fun removeSystemModuleSync(context: Context): String {
        val res = runRootScript(context, listOf("--remove-system-module"), timeoutSeconds = 15)
        check(res.code == 0) { res.stderr.ifBlank { res.stdout.ifBlank { "卸载系统化模块失败" } } }
        val pendingRemove = runCatching {
            val line = res.stdout.lineSequence().lastOrNull { it.trim().startsWith("{") } ?: "{}"
            JSONObject(line).optBoolean("pendingRemove", false)
        }.getOrDefault(false)
        return if (pendingRemove) "已标记卸载模块，重启后生效" else "已移除未生效的模块"
    }

    /** 通过 Shizuku 调整本应用的 Doze 与后台权限。 */
    internal suspend fun applyProotShizukuBoost(context: Context, shizuku: ShizukuBridge): String = withContext(Dispatchers.IO) {
        val pkg = context.packageName
        val cmd = listOf(
            "dumpsys deviceidle whitelist +$pkg",
            "cmd appops set $pkg RUN_IN_BACKGROUND allow",
            "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow",
            "cmd appops set $pkg WAKE_LOCK allow",
            "am set-standby-bucket $pkg active",
        ).joinToString(" && ")
        val res = shizuku.exec(cmd, timeoutSec = 20)
        check(res.exitCode == 0) { "Shizuku 权限配置失败：${res.stdout.take(180)}" }
        "已通过 Shizuku 调整本应用的电池与后台权限"
    }

    internal fun postBootWakeNotification(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(BOOT_CHANNEL, "运行环境开机唤醒", NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            context,
            BOOT_NOTIFICATION,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notif = Notification.Builder(context, BOOT_CHANNEL)
            .setSmallIcon(R.drawable.ic_notif_runtime)
            .setContentTitle("Solbraid 运行环境待恢复")
            .setContentText("系统限制开机自动启动，点此打开恢复运行环境。")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        nm.notify(BOOT_NOTIFICATION, notif)
    }
}

/**
 * 开机与覆盖升级自恢复接收器：
 * - 仅在用户显式开启「开机自动预热运行环境」且环境已安装时触发；
 * - Root 模式：后台通过 chroot-keepalive 恢复系统白名单与零轮询守卫，并安全尝试拉起前台服务；
 * - PRoot 模式：尝试拉起前台服务；若被 Android 15 BOOT_COMPLETED 策略限制，静默降级为一键唤醒通知，绝不崩溃。
 */
class RuntimeBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext as? GaliaisApplication ?: return
        val settings = app.settings.state.value
        val mode = settings.runtimeMode ?: return
        val wantFullStart = when (action) {
            Intent.ACTION_BOOT_COMPLETED -> settings.bootAutoStartRuntime
            Intent.ACTION_MY_PACKAGE_REPLACED -> settings.keepRuntimeOnExit
            else -> false
        }
        val wantStandby = !wantFullStart && settings.residentStandby
        if (!wantFullStart && !wantStandby) return

        val linux = LinuxRuntime(context, mode)
        if (wantFullStart && (!linux.ready || !linux.vmProvisioned)) {
            if (!settings.residentStandby) return
        }

        val pending = goAsync()
        kotlin.concurrent.thread(isDaemon = true, name = "solbraid-boot-recover") {
            try {
                // 不在 BroadcastReceiver（10s ANR 上限）内阻塞等待 Root shell；
                // 系统级 Root 加固已由 VmRuntimeService.scheduleAsyncRootHardening() 或开机 service.d 脚本异步执行。
                val targetAction = if (wantFullStart && linux.ready && linux.vmProvisioned) {
                    VmRuntimeService.START
                } else {
                    VmRuntimeService.STANDBY
                }
                val startIntent = Intent(context, VmRuntimeService::class.java)
                    .setAction(targetAction)
                    .putExtra(VmRuntimeService.EXTRA_MODE, mode)
                runCatching {
                    context.startForegroundService(startIntent)
                }.onFailure {
                    // Android 15 对 BOOT_COMPLETED 启动 specialUse 前台服务有限制时优雅降级为唤醒通知
                    RuntimeKeepAliveManager.postBootWakeNotification(context)
                }
            } finally {
                pending.finish()
            }
        }
    }
}
