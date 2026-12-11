package com.galiais.agent.engine.mobile

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.Settings
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.content.FileProvider
import com.galiais.agent.RuntimeKeepAliveManager
import com.galiais.agent.engine.AppSettings
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.RuntimeClient
import com.galiais.agent.engine.fs.UnifiedFileRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import com.galiais.agent.engine.fs.RootFsDaemon.CommandHandle
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal fun persistMobileShot(root: File, cache: File, jpeg: ByteArray): Pair<String?, File> {
    val guestDir = "/home/agent/.galiais/mobile-shots"
    fun save(directory: File): File {
        directory.mkdirs()
        val out = File.createTempFile("shot-", ".jpg", directory)
        try {
            out.writeBytes(jpeg)
            out.setReadable(false, false)
            out.setReadable(true, true)
            check(out.canRead()) { "无法读取已保存的截图" }
        } catch (e: Exception) {
            out.delete()
            throw e
        }
        directory.listFiles { f -> f != out && f.isFile && f.name.endsWith(".jpg") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(29)
            ?.forEach { it.delete() }
        return out
    }
    return try {
        val out = save(File(root, guestDir.removePrefix("/")))
        "$guestDir/${out.name}" to out
    } catch (_: Exception) {
        null to save(File(cache, "mobile-shots"))
    }
}

internal class MobileDriverStop {
    val operation = Mutex()
    private val pending = MutableStateFlow(false)
    val stopping = pending.asStateFlow()

    fun interrupt(handle: CommandHandle?) {
        pending.value = true
        handle?.interrupt()
    }

    suspend fun awaitExit(onStopped: () -> Unit) {
        operation.withLock {
            try { onStopped() } finally { pending.value = false }
        }
    }
}

internal suspend fun rotateRecordings(directory: File, newest: File, remove: suspend (List<File>) -> Unit = { files ->
    files.forEach { java.nio.file.Files.deleteIfExists(it.toPath()) }
}) {
    val previous = checkNotNull(directory.listFiles { file ->
        file != newest && file.name.startsWith("rec-") && file.extension == "mp4" &&
            java.nio.file.Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
    }) { "无法读取录屏目录" }
    val expired = previous.sortedByDescending { it.lastModified() }.drop(9)
    if (expired.isNotEmpty()) remove(expired)
}

internal suspend fun <T> withRecordingCleanup(cleanup: suspend () -> Unit, record: suspend () -> T): T =
    try { record() } finally { withContext(NonCancellable) { cleanup() } }

const val SELF_BUILD_INSTALL_APPROVAL_ACTION = "安装自编译 APK"

private const val MAX_BASELINE_PROFILE_BYTES = 16L * 1024 * 1024

/** Stage STORED profile entries for submission with the APK's install session. */
internal fun buildBaselineDexMetadata(apkFile: File, outputDmFile: File): Boolean {
    val tmp = File(outputDmFile.parentFile, "${outputDmFile.name}.tmp")
    try {
        ZipFile(apkFile).use { zip ->
            val profile = zip.getEntry("assets/dexopt/baseline.prof") ?: return false
            val metadata = zip.getEntry("assets/dexopt/baseline.profm")
            if (profile.size !in 1L..MAX_BASELINE_PROFILE_BYTES ||
                (metadata != null && metadata.size !in 0L..MAX_BASELINE_PROFILE_BYTES)) return false

            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            ZipOutputStream(FileOutputStream(tmp)).use { out ->
                fun copyEntry(source: ZipEntry, name: String) {
                    out.putNextEntry(ZipEntry(name).apply {
                        method = ZipEntry.STORED
                        size = source.size
                        compressedSize = source.size
                        crc = source.crc
                        time = 0L
                    })
                    zip.getInputStream(source).use { input ->
                        var copied = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            copied += count
                            check(copied <= source.size)
                            out.write(buffer, 0, count)
                        }
                    }
                    out.closeEntry() // Verifies actual size and CRC.
                }
                copyEntry(profile, "primary.prof")
                if (metadata != null && metadata.size > 0) copyEntry(metadata, "primary.profm")
            }
        }
        return tmp.renameTo(outputDmFile)
    } catch (_: Exception) {
        return false
    } finally {
        tmp.delete()
    }
}

internal enum class SensitiveReadDecision {
    ALLOW,
    REQUIRE_CONFIRMATION,
    DENY_HARD_PACKAGE,
    DENY_UNKNOWN_FOREGROUND,
}

/**
 * 主屏与副屏共用的 Mobile-Use 安全策略（纯 JVM 可测）：
 * 1) 硬拒绝凭据/锁屏应用校验先于任何安全模式（包括 unrestricted）与普通确认；
 * 2) 敏感读取在未知前台时按保守原则拒绝（无界面驱动时需显式确认），绝不按非敏感静默放行；
 * 3) 多窗口 UI 树及轮询帧按包名过滤硬拒绝与未授权敏感窗口；
 * 4) 文件删除审批框展示规范化后的真实目标路径及递归范围。
 */
internal object MobileUseSecurityPolicy {
    fun assertNotHardDenied(vararg packages: String?, context: String = "自动化操控") {
        for (pkg in packages) {
            val clean = pkg?.trim().orEmpty()
            if (clean.isNotEmpty() && MobileUseLogic.isHardDeniedPackage(clean)) {
                throw SecurityException("安全策略硬拒绝${context}高敏感凭据/锁屏认证应用（$clean）")
            }
        }
    }

    fun evaluateSensitiveRead(
        foregroundPackage: String?,
        safetyMode: String,
        customSensitivePackages: List<String> = emptyList(),
        hasUiDriver: Boolean = true,
    ): SensitiveReadDecision {
        val clean = foregroundPackage?.trim().orEmpty()
        if (MobileUseLogic.isUnknownPackage(clean)) {
            return if (hasUiDriver) SensitiveReadDecision.DENY_UNKNOWN_FOREGROUND
            else SensitiveReadDecision.REQUIRE_CONFIRMATION
        }
        if (MobileUseLogic.isHardDeniedPackage(clean)) {
            return SensitiveReadDecision.DENY_HARD_PACKAGE
        }
        if (safetyMode == MOBILE_SAFETY_UNRESTRICTED) {
            return SensitiveReadDecision.ALLOW
        }
        if (safetyMode == MOBILE_SAFETY_STRICT || MobileUseLogic.isSensitivePackage(clean, customSensitivePackages)) {
            return SensitiveReadDecision.REQUIRE_CONFIRMATION
        }
        return SensitiveReadDecision.ALLOW
    }

    fun isUiWindowPackageAuthorized(
        packageName: String?,
        safetyMode: String,
        customSensitivePackages: List<String> = emptyList(),
        authorizedPackages: Set<String> = emptySet(),
    ): Boolean {
        val clean = packageName?.trim().orEmpty()
        if (MobileUseLogic.isUnknownPackage(clean)) return false
        if (MobileUseLogic.isHardDeniedPackage(clean)) return false
        if (authorizedPackages.any { it.trim().equals(clean, ignoreCase = true) }) return true
        if (safetyMode == MOBILE_SAFETY_STRICT) return false
        if (MobileUseLogic.isSensitivePackage(clean, customSensitivePackages)) return false
        return true
    }

    fun requireSameWindows(expected: Set<Pair<Int, String>>, actual: Set<Pair<Int, String>>) {
        check(actual.isNotEmpty() && actual == expected) { "可见窗口范围已变化，请重新授权" }
    }

    fun formatFilesApprovalDetails(resolved: MobileUseExtraOps.ResolvedHostFileOp): String = buildString {
        append("操作：").append(resolved.operation)
        if (resolved.recursive) append("（递归删除目录及全部子项）")
        append("\n目标路径：").append(resolved.normalizedPath)
        if (resolved.canonicalPath != resolved.normalizedPath) {
            append("\n真实路径：").append(resolved.canonicalPath)
        }
    }
}

/**
 * Solbraid 双模式 Mobile-Use 手机操控引擎（chroot/Root 与 PRoot/无障碍统一接口）：
 * - chroot / Root 模式：复用常驻 `RootFsDaemon`（零重复 fork su），直接驱动 screencap / uiautomator / input / am / dumpsys；
 * - PRoot / 免 Root 模式：复用内置 `SolbraidAccessibilityService`（Android 11+ 无障碍截屏 + 毫秒级 UI 树 + 手势注入 + 原生中文输入）；
 * - 两个模式通过同一套 Agent Hub 反向 RPC 暴露给全部 Agent（Codex / Claude Code / Antigravity / ACP）。
 */
class MobileUseEngine(
    private val app: Application,
    private val runtime: RuntimeClient,
    private val settings: AppSettings,
    private val fileManager: UnifiedFileRepository,
    private val agentBusyFlow: StateFlow<Boolean> = MutableStateFlow(false),
    private val onNotify: (String) -> Unit = {},
) {
    private val driverStop = MobileDriverStop()
    private val opMutex = driverStop.operation
    private val selfUpdateMutex = Mutex()
    private val stagedLeases = StagedApkLeases()
    private val selfBuildScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var watchdogMonitorJob: Job? = null
    private val startupWatchdogChecked = AtomicBoolean(false)
    private val selfBuildCoordinator = SelfBuildInstallCoordinator(
        scope = selfBuildScope,
        agentBusyFlow = agentBusyFlow,
        settleDelayMs = 2_000L,
        executeInstall = { pending ->
            executeVerifiedStagedApk(
                staged = File(pending.stagedApkPath),
                guestApkPath = pending.guestApkPath,
                requireConfirmation = pending.requireConfirmation,
                details = pending.details,
            )
        },
        onCleanupStaged = { stagedLeases.discard(File(it)) },
        onNotify = onNotify,
    )
    val pendingSelfBuildInstall: StateFlow<PendingSelfBuildInstall?> = selfBuildCoordinator.pendingInstall

    fun triggerPendingSelfBuildInstallNow(id: String? = null): Boolean = selfBuildCoordinator.installNow(id)

    fun cancelPendingSelfBuildInstall(reason: String? = null, id: String? = null): Boolean =
        selfBuildCoordinator.cancel(reason = reason, id = id)
    val stopping = driverStop.stopping
    @Volatile private var activeRoot: CommandHandle? = null
    private val emergencyStoppedFlag = AtomicBoolean(false)
    private val actionCounter = AtomicInteger(0)
    private val stopGeneration = AtomicInteger(0)
    @Volatile private var activeJob: Job? = null
    @Volatile private var operationGeneration = 0
    private var guardedForeground: String? = null
    @Volatile private var authorizedReadPackages: Set<String> = emptySet()
    @Volatile private var enforceHardDenyOnCurrentOp: Boolean = false
    @Volatile private var privateDisplay: MobileDisplaySession? = null
    private var displayPackage: String? = null
    @Volatile private var operationForeground = false
    data class Approval(val id: String, val action: String, val packageName: String, val details: String, val returnToApp: Boolean = true)
    private val approvalFlow = MutableStateFlow<Approval?>(null)
    val pendingApproval: StateFlow<Approval?> = approvalFlow.asStateFlow()
    @Volatile private var approvalDecision: CompletableDeferred<Boolean>? = null
    @Volatile private var activeActionLabel: String? = null
    @Volatile private var lastActionAtMs: Long = 0L

    private val guardUi = MobileUseGuardUi(app) { triggerEmergencyStop() }
    internal val shizuku = ShizukuBridge(app)
    @Volatile private var lastUiNodes: List<UiTreeNode> = emptyList()
    private val uiTreeDiff = MobileUiTreeDiff()
    @Volatile private var cachedDaemonRootOk: Boolean = false

    private val config: MobileUseConfig get() = settings.state.value.mobileUse
    private val runtimeMode: String get() = settings.state.value.effectiveRuntimeMode

    private val statusFlow = MutableStateFlow(computeStatus())
    val status: StateFlow<MobileUseStatus> = statusFlow.asStateFlow()

    private val recordingsSwept = AtomicBoolean(false)
    init { scheduleRecordingSweep(status.value) }

    private fun scheduleRecordingSweep(status: MobileUseStatus) {
        val backend = when {
            status.rootAvailable -> MobileBackendKind.ROOT
            status.shizukuGranted && status.shizukuAlive -> MobileBackendKind.SHIZUKU
            else -> return
        }
        if (recordingsSwept.compareAndSet(false, true)) selfBuildScope.launch {
            val cleaned = runCatching {
                opMutex.withLock {
                    privilegedExec(backend,
                        "find /data/local/tmp -maxdepth 1 -type f -name 'solbraid-rec-*.mp4' -mmin +60 -exec rm -f {} \\;",
                        timeoutSec = 10)?.exitCode == 0
                }
            }.getOrDefault(false)
            if (!cleaned) recordingsSwept.set(false)
        }
    }

    fun requestShizukuPermission(): Boolean = shizuku.requestPermission().also { refreshStatus() }

    fun refreshStatus(): MobileUseStatus {
        if (!config.enabled || config.allowForeground || emergencyStoppedFlag.get()) closeDisplay()
        if (!config.enabled) activeJob?.cancel(CancellationException("手机操控已关闭"))
        val snap = computeStatus()
        statusFlow.value = snap
        scheduleRecordingSweep(snap)
        return snap
    }

    private fun isRootEffectivelyAvailable(): Boolean {
        if (runtime.rootAvailable.value == true) return true
        if (cachedDaemonRootOk) return true
        val rtSnap = runtime.snapshot.value
        if (rtSnap.ready && rtSnap.mode != RUNTIME_MODE_PROOT) return true
        return false
    }

    private fun computeStatus(): MobileUseStatus {
        val cfg = config
        val mode = runtimeMode
        val rootOk = isRootEffectivelyAvailable()
        val shizukuSt = shizuku.refreshStatus()
        val a11yConn = SolbraidAccessibilityService.instance != null
        val a11yEnabled = SolbraidAccessibilityService.isEnabledInSystemSettings(app)
        val notifConn = SolbraidNotificationListenerService.instance != null
        val notifEnabled = SolbraidNotificationListenerService.isEnabledInSystemSettings(app)
        val writeSettingsOk = Settings.System.canWrite(app)
        val overlayOk = Settings.canDrawOverlays(app)
        val backend = MobileUseLogic.resolveBackend(
            preferred = cfg.preferredBackend,
            runtimeMode = mode,
            rootAvailable = rootOk,
            accessibilityReady = a11yConn,
            shizukuReady = shizukuSt.ready,
            needsIndependentDisplay = !cfg.allowForeground,
        )
        return MobileUseStatus(
            enabled = cfg.enabled,
            foreground = cfg.allowForeground,
            displayId = privateDisplay?.id,
            displaySupported = MobileDisplaySession.supported(backend),
            activeBackend = backend,
            preferredBackend = cfg.preferredBackend,
            safetyMode = cfg.safetyMode,
            runtimeMode = mode,
            rootAvailable = rootOk,
            shizukuInstalled = shizukuSt.installed,
            shizukuAlive = shizukuSt.binderAlive,
            shizukuGranted = shizukuSt.permissionGranted,
            shizukuUid = shizukuSt.uid,
            accessibilityConnected = a11yConn,
            accessibilitySettingEnabled = a11yEnabled,
            notificationListenerConnected = notifConn,
            notificationListenerEnabled = notifEnabled,
            writeSettingsGranted = writeSettingsOk,
            overlayPermissionGranted = overlayOk,
            allowHostShell = cfg.allowHostShell,
            allowNotifications = cfg.allowNotifications,
            emergencyStopped = emergencyStoppedFlag.get(),
            activeActionLabel = activeActionLabel,
            lastActionAtMs = lastActionAtMs,
            actionCount = actionCounter.get(),
        )
    }

    @Synchronized fun triggerEmergencyStop() {
        if (!emergencyStoppedFlag.compareAndSet(false, true)) return
        stopGeneration.incrementAndGet()
        driverStop.interrupt(activeRoot)
        shizuku.cancelCurrent()
        activeJob?.cancel(CancellationException("用户已紧急停止手机操控"))
        approvalDecision?.complete(false)
        refreshStatus()
        selfBuildScope.launch {
            driverStop.awaitExit {
                guardUi.showStoppedNotice()
                refreshStatus()
            }
        }
    }

    @Synchronized fun resumeFromEmergencyStop() {
        if (stopping.value) return
        emergencyStoppedFlag.set(false)
        guardUi.hideAll()
        refreshStatus()
    }

    fun resolveApproval(id: String, allow: Boolean) {
        if (approvalFlow.value?.id == id) approvalDecision?.complete(allow)
    }

    private suspend fun requestUserConfirmation(request: Approval, timeoutMs: Long = 120_000L) {
        val decision = CompletableDeferred<Boolean>()
        approvalDecision = decision
        approvalFlow.value = request
        guardUi.showActive("等待操作确认，请打开 Solbraid", showPill = config.showOverlayPill, autoHideDelayMs = 0L, isApproval = true)
        try {
            val allowed = withTimeoutOrNull(timeoutMs) { decision.await() }
            check(allowed == true) { if (allowed == null) "操作确认已超时" else "用户拒绝了本次操作" }
        } finally {
            approvalFlow.value = null
            approvalDecision = null
            decision.cancel()
            if (!emergencyStoppedFlag.get()) guardUi.hideAll()
        }
    }

    private fun ensureOperationActive() {
        activeJob?.ensureActive()
        check(activeJob == null || config.allowForeground == operationForeground) { "操作屏幕已切换，请重新发起操作" }
        if (!config.enabled || emergencyStoppedFlag.get() || operationGeneration != stopGeneration.get()) {
            throw CancellationException("手机操控已停止")
        }
    }

    private suspend fun ensureMutationAllowed(backend: MobileBackendKind) {
        ensureOperationActive()
        val expected = guardedForeground
        if (expected != null || !operationForeground || enforceHardDenyOnCurrentOp) {
            val actualPkg = detectForegroundPackage(backend)
            MobileUseSecurityPolicy.assertNotHardDenied(
                actualPkg,
                context = if (operationForeground) "主屏自动化操控" else "独立副屏自动化操控",
            )
            if (expected != null && actualPkg != expected) {
                throw IllegalStateException("前台应用已变化，请重新读取界面后操作")
            }
        }
        ensureOperationActive()
    }

    private suspend fun <T> withActiveDriver(generation: Int, run: suspend () -> T): T = withContext(CommandHandle()) {
        opMutex.withLock {
            check(!emergencyStoppedFlag.get() && generation == stopGeneration.get()) { "AI 手机操控已被用户紧急停止" }
            operationGeneration = generation
            operationForeground = config.allowForeground
            activeRoot = currentCoroutineContext()[CommandHandle]
            activeJob = currentCoroutineContext()[Job]
            try {
                ensureOperationActive()
                run()
            } finally {
                activeRoot = null
                activeJob = null
            }
        }
    }

    /** 统一执行入口：供 Agent Hub 反向 RPC 与设置页现场烟测复用。 */
    suspend fun execute(action: String, params: JSONObject = JSONObject()): JSONObject = withContext(Dispatchers.IO) {
        val act = action.trim().lowercase()
        if (act in setOf("app", "clipboard", "host", "files", "notification")) {
            val defaultOperation = when (act) {
                "app", "files", "notification" -> "list"
                "host" -> "shell"
                else -> "read"
            }
            params.put("operation", params.optString("operation", defaultOperation).trim().lowercase())
        }
        if (act == "status") {
            if (!isRootEffectivelyAvailable() && runtime.rootAvailable.value == null) {
                runtime.probeRoot()
                cachedDaemonRootOk = runCatching {
                    val res = fileManager.rootDaemon.exec("id -u")
                    res.exitCode == 0 && res.stdout.trim() == "0"
                }.getOrDefault(false)
            }
            val st = refreshStatus()
            val (sw, sh) = currentScreenSize()
            return@withContext st.toJson().apply {
                put("controlMode", if (config.allowForeground) "foreground" else "background")
                put("displayId", privateDisplay?.id ?: JSONObject.NULL)
                put("ok", true)
                put("screenWidth", sw)
                put("screenHeight", sh)
            }
        }
        val generation = stopGeneration.get()
        val cfg = config
        if (!cfg.enabled) {
            throw IllegalStateException("手机操控（Mobile-Use）已在设置中关闭，请前往「设置 → 手机操控（Mobile-Use）」开启")
        }
        if (emergencyStoppedFlag.get()) {
            throw IllegalStateException("AI 手机操控已被用户紧急停止，请在「设置 → 手机操控（Mobile-Use）」中点击恢复后再试")
        }

        // 剪贴板、设备遥测/硬件、Intent、通知、文件与部分应用操作可由 Android 原生 API 零依赖执行
        val opLower = params.optString("operation", "").trim().lowercase()
        val isMutating = act in setOf("tap", "swipe", "type", "key", "intent") ||
            (act == "app" && opLower !in setOf("", "list", "foreground", "info", "extract_apk")) ||
            (act == "clipboard" && opLower == "write") ||
            (act == "device" && opLower !in setOf("", "telemetry", "info")) ||
            (act == "notification" && opLower in setOf("reply", "action", "dismiss", "auto_grant")) ||
            (act == "files" && opLower in setOf("push", "delete")) ||
            (act == "host" && (opLower in setOf("shell", "settings_put", "setprop") || (opLower == "logcat" && params.optBoolean("clear"))))

        val isHighRiskConfirm = (act == "host" && isMutating) ||
            (act == "files" && opLower == "delete") ||
            (act == "app" && opLower in setOf("install", "uninstall", "clear_data", "freeze", "grant"))

        val isSensitiveRead = act in setOf("screenshot", "ui_tree") ||
            (act == "clipboard" && opLower == "read") ||
            (act == "notification" && opLower in setOf("", "list", "otp"))
        val requireUiBackend = act in setOf("screenshot", "ui_tree", "tap", "swipe", "type", "key")

        return@withContext withActiveDriver(generation) {
            guardedForeground = null
            authorizedReadPackages = emptySet()
            enforceHardDenyOnCurrentOp = requireUiBackend || act in setOf("app", "clipboard", "intent", "notification")
            var showedGuard = false
            try {
                ensureOperationActive()
                val liveConfig = config
                check(!operationForeground || !params.has("displayId")) { "副屏请求不能用于当前屏幕" }
                val backend = resolveActiveBackend(liveConfig, requireUiBackend = requireUiBackend)
                if (!operationForeground) {
                    if (act == "app" && opLower == "close_display") {
                        check(params.optInt("displayId", -1) == privateDisplay?.id) { "副屏已关闭或更换" }
                        closeDisplay()
                        return@withActiveDriver JSONObject().put("ok", true)
                    }
                    if (requireUiBackend || (act == "app" && opLower in setOf("launch", "foreground"))) {
                        activeActionLabel = actionDisplayLabel(act, params)
                        actionCounter.incrementAndGet()
                        refreshStatus()
                        if (isMutating || act == "screenshot") {
                            showedGuard = true
                            guardUi.showActive("副屏 · $activeActionLabel", showPill = liveConfig.showOverlayPill, autoHideDelayMs = 0L)
                        }
                        return@withActiveDriver executeOnDisplay(backend, liveConfig, act, params)
                    }
                    check(act == "files" || (act == "device" && opLower in setOf("", "telemetry", "info")) ||
                        (act == "app" && opLower in setOf("list", "info", "extract_apk"))) {
                        "此操作会使用当前设备环境。请在手机操控设置中选择「控制当前屏幕」。"
                    }
                }
                if (act == "app") {
                    val explicitAppPkg = if (opLower == "launch") {
                        resolveLaunchPackage(params).also { params.put("packageName", it) }
                    } else {
                        params.optString("packageName").trim()
                    }
                    if (isMutating) {
                        MobileUseSecurityPolicy.assertNotHardDenied(explicitAppPkg, context = "主屏应用操控")
                    }
                }
                val resolvedFilesOp = if (act == "files") {
                    MobileUseExtraOps.resolveHostPathForOperation(
                        operation = opLower.ifEmpty { "list" },
                        rawHostPath = params.opt("hostPath")?.let { path ->
                            require(path is String) { "hostPath 必须为路径字符串" }
                            path
                        }.orEmpty(),
                        isRoot = backend == MobileBackendKind.ROOT,
                    )
                } else null
                if (isHighRiskConfirm && liveConfig.safetyMode != MOBILE_SAFETY_UNRESTRICTED) {
                    val targetPkg = params.optString("packageName").trim().ifEmpty { app.packageName }
                    val confirmDetails = if (act == "files" && resolvedFilesOp != null) {
                        MobileUseSecurityPolicy.formatFilesApprovalDetails(resolvedFilesOp)
                    } else {
                        JSONObject(params.toString()).apply { remove("confirmSensitive") }.toString(2)
                    }
                    requestUserConfirmation(
                        Approval(
                            id = UUID.randomUUID().toString(),
                            action = actionDisplayLabel(act, params),
                            packageName = targetPkg,
                            details = confirmDetails,
                            returnToApp = false,
                        ),
                    )
                } else if (isMutating && act != "host" && act != "files" && !(act == "device" && opLower in setOf("volume", "torch", "vibrate", "media"))) {
                    checkSensitiveGuard(liveConfig, backend, act, params)
                } else if (isSensitiveRead) {
                    val fgPkg = runCatching { detectForegroundPackage(backend) }.getOrDefault("").trim()
                        .takeUnless(MobileUseLogic::isUnknownPackage).orEmpty()
                    val hasUiDriver = backend != MobileBackendKind.NONE
                    when (
                        MobileUseSecurityPolicy.evaluateSensitiveRead(
                            foregroundPackage = fgPkg,
                            safetyMode = liveConfig.safetyMode,
                            customSensitivePackages = liveConfig.customSensitivePackages,
                            hasUiDriver = hasUiDriver,
                        )
                    ) {
                        SensitiveReadDecision.DENY_HARD_PACKAGE ->
                            MobileUseSecurityPolicy.assertNotHardDenied(fgPkg, context = "敏感读取")
                        SensitiveReadDecision.DENY_UNKNOWN_FOREGROUND ->
                            throw SecurityException("无法确认当前前台应用，基于保守安全策略已拒绝敏感读取（${actionDisplayLabel(act, params)}），请解锁屏幕或检查权限后重试")
                        SensitiveReadDecision.REQUIRE_CONFIRMATION -> {
                            val targetDisplayPkg = fgPkg.ifBlank { "未知前台应用" }
                            val detailMsg = if (fgPkg.isBlank()) {
                                "无法确认当前前台应用（未连接界面驱动），是否允许执行敏感读取（${actionDisplayLabel(act, params)}）？"
                            } else {
                                "当前前台为敏感/受保护应用（$fgPkg），是否允许读取屏幕、界面树、剪贴板或通知？"
                            }
                            requestUserConfirmation(
                                Approval(
                                    id = UUID.randomUUID().toString(),
                                    action = actionDisplayLabel(act, params),
                                    packageName = targetDisplayPkg,
                                    details = detailMsg,
                                    returnToApp = fgPkg.isNotBlank(),
                                ),
                            )
                            if (fgPkg.isNotBlank()) {
                                val returned = withTimeoutOrNull(30_000) {
                                    while (detectForegroundPackage(backend) != fgPkg) {
                                        ensureOperationActive()
                                        delay(200)
                                    }
                                    true
                                }
                                check(returned == true) { "未返回目标应用（$fgPkg），本次读取授权已失效" }
                                authorizedReadPackages = setOf(fgPkg)
                            }
                        }
                        SensitiveReadDecision.ALLOW -> {
                            if (fgPkg.isNotBlank()) authorizedReadPackages = setOf(fgPkg)
                        }
                    }
                }
                ensureOperationActive()
                val label = actionDisplayLabel(act, params)
                activeActionLabel = label
                lastActionAtMs = System.currentTimeMillis()
                actionCounter.incrementAndGet()
                refreshStatus()
                if (isMutating || act == "screenshot") {
                    showedGuard = true
                    guardUi.showActive(label, showPill = liveConfig.showOverlayPill, autoHideDelayMs = 0L)
                }
                suspend fun verifyReadForeground() {
                    if (isSensitiveRead) {
                        val current = detectForegroundPackage(backend)
                        val stillUnknown = MobileUseLogic.isUnknownPackage(current) && authorizedReadPackages.isEmpty()
                        check(stillUnknown || current in authorizedReadPackages) { "前台应用已变化，读取授权失效" }
                    }
                }
                verifyReadForeground()
                when (act) {
                    "screenshot" -> doScreenshot(backend, liveConfig, params)
                    "ui_tree" -> doUiTree(backend, liveConfig, params)
                    "tap" -> doTap(backend, params)
                    "swipe" -> doSwipe(backend, params)
                    "type" -> doType(backend, params)
                    "key" -> doKey(backend, params)
                    "app" -> doApp(backend, params)
                    "clipboard" -> {
                        if (isMutating) ensureMutationAllowed(backend)
                        doClipboard(params)
                    }
                    "device" -> MobileUseDeviceOps.execute(app, backend, params) { cmd, timeoutSec ->
                        privilegedExec(backend, cmd, timeoutSec, mutating = isMutating)
                    }
                    "intent" -> MobileUseIntentOps.execute(app, backend, activeLinuxRootDir(), params) { cmd, timeoutSec ->
                        privilegedExec(backend, cmd, timeoutSec, mutating = true)
                    }
                    "notification" -> MobileUseExtraOps.executeNotification(app, liveConfig, backend, params) { cmd, timeoutSec ->
                        privilegedExec(backend, cmd, timeoutSec, mutating = opLower != "list" && opLower != "otp" && opLower != "status")
                    }
                    "files" -> MobileUseExtraOps.executeFiles(app, backend, activeLinuxRootDir(), params, resolvedHostOp = resolvedFilesOp) { cmd, timeoutSec ->
                        privilegedExec(backend, cmd, timeoutSec, mutating = opLower in setOf("push", "delete"))
                    }
                    "host" -> MobileUseExtraOps.executeHost(liveConfig, backend, params) { cmd, timeoutSec ->
                        privilegedExec(backend, cmd, timeoutSec, mutating = isMutating)
                    }
                    else -> throw IllegalArgumentException("不支持的 Mobile-Use 动作：$act")
                }.also { verifyReadForeground() }
            } finally {
                guardedForeground = null
                authorizedReadPackages = emptySet()
                enforceHardDenyOnCurrentOp = false
                activeActionLabel = null
                lastActionAtMs = System.currentTimeMillis()
                if (showedGuard && !emergencyStoppedFlag.get()) guardUi.hideAll()
                refreshStatus()
            }
        }
    }

    private suspend fun resolveActiveBackend(cfg: MobileUseConfig, requireUiBackend: Boolean): MobileBackendKind {
        var rootOk = isRootEffectivelyAvailable()
        if (!rootOk && runtime.rootAvailable.value == null && cfg.preferredBackend !in setOf(MOBILE_BACKEND_ACCESSIBILITY, MOBILE_BACKEND_SHIZUKU)) {
            rootOk = runCatching {
                val res = rootAndroidExec("id -u")
                res.exitCode == 0 && res.stdout.trim() == "0"
            }.getOrDefault(false)
            if (rootOk) cachedDaemonRootOk = true
        }
        val shizukuOk = shizuku.refreshStatus().ready
        val a11yOk = SolbraidAccessibilityService.instance != null
        val backend = MobileUseLogic.resolveBackend(cfg.preferredBackend, runtimeMode, rootOk, a11yOk, shizukuOk, !cfg.allowForeground)
        if (requireUiBackend && backend == MobileBackendKind.NONE) {
            val hint = when {
                cfg.preferredBackend == MOBILE_BACKEND_ROOT -> "当前强制使用 Root 驱动，但设备未获取 Root 权限"
                cfg.preferredBackend == MOBILE_BACKEND_SHIZUKU -> "当前强制使用 Shizuku 驱动，请先启动 Shizuku 并在「设置 → 手机操控」完成授权"
                cfg.preferredBackend == MOBILE_BACKEND_ACCESSIBILITY -> "当前强制使用无障碍服务，请前往系统无障碍设置开启「Solbraid AI 手机操控」"
                runtimeMode == RUNTIME_MODE_PROOT -> "请在「设置 → 手机操控」检查驱动授权。副屏需要 Root 或 Shizuku。"
                else -> "当前未检测到 Root、Shizuku 或无障碍服务，请在「设置 → 手机操控（Mobile-Use）」完成授权"
            }
            throw IllegalStateException(hint)
        }
        return backend
    }

    private fun actionDisplayLabel(act: String, params: JSONObject): String = when (act) {
        "screenshot" -> if (params.optInt("recordSec", 0) > 0) "录屏" else if (params.optBoolean("annotate", false)) "标注截屏" else "截屏"
        "ui_tree" -> if (params.optString("waitFor").isNotBlank()) "等待元素" else "读取界面"
        "tap" -> when {
            params.optBoolean("doubleTap", false) -> "双击屏幕"
            params.optBoolean("longPress", false) -> "长按屏幕"
            else -> "点击屏幕"
        }
        "swipe" -> when {
            params.has("pinch") || params.has("scale") -> "双指缩放"
            params.optBoolean("drag", false) -> "拖拽屏幕"
            params.optString("scrollUntilText").isNotBlank() -> "滚动查找"
            else -> "滑动屏幕"
        }
        "type" -> "输入文本"
        "key" -> "按键 ${params.optString("key")}"
        "app" -> "应用 ${params.optString("operation", "list")}"
        "clipboard" -> if (params.optString("operation") == "write") "写剪贴板" else "读剪贴板"
        "device" -> "设备 ${params.optString("operation", "telemetry")}"
        "intent" -> "直达 ${params.optString("operation", "open_url")}"
        "notification" -> "通知 ${params.optString("operation", "list")}"
        "files" -> "手机文件 ${params.optString("operation", "list")}"
        "host" -> "宿主 ${params.optString("operation", "shell")}"
        else -> act
    }

    private suspend fun checkSensitiveGuard(cfg: MobileUseConfig, backend: MobileBackendKind, act: String, params: JSONObject) {
        val fgPkg = detectForegroundPackage(backend)
        MobileUseSecurityPolicy.assertNotHardDenied(fgPkg, context = "主屏自动化操控")
        if (cfg.safetyMode == MOBILE_SAFETY_UNRESTRICTED) return
        check(fgPkg.isNotBlank()) { "无法确认前台应用，请检查手机操控权限后重试" }
        guardedForeground = fgPkg
        val targetPkg = if (act == "app" && params.optString("operation") == "launch") {
            resolveLaunchPackage(params).also { params.put("packageName", it) }
        } else if (act == "app") params.optString("packageName").trim() else ""
        MobileUseSecurityPolicy.assertNotHardDenied(targetPkg, context = "主屏应用操控")
        val blockedPkg = listOf(fgPkg, targetPkg).firstOrNull {
            MobileUseLogic.isSensitivePackage(it, cfg.customSensitivePackages)
        }
        if (blockedPkg != null || cfg.safetyMode == MOBILE_SAFETY_STRICT) {
            val request = Approval(UUID.randomUUID().toString(), actionDisplayLabel(act, params), blockedPkg ?: fgPkg,
                JSONObject(params.toString()).apply { remove("confirmSensitive") }.toString(2))
            requestUserConfirmation(request)
            // 审批会切换到本应用；只在原应用重新成为前台后执行本次操作。
            val returned = withTimeoutOrNull(30_000) {
                while (detectForegroundPackage(backend) != fgPkg) {
                    ensureOperationActive()
                    delay(200)
                }
                true
            }
            check(returned == true) { "未返回目标应用，本次授权已失效" }
        }
        ensureMutationAllowed(backend)
    }

    @Synchronized private fun closeDisplay() {
        val session = privateDisplay ?: return
        privateDisplay = null
        session.close()
        displayPackage = null
        lastUiNodes = emptyList()
    }

    private suspend fun executeOnDisplay(backend: MobileBackendKind, cfg: MobileUseConfig, act: String, params: JSONObject): JSONObject {
        check(MobileDisplaySession.supported(backend)) {
            "独立副屏需要 Android 14 及以上和已授权的 Root 或 Shizuku"
        }
        val launch = act == "app" && params.optString("operation") == "launch"
        if (!launch) check(privateDisplay != null && params.optInt("displayId", -1) == privateDisplay?.id) {
            "请使用启动目标应用时返回的 displayId，副屏关闭后需重新启动应用"
        }
        val pkg = if (launch) resolveLaunchPackage(params) else displayPackage ?: error("请先在副屏启动目标应用")
        MobileUseSecurityPolicy.assertNotHardDenied(pkg, context = "独立副屏操控")
        if (!launch) MobileUseSecurityPolicy.assertNotHardDenied(detectForegroundPackage(backend), context = "独立副屏操控")
        if (cfg.safetyMode != MOBILE_SAFETY_UNRESTRICTED && (cfg.safetyMode == MOBILE_SAFETY_STRICT || MobileUseLogic.isSensitivePackage(pkg, cfg.customSensitivePackages))) {
            requestUserConfirmation(Approval(UUID.randomUUID().toString(), actionDisplayLabel(act, params), pkg, "操作独立副屏中的 $pkg", returnToApp = false))
        }
        ensureOperationActive()
        if (launch) {
            val component = app.packageManager.getLaunchIntentForPackage(pkg)?.component ?: error("目标应用缺少启动入口")
            val tasks = privilegedExec(backend, "dumpsys activity activities") ?: error("无法检查目标应用的任务")
            check(tasks.exitCode == 0 && tasks.stdout.contains("Display #0")) { "无法确认任务所在屏幕" }
            var screen: Int? = null
            for (line in tasks.stdout.lineSequence()) {
                Regex("""^\s*Display #(\d+)""").find(line)?.let { screen = it.groupValues[1].toInt() }
                if (screen != privateDisplay?.id && line.contains("ActivityRecord{") && line.contains(" $pkg/"))
                    error("目标应用在其他屏幕已有任务，请先关闭该任务或选择其他应用")
            }
            if (displayPackage != null && displayPackage != pkg) closeDisplay()
            if (privateDisplay == null) {
                val session = MobileDisplaySession.start { name ->
                    val command = "CLASSPATH=${shQuote(app.applicationInfo.sourceDir)} /system/bin/app_process /system/bin com.galiais.agent.engine.mobile.MobileDisplayHost $name </dev/null >/dev/null 2>&1 &"
                    check(privilegedExec(backend, command)?.exitCode == 0) { "启动副屏服务失败" }
                }
                privateDisplay = session
            }
            try {
                ensureOperationActive()
                val id = requireNotNull(privateDisplay).id
                val start = privilegedExec(backend, "am start -W --display $id -f 0x18000000 -n ${shQuote(component.flattenToString())}")
                check(start?.exitCode == 0 && !start.stdout.contains("Error:")) { "副屏启动失败：${start?.stdout?.take(240).orEmpty()}" }
                check(withTimeoutOrNull(5000) {
                    while (detectForegroundPackage(backend) != pkg) { ensureOperationActive(); delay(120) }
                    true
                } == true) { "系统未将目标窗口放在副屏" }
                displayPackage = pkg
                lastUiNodes = emptyList()
                return JSONObject().put("ok", true).put("displayId", id).put("packageName", pkg)
            } catch (e: Throwable) { closeDisplay(); throw e }
        }
        val display = privateDisplay ?: error("副屏已关闭，请重新启动目标应用")
        guardedForeground = pkg
        ensureMutationAllowed(backend)
        authorizedReadPackages = setOf(pkg)
        val input = "input -d ${display.id}"
        val result = when (act) {
            "app" -> JSONObject().put("ok", true).put("packageName", pkg)
            "screenshot" -> {
                require(!params.optBoolean("wakeScreen") && params.optInt("recordSec") <= 0) { "副屏不支持唤醒主屏或主屏录制" }
                doScreenshot(backend, cfg, params)
            }
            "ui_tree" -> doUiTree(backend, cfg, params)
            "tap" -> doTap(backend, params)
            "swipe" -> {
                require(!params.has("scale") && !params.has("pinch")) { "副屏不支持双指缩放" }
                doSwipe(backend, params)
            }
            "type" -> {
                val text = params.getString("text")
                val svc = SolbraidAccessibilityService.instance
                if (svc != null) {
                    check(svc.performTextInput(text, params.optBoolean("clearFirst"), params.optBoolean("submit"),
                        ::ensureOperationActive, display.id, pkg)) { "副屏没有可编辑的输入框" }
                } else {
                    require(text.isNotEmpty() && text.all { it.code in 32..126 } && !text.contains("%s")) { "副屏输入此文本需要开启 Solbraid 无障碍服务" }
                    val commands = buildList {
                        if (params.optBoolean("clearFirst")) { add("$input keycombination 113 29"); add("$input keyevent 67") }
                        add("$input text ${shQuote(text.replace(" ", "%s"))}")
                        if (params.optBoolean("submit")) add("$input keyevent 66")
                    }
                    for (cmd in commands) check(privilegedExec(backend, cmd, mutating = true)?.exitCode == 0) { "副屏输入失败" }
                }
                JSONObject().put("ok", true).put("length", text.length)
            }
            "key" -> {
                val key = MobileUseLogic.normalizeKeyName(params.getString("key"))
                require(key in setOf("back", "enter", "delete", "tab", "escape")) { "该按键作用于整台设备，副屏无法执行" }
                val code = MobileUseLogic.toAndroidKeyCode(key) ?: error("副屏不支持此按键")
                check(privilegedExec(backend, "$input keyevent $code", mutating = true)?.exitCode == 0) { "副屏按键失败" }
                JSONObject().put("ok", true)
            }
            else -> error("副屏不支持此操作")
        }
        return result.put("displayId", display.id)
    }

    private fun inputCommand(): String = if (operationForeground) "input" else "input -d ${requireNotNull(privateDisplay).id}"

    private fun currentScreenSize(): Pair<Int, Int> {
        if (privateDisplay != null && !operationForeground) return 720 to 1280
        val wm = app.getSystemService(WindowManager::class.java)
        if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) return bounds.width() to bounds.height()
        }
        val dm: DisplayMetrics = app.resources.displayMetrics
        return dm.widthPixels.coerceAtLeast(360) to dm.heightPixels.coerceAtLeast(640)
    }

    private fun activeLinuxRootDir(): File =
        File(app.filesDir, if (runtimeMode == RUNTIME_MODE_PROOT) "linux-proot" else "linux")

    private fun shQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

    /**
     * `RootFsDaemon` 使用 `env -i` 隔离环境，而 Android 的 `uiautomator`/`input`/`am`/`monkey`/`cmd`
     * 底层依赖 `app_process`，必须带上宿主进程的 `ANDROID_*` 与 `*CLASSPATH` 系统变量。
     */
    private suspend fun rootAndroidExec(
        command: String,
        timeoutSec: Int = 25,
        mutating: Boolean = false,
    ): com.galiais.agent.engine.fs.RootFsDaemon.ExecOutput {
        currentCoroutineContext().ensureActive()
        if (mutating) ensureMutationAllowed(MobileBackendKind.ROOT)
        val operationJob = currentCoroutineContext()[Job]
        val handle = currentCoroutineContext()[CommandHandle]
        if (handle != null) {
            return fileManager.rootDaemon.execInterruptible(androidHostCommand(command), timeoutSec * 1000L, handle) {
                operationJob?.ensureActive()
                ensureOperationActive()
            }
        }
        return fileManager.rootDaemon.exec(
            script = androidHostCommand(command),
            retryOnDisconnect = !mutating,
            timeoutMs = (timeoutSec.coerceAtLeast(1) * 1000L),
            beforeExecute = {
                operationJob?.ensureActive()
                if (mutating) ensureOperationActive()
            },
        )
    }

    private fun androidHostCommand(command: String): String {
        val envKeys = listOf(
            "ANDROID_ROOT", "ANDROID_DATA", "ANDROID_STORAGE", "EXTERNAL_STORAGE",
            "ANDROID_ART_ROOT", "ANDROID_I18N_ROOT", "ANDROID_TZDATA_ROOT",
            "BOOTCLASSPATH", "DEX2OATBOOTCLASSPATH", "SYSTEMSERVERCLASSPATH", "STANDALONE_SYSTEMSERVER_JARS",
        )
        val exports = buildString {
            for (k in envKeys) {
                val v = System.getenv(k)
                if (!v.isNullOrEmpty()) append("export ").append(k).append('=').append(shQuote(v)).append("; ")
            }
        }
        return "( $exports$command )"
    }

    private suspend fun privilegedExec(
        backend: MobileBackendKind,
        command: String,
        timeoutSec: Int = 25,
        mutating: Boolean = false,
    ): com.galiais.agent.engine.fs.RootFsDaemon.ExecOutput? = when (backend) {
        MobileBackendKind.ROOT -> rootAndroidExec(command, timeoutSec = timeoutSec, mutating = mutating)
        MobileBackendKind.SHIZUKU -> {
            currentCoroutineContext().ensureActive()
            if (mutating) ensureMutationAllowed(backend)
            shizuku.exec(command, timeoutSec)
        }
        else -> {
            if (isRootEffectivelyAvailable()) rootAndroidExec(command, timeoutSec = timeoutSec, mutating = mutating)
            else if (shizuku.refreshStatus().ready) shizuku.exec(command, timeoutSec)
            else null
        }
    }

    /** 调试工具箱专用特权命令入口（优先复用 Root / Shizuku 通道；变更命令强制校验高权限开关与急停状态）。 */
    internal suspend fun runDebugPrivilegedCommand(
        command: String,
        timeoutSec: Int = 12,
        mutating: Boolean = false,
    ): com.galiais.agent.engine.fs.RootFsDaemon.ExecOutput? = withContext(Dispatchers.IO) {
        val status = refreshStatus()
        if (mutating) {
            check(!status.emergencyStopped) { "手机操控处于急停状态，已禁止写入操作" }
            check(settings.state.value.mobileUse.enabled) { "请先在「设置 → 手机操控」中启用高权限后再执行变更操作" }
        }
        val backend = when {
            status.rootAvailable -> MobileBackendKind.ROOT
            status.shizukuAlive && status.shizukuGranted -> MobileBackendKind.SHIZUKU
            else -> MobileBackendKind.NONE
        }
        if (backend == MobileBackendKind.NONE) return@withContext null
        if (mutating) withActiveDriver(stopGeneration.get()) {
            privilegedExec(backend, command, timeoutSec, mutating = true)
        } else privilegedExec(backend, command, timeoutSec)
    }

    /** 调试工具箱专用 UI 层级树抓拍入口（只读，兼容无障碍 / Shizuku / Root）。 */
    internal enum class DisplayTarget {
        MAIN_DISPLAY, OPERATION;
        fun usesPrivateDisplay(foreground: Boolean) = this == OPERATION && !foreground
    }

    internal suspend fun dumpUiTreeForDebug(maxNodes: Int = 140, displayTarget: DisplayTarget): Pair<String, List<UiTreeNode>> = withContext(Dispatchers.IO) {
        val status = refreshStatus()
        val backend = when {
            status.accessibilityConnected -> MobileBackendKind.ACCESSIBILITY
            status.rootAvailable -> MobileBackendKind.ROOT
            status.shizukuAlive && status.shizukuGranted -> MobileBackendKind.SHIZUKU
            runtime.rootAvailable.value == null && runCatching {
                fileManager.rootDaemon.exec("id -u").let { it.exitCode == 0 && it.stdout.trim() == "0" }
            }.getOrDefault(false) -> MobileBackendKind.ROOT.also { cachedDaemonRootOk = true }
            else -> throw IllegalStateException("请先授权无障碍服务、Shizuku 或 Root 后再抓取界面层级树")
        }
        dumpNodesRaw(backend, maxNodes, allWindows = false, displayTarget = displayTarget)
    }

    private suspend fun detectForegroundPackage(backend: MobileBackendKind, displayTarget: DisplayTarget = DisplayTarget.OPERATION): String {
        val privateTarget = displayTarget.usesPrivateDisplay(operationForeground)
        if (privateTarget || backend in setOf(MobileBackendKind.ROOT, MobileBackendKind.SHIZUKU)) {
            val id = if (privateTarget) privateDisplay?.id ?: return "" else 0
            val dump = privilegedExec(backend, "dumpsys window displays") ?: return ""
            var selected = false
            var focusedAppFallback = ""
            val pkgRegex = Regex("""\bu\d+ ([A-Za-z0-9_.]+)/""")
            for (line in dump.stdout.lineSequence()) {
                if (line.trimStart().startsWith("Display: mDisplayId=")) {
                    if (selected) break
                    selected = line.trimStart().substringAfter("mDisplayId=").takeWhile(Char::isDigit) == id.toString()
                }
                if (!selected) continue
                if (line.contains("mCurrentFocus=")) {
                    val current = pkgRegex.find(line)?.groupValues?.get(1).orEmpty()
                    if (current.isNotEmpty()) return current
                } else if (focusedAppFallback.isEmpty() && line.contains("mFocusedApp=")) {
                    focusedAppFallback = pkgRegex.find(line)?.groupValues?.get(1).orEmpty()
                }
            }
            return focusedAppFallback
        }
        return SolbraidAccessibilityService.instance?.currentForegroundPackage().orEmpty()
    }

    private suspend fun cleanupRecording(backend: MobileBackendKind, tmp: String) {
        val command = "rm -f -- ${shQuote(tmp)}"
        val result = if (backend == MobileBackendKind.ROOT) fileManager.rootDaemon.exec(command)
            else shizuku.exec(command, 10)
        check(result.exitCode == 0) { "清理录屏临时文件失败" }
    }

    private suspend fun doScreenshot(backend: MobileBackendKind, cfg: MobileUseConfig, params: JSONObject): JSONObject {
        val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
        if (params.optBoolean("wakeScreen", false) && hasPriv) {
            privilegedExec(backend, "input keyevent 224", timeoutSec = 8)
            delay(350)
        }
        val recordSec = params.optInt("recordSec", 0)
        if (recordSec > 0) {
            if (!hasPriv) throw IllegalStateException("短录屏功能需要 Root 或 Shizuku 驱动")
            val sec = recordSec.coerceIn(1, 30)
            val tmpMp4 = "/data/local/tmp/solbraid-rec-${UUID.randomUUID()}.mp4"
            return withRecordingCleanup({ cleanupRecording(backend, tmpMp4) }) {
                val res = privilegedExec(backend, "screenrecord --time-limit $sec --size 720x1280 ${shQuote(tmpMp4)}", timeoutSec = sec + 15)
                check(res?.exitCode == 0) { "录屏失败：${res?.stdout}" }
                val root = activeLinuxRootDir().canonicalFile
                val dir = File(root, "home/agent/.galiais/mobile-shots")
                val out = File(dir, "rec-${UUID.randomUUID()}.mp4")
                val enter = com.galiais.agent.engine.fs.RootFsDaemon.enterGuestDirectory(dir, root, create = true)
                try {
                    val read = "cat -- ${shQuote(tmpMp4)}"
                    if (backend == MobileBackendKind.SHIZUKU) {
                        check(dir.canonicalFile == dir && (dir.isDirectory || dir.mkdirs())) { "无法安全打开录屏目录" }
                        check(out.createNewFile()) { "无法创建录屏文件" }
                        check(shizuku.execToFile(read, out, timeoutSec = 20, maxBytes = 128L * 1024 * 1024) == 0) { "导出录屏失败" }
                    } else {
                        val cp = privilegedExec(backend, "umask 022\n" + enter + "set -C; $read > ${shQuote(out.name)}", timeoutSec = 20)
                        check(cp?.exitCode == 0) { "导出录屏失败：${cp?.stdout}" }
                    }
                    check(out.length() > 0) { "录屏文件为空" }
                    if (backend == MobileBackendKind.ROOT) {
                        rotateRecordings(dir, out) { expired ->
                            for (batch in expired.chunked(64)) {
                                val names = batch.joinToString(" ") { shQuote("./" + it.name) }
                                check(privilegedExec(backend, enter + "rm -f -- $names")?.exitCode == 0) { "录屏轮转失败" }
                            }
                        }
                    } else rotateRecordings(dir, out)
                } catch (error: Throwable) {
                    if (!out.delete() && backend == MobileBackendKind.ROOT) {
                        withContext(NonCancellable) { fileManager.rootDaemon.exec(enter + "rm -f -- ${shQuote(out.name)}") }
                    }
                    throw error
                }
                JSONObject().put("ok", true).put("backend", backend.id).put("recordedSeconds", sec)
                    .put("guestPath", "/home/agent/.galiais/mobile-shots/${out.name}")
                    .put("bytes", out.length()).put("mimeType", "video/mp4")
            }
        }

        val maxWidth = params.optInt("maxWidth", cfg.screenshotMaxWidth).coerceIn(360, 1440)
        val quality = params.optInt("quality", cfg.screenshotQuality).coerceIn(40, 95)
        val includeImage = params.optBoolean("includeImage", true)
        val annotate = params.optBoolean("annotate", false)
        val cropArr = params.optJSONArray("crop")?.let { arr ->
            if (arr.length() >= 4) intArrayOf(arr.optInt(0), arr.optInt(1), arr.optInt(2), arr.optInt(3)) else null
        }

        val (decodedBitmap, origW, origH) = if (!operationForeground) {
            val bmp = requireNotNull(privateDisplay).screenshot()
            Triple(bmp, bmp.width, bmp.height)
        } else when (backend) {
            MobileBackendKind.ACCESSIBILITY -> {
                val svc = SolbraidAccessibilityService.instance ?: throw IllegalStateException("无障碍服务未连接")
                val bmp = svc.captureScreenshotBitmap()
                Triple(bmp, bmp.width, bmp.height)
            }
            MobileBackendKind.ROOT, MobileBackendKind.SHIZUKU ->
                captureScreenshotBitmapViaPriv(backend, targetMaxWidth = if (cropArr == null) maxWidth else 0)
            MobileBackendKind.NONE -> throw IllegalStateException("手机操控驱动未就绪")
        }
        var currentBitmap: Bitmap = decodedBitmap

        val outW: Int
        val outH: Int
        val jpegBytes: ByteArray
        var somNodes: List<UiTreeNode> = emptyList()
        try {
            if (annotate && cropArr == null) {
                val (_, nodes) = runCatching {
                    dumpNodesRaw(backend, 140, windowFilter = { pkg ->
                        MobileUseSecurityPolicy.isUiWindowPackageAuthorized(pkg, cfg.safetyMode, cfg.customSensitivePackages, authorizedReadPackages)
                    })
                }.getOrDefault("" to emptyList())
                lastUiNodes = nodes
                somNodes = MobileUseLogic.filterInteractiveNodesForSoM(nodes, maxLabels = 45)
            }

            if (cropArr != null) {
                val cropped = MobileUseAnnotator.cropBitmap(currentBitmap, cropArr)
                if (cropped !== currentBitmap) currentBitmap.recycle()
                currentBitmap = cropped
            }

            if (currentBitmap.width > maxWidth) {
                val targetH = ((currentBitmap.height.toFloat() * maxWidth) / currentBitmap.width).toInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(currentBitmap, maxWidth, targetH, true)
                if (scaled !== currentBitmap) currentBitmap.recycle()
                currentBitmap = scaled
            }

            if (annotate && somNodes.isNotEmpty()) {
                val annotated = MobileUseAnnotator.drawSetOfMark(currentBitmap, somNodes, origW, origH)
                if (annotated !== currentBitmap) currentBitmap.recycle()
                currentBitmap = annotated
            }

            outW = currentBitmap.width
            outH = currentBitmap.height
            val baos = ByteArrayOutputStream()
            currentBitmap.compress(Bitmap.CompressFormat.JPEG, quality, baos)
            jpegBytes = baos.toByteArray()
        } finally {
            if (!currentBitmap.isRecycled) currentBitmap.recycle()
        }

        val (guestPath, hostFile) = persistMobileShot(activeLinuxRootDir(), app.cacheDir, jpegBytes)
        return JSONObject().apply {
            put("ok", true)
            put("backend", backend.id)
            put("guestPath", guestPath ?: JSONObject.NULL)
            put("storageLocation", if (guestPath == null) "app_cache" else "rootfs")
            put("hostPath", hostFile.absolutePath)
            put("screenWidth", origW)
            put("screenHeight", origH)
            put("width", outW)
            put("height", outH)
            put("bytes", jpegBytes.size)
            put("mimeType", "image/jpeg")
            if (annotate) {
                put("annotated", true)
                val marks = JSONArray()
                somNodes.forEach { n ->
                    marks.put(
                        JSONObject()
                            .put("index", n.index)
                            .put("label", n.text.ifEmpty { n.contentDesc.ifEmpty { n.resourceId.ifEmpty { n.className.substringAfterLast('.') } } })
                            .put("center", JSONArray(listOf(n.centerX, n.centerY))),
                    )
                }
                put("marks", marks)
            }
            if (includeImage) {
                put("_mcpImageBase64", Base64.encodeToString(jpegBytes, Base64.NO_WRAP))
                put("_mcpMimeType", "image/jpeg")
            }
        }
    }

    private suspend fun captureScreenshotBitmapViaPriv(backend: MobileBackendKind, targetMaxWidth: Int = 0): Triple<Bitmap, Int, Int> =
        withPrivateScreenshotFile(app.cacheDir) { readFile ->
            if (backend == MobileBackendKind.SHIZUKU) {
                // 通过 AIDL ParcelFileDescriptor 管道直接流式接收 screencap PNG，彻底消除 Binder 1MB 事务上限与 OOM 风险
                val exitCode = shizuku.execToFile("screencap -p", readFile, timeoutSec = 20)
                if (exitCode != 0) {
                    throw IllegalStateException("Shizuku 流式截屏失败（exit=$exitCode）")
                }
            } else {
                // Redirect into the app-owned inode instead of creating a root-owned mode-600 file.
                val res = privilegedExec(backend, "screencap -p > ${shQuote(readFile.absolutePath)}", timeoutSec = 20)
                if (res == null || res.exitCode != 0) {
                    throw IllegalStateException("${backend.label} 截屏失败：${res?.stdout?.ifBlank { "screencap exit=${res.exitCode}" }}")
                }
            }
            check(readFile.length() > 0L) { "截图命令未生成图像数据" }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            try {
                readFile.inputStream().use { BitmapFactory.decodeStream(it, null, bounds) }
            } catch (error: java.io.IOException) {
                throw IllegalStateException("无法读取截图临时文件", error)
            }
            val origW = bounds.outWidth
            val origH = bounds.outHeight
            check(origW > 0 && origH > 0) { "截图输出不是有效的图像数据" }
            var sampleSize = 1
            if (targetMaxWidth > 0 && origW > targetMaxWidth) {
                while (origW / (sampleSize * 2) >= targetMaxWidth) {
                    sampleSize *= 2
                }
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val bitmap = try {
                readFile.inputStream().use { BitmapFactory.decodeStream(it, null, decodeOpts) }
            } catch (error: java.io.IOException) {
                throw IllegalStateException("无法读取截图临时文件", error)
            } ?: throw IllegalStateException("截图输出不是有效的图像数据")
            Triple(bitmap, origW, origH)
        }

    private suspend fun dumpNodesRaw(
        backend: MobileBackendKind,
        maxNodes: Int,
        allWindows: Boolean = false,
        windowFilter: ((String) -> Boolean)? = null,
        expectedWindows: Set<Pair<Int, String>>? = null,
        displayTarget: DisplayTarget = DisplayTarget.OPERATION,
    ): Pair<String, List<UiTreeNode>> {
        if (displayTarget.usesPrivateDisplay(operationForeground)) {
            val service = SolbraidAccessibilityService.instance ?: error("读取副屏控件需要开启 Solbraid 无障碍服务")
            val dump = service.dumpUiTree(maxNodes, displayId = requireNotNull(privateDisplay).id, targetPackage = displayPackage, windowPackageFilter = windowFilter, expectedWindows = expectedWindows)
            return dump.packageName to dump.nodes
        }
        if (expectedWindows != null || allWindows) {
            val service = SolbraidAccessibilityService.instance ?: error("读取多窗口界面树需要开启 Solbraid 无障碍服务")
            val dump = service.dumpUiTree(maxNodes, allWindows = allWindows, windowPackageFilter = windowFilter, expectedWindows = expectedWindows)
            return dump.packageName to dump.nodes
        }
        return when (backend) {
            MobileBackendKind.ACCESSIBILITY -> {
                val svc = SolbraidAccessibilityService.instance ?: throw IllegalStateException("无障碍服务未连接")
                val dump = svc.dumpUiTree(maxNodes, allWindows = allWindows, windowPackageFilter = windowFilter, expectedWindows = expectedWindows)
                dump.packageName to dump.nodes
            }
            MobileBackendKind.ROOT, MobileBackendKind.SHIZUKU -> {
                val tmpXml = "/data/local/tmp/solbraid-ui-${System.currentTimeMillis()}.xml"
                val qXml = shQuote(tmpXml)
                val res = privilegedExec(
                    backend,
                    "rm -f $qXml; uiautomator dump $qXml >/dev/null 2>&1 && cat $qXml; __rc=\$?; rm -f $qXml; (exit \$__rc)",
                    timeoutSec = 20,
                )
                if (res == null || res.exitCode != 0 || !res.stdout.contains("<hierarchy")) {
                    // 若系统上同时开了无障碍导致 uiautomator dump 冲突，自动回退无障碍毫秒级读树
                    val a11y = SolbraidAccessibilityService.instance
                    if (a11y != null) {
                        val dump = a11y.dumpUiTree(maxNodes, allWindows = allWindows, windowPackageFilter = windowFilter, expectedWindows = expectedWindows)
                        return dump.packageName to dump.nodes
                    }
                    throw IllegalStateException("${backend.label} 读取 UI 树失败：${res?.stdout?.take(240)?.ifBlank { "uiautomator dump 失败" }}")
                }
                val nodes = MobileUseLogic.parseUiAutomatorXml(res.stdout, maxNodes)
                val pkg = nodes.firstOrNull { it.packageName.isNotEmpty() }?.packageName ?: detectForegroundPackage(backend, displayTarget)
                pkg to (if (windowFilter == null) nodes else nodes.filter { windowFilter(it.packageName) })
            }
            MobileBackendKind.NONE -> throw IllegalStateException("手机操控驱动未就绪")
        }
    }

    private suspend fun doUiTree(backend: MobileBackendKind, cfg: MobileUseConfig, params: JSONObject): JSONObject {
        val maxNodes = params.optInt("maxNodes", 140).coerceIn(10, 240)
        val allWindows = params.optBoolean("allWindows", false)
        val query = params.optString("query").trim().takeIf { it.isNotEmpty() }
        val waitFor = params.optString("waitFor").trim().takeIf { it.isNotEmpty() }
        val waitGone = params.optString("waitGone").trim().takeIf { it.isNotEmpty() }
        val timeoutMs = params.optLong("timeoutMs", 10_000L).coerceIn(500L, 30_000L)

        val expected = authorizedReadPackages.singleOrNull() ?: error("缺少本次读取的前台应用授权")
        val displayId = if (operationForeground) 0 else requireNotNull(privateDisplay).id
        val polling = waitFor != null || waitGone != null
        val service = SolbraidAccessibilityService.instance
        if (allWindows) requireNotNull(service) { "多窗口读取需要无障碍服务" }
        suspend fun windowScope(): Set<Pair<Int, String>> {
            if (service != null) return service.windowScope(displayId)
            val dump = privilegedExec(backend, "dumpsys window windows | grep -E 'Window #[0-9]+ Window|mDisplayId=|mHasSurface=|mOwnerUid='")
            check(dump?.exitCode == 0) { "无法核验屏幕上的窗口集合" }
            return MobileUseLogic.windowScopeFromDump(requireNotNull(dump).stdout, displayId)
        }
        val initialWindows = if (polling || allWindows) windowScope() else null
        suspend fun verifyFrame() {
            ensureOperationActive()
            check(detectForegroundPackage(backend) == expected) { "前台应用已变化，读取授权失效" }
            if (initialWindows != null) {
                MobileUseSecurityPolicy.requireSameWindows(initialWindows, windowScope())
            }
        }
        suspend fun readFrame(): Pair<String, List<UiTreeNode>> {
            verifyFrame()
            val frame = dumpNodesRaw(backend, maxNodes, allWindows, expectedWindows = if (service != null) initialWindows else null, windowFilter = { pkg ->
                MobileUseSecurityPolicy.isUiWindowPackageAuthorized(pkg, cfg.safetyMode, cfg.customSensitivePackages, setOf(expected))
            })
            check(frame.first == expected) { "采集窗口与授权前台不一致" }
            verifyFrame()
            return frame
        }
        var pkg = ""
        var allNodes: List<UiTreeNode> = emptyList()
        var waitMatched = true
        val startMs = System.currentTimeMillis()
        if (waitFor != null || waitGone != null) {
            waitMatched = false
            val deadline = startMs + timeoutMs
            while (System.currentTimeMillis() <= deadline) {
                ensureOperationActive()
                val pair = readFrame()
                pkg = pair.first
                allNodes = pair.second
                val hitFor = waitFor == null || MobileUseLogic.findMatchingNodes(allNodes, text = waitFor).isNotEmpty() ||
                    MobileUseLogic.findMatchingNodes(allNodes, resourceId = waitFor).isNotEmpty()
                val hitGone = waitGone == null || (
                    MobileUseLogic.findMatchingNodes(allNodes, text = waitGone).isEmpty() &&
                        MobileUseLogic.findMatchingNodes(allNodes, resourceId = waitGone).isEmpty()
                    )
                if (hitFor && hitGone) {
                    waitMatched = true
                    break
                }
                delay(450)
            }
        } else {
            val pair = readFrame()
            pkg = pair.first
            allNodes = pair.second
        }
        verifyFrame()
        lastUiNodes = allNodes

        val nodes = if (query != null) {
            MobileUseLogic.findMatchingNodes(allNodes, text = query)
                .ifEmpty { MobileUseLogic.findMatchingNodes(allNodes, resourceId = query) }
        } else {
            allNodes
        }
        val (sw, sh) = currentScreenSize()
        val arr = JSONArray()
        nodes.forEach { arr.put(it.toJson()) }
        val useDiff = params.optBoolean("diff", false)
        val diffPayload = if (useDiff) {
            val packages = nodes.map { it.packageName }.distinct().sorted()
            val scope = "$displayId:$expected:$allWindows:$packages"
            uiTreeDiff.diffOrFull(scope, nodes, forceFull = params.optBoolean("forceFull", false))
        } else null
        return JSONObject()
            .put("ok", waitMatched)
            .put("backend", backend.id)
            .put("packageName", pkg)
            .put("allWindows", allWindows)
            .put("screenWidth", sw)
            .put("screenHeight", sh)
            .put("nodeCount", nodes.size)
            .put("elapsedMs", System.currentTimeMillis() - startMs)
            .apply {
                if (waitFor != null || waitGone != null) put("waitMatched", waitMatched)
                if (diffPayload != null) put("uiTreeDiff", diffPayload)
            }
            .put("nodes", if (diffPayload?.optString("mode") == "diff") JSONArray() else arr)
    }

    private suspend fun doTap(backend: MobileBackendKind, params: JSONObject): JSONObject {
        val longPress = params.optBoolean("longPress", false)
        val doubleTap = params.optBoolean("doubleTap", false)
        val useNodeAction = params.optBoolean("useNodeAction", false)
        val durationMs = params.optLong("durationMs", if (longPress) 650L else 80L).coerceIn(40L, 3000L)
        val hasCoords = params.has("x") && params.has("y") && !params.isNull("x") && !params.isNull("y")
        var matchedNode: UiTreeNode? = null
        val (tx, ty) = when {
            hasCoords -> params.getInt("x") to params.getInt("y")
            params.has("nodeIndex") && !params.isNull("nodeIndex") -> {
                val targetIdx = params.getInt("nodeIndex")
                val cached = lastUiNodes.firstOrNull { it.index == targetIdx }
                    ?: dumpNodesRaw(backend, 200).second.also { lastUiNodes = it }.firstOrNull { it.index == targetIdx }
                    ?: throw IllegalStateException("未找到索引 #$targetIdx 对应的 UI 节点，请先重新截屏(annotate=true)或读取 UI 树")
                matchedNode = cached
                cached.centerX to cached.centerY
            }
            else -> {
                val text = params.optString("text").trim().takeIf { it.isNotEmpty() }
                val desc = params.optString("contentDesc").trim().takeIf { it.isNotEmpty() }
                val resId = params.optString("resourceId").trim().takeIf { it.isNotEmpty() }
                val cls = params.optString("className").trim().takeIf { it.isNotEmpty() }
                val matchIndex = params.optInt("matchIndex", 0).coerceAtLeast(0)
                if (text == null && desc == null && resId == null && cls == null) {
                    throw IllegalArgumentException("点击操作需提供 (x, y) 坐标、nodeIndex 索引，或提供 text / contentDesc / resourceId")
                }
                val (_, nodes) = dumpNodesRaw(backend, 200)
                lastUiNodes = nodes
                val hits = MobileUseLogic.findMatchingNodes(nodes, text = text, contentDesc = desc, resourceId = resId, className = cls)
                val pick = hits.getOrNull(matchIndex)
                    ?: throw IllegalStateException("未在当前界面找到匹配元素（text=$text, contentDesc=$desc, resourceId=$resId）")
                matchedNode = pick
                pick.centerX to pick.centerY
            }
        }

        val ok = when (backend) {
            MobileBackendKind.ACCESSIBILITY -> {
                val svc = SolbraidAccessibilityService.instance ?: throw IllegalStateException("无障碍服务未连接")
                ensureMutationAllowed(backend)
                when {
                    useNodeAction && matchedNode != null -> svc.performNodeAction(
                        matchedNode,
                        if (longPress) "long_click" else "click",
                        ::ensureOperationActive,
                    )
                    doubleTap -> svc.performDoubleTap(tx, ty, ::ensureOperationActive)
                    else -> svc.performTap(tx, ty, durationMs, ::ensureOperationActive)
                }
            }
            MobileBackendKind.ROOT, MobileBackendKind.SHIZUKU -> {
                val cmd = when {
                    doubleTap -> "${inputCommand()} tap $tx $ty && ${inputCommand()} tap $tx $ty"
                    longPress -> "${inputCommand()} swipe $tx $ty $tx $ty $durationMs"
                    else -> "${inputCommand()} tap $tx $ty"
                }
                val res = privilegedExec(backend, cmd, timeoutSec = 15, mutating = true)
                if (res == null || res.exitCode != 0) throw IllegalStateException("${backend.label} 点击失败：${res?.stdout}")
                true
            }
            MobileBackendKind.NONE -> throw IllegalStateException("手机操控驱动未就绪")
        }
        return JSONObject().apply {
            put("ok", ok)
            put("backend", backend.id)
            put("x", tx)
            put("y", ty)
            put("longPress", longPress)
            put("doubleTap", doubleTap)
            if (matchedNode != null) put("matchedNode", matchedNode.toJson())
        }
    }

    private suspend fun doSwipe(backend: MobileBackendKind, params: JSONObject): JSONObject {
        // 1. 双指缩放模式（pinch / scale）
        if (params.has("scale") || params.optBoolean("pinch", false)) {
            val svc = SolbraidAccessibilityService.instance
                ?: throw IllegalStateException("双指缩放（pinch）需要开启「Solbraid 无障碍服务」以注入真多点触控手势")
            val (sw, sh) = currentScreenSize()
            val cx = params.optInt("cx", sw / 2)
            val cy = params.optInt("cy", sh / 2)
            val scale = params.optDouble("scale", 1.5).coerceIn(0.25, 4.0)
            val baseDist = (minOf(sw, sh) * 0.28).toInt()
            val startDist = if (scale >= 1.0) baseDist else (baseDist * 1.8).toInt()
            val endDist = if (scale >= 1.0) (baseDist * scale.coerceAtMost(2.5)).toInt() else (baseDist * scale).toInt()
            val paths = MobileUseLogic.computePinchCoords(cx, cy, startDist, endDist, sw, sh)
            val dur = params.optLong("durationMs", 380L)
            ensureMutationAllowed(backend)
            val ok = svc.performPinch(paths[0], paths[1], dur, ::ensureOperationActive)
            return JSONObject().put("ok", ok).put("backend", "accessibility").put("gesture", "pinch").put("scale", scale)
        }

        // 2. 自动滚动直至找到指定文本（scrollUntilText）
        val scrollTarget = params.optString("scrollUntilText").trim()
        if (scrollTarget.isNotEmpty()) {
            val dir = params.optString("direction", "up").trim()
            val maxScrolls = params.optInt("maxScrolls", 8).coerceIn(1, 20)
            val (sw, sh) = currentScreenSize()
            val coords = MobileUseLogic.computeSwipeCoords(dir, sw, sh, params.optDouble("distanceRatio", 0.55).toFloat())
            var foundNode: UiTreeNode? = null
            var scrolled = 0
            for (step in 0..maxScrolls) {
                ensureOperationActive()
                val (_, nodes) = dumpNodesRaw(backend, 180)
                lastUiNodes = nodes
                val hit = MobileUseLogic.findMatchingNodes(nodes, text = scrollTarget).firstOrNull()
                if (hit != null) {
                    foundNode = hit
                    break
                }
                if (step < maxScrolls) {
                    performRawSwipe(backend, coords[0], coords[1], coords[2], coords[3], params.optLong("durationMs", 360L), drag = false)
                    scrolled++
                    delay(450)
                }
            }
            return JSONObject()
                .put("ok", foundNode != null)
                .put("backend", backend.id)
                .put("found", foundNode != null)
                .put("scrolls", scrolled)
                .apply { if (foundNode != null) put("matchedNode", foundNode.toJson()) }
        }

        val durationMs = params.optLong("durationMs", 320L).coerceIn(80L, 3000L)
        val drag = params.optBoolean("drag", false)
        val hasExplicit = params.has("x1") && params.has("y1") && params.has("x2") && params.has("y2")
        val coords = if (hasExplicit) {
            intArrayOf(params.getInt("x1"), params.getInt("y1"), params.getInt("x2"), params.getInt("y2"))
        } else {
            val dir = params.optString("direction").trim()
            if (dir.isEmpty()) throw IllegalArgumentException("滑动操作需提供 direction (up/down/left/right)、scrollUntilText、scale 或完整坐标 (x1,y1,x2,y2)")
            val ratio = params.optDouble("distanceRatio", 0.48).toFloat()
            val (sw, sh) = currentScreenSize()
            MobileUseLogic.computeSwipeCoords(dir, sw, sh, ratio)
        }
        val (x1, y1, x2, y2) = coords
        val ok = performRawSwipe(backend, x1, y1, x2, y2, durationMs, drag)
        return JSONObject()
            .put("ok", ok)
            .put("backend", backend.id)
            .put("drag", drag)
            .put("from", JSONArray(listOf(x1, y1)))
            .put("to", JSONArray(listOf(x2, y2)))
            .put("durationMs", durationMs)
    }

    private suspend fun performRawSwipe(
        backend: MobileBackendKind,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Long,
        drag: Boolean,
    ): Boolean = when (backend) {
        MobileBackendKind.ACCESSIBILITY -> {
            val svc = SolbraidAccessibilityService.instance ?: throw IllegalStateException("无障碍服务未连接")
            ensureMutationAllowed(backend)
            if (drag) svc.performDrag(x1, y1, x2, y2, holdMs = 450L, moveMs = durationMs, beforeAction = ::ensureOperationActive)
            else svc.performSwipe(x1, y1, x2, y2, durationMs, ::ensureOperationActive)
        }
        MobileBackendKind.ROOT, MobileBackendKind.SHIZUKU -> {
            val cmd = if (drag) "${inputCommand()} draganddrop $x1 $y1 $x2 $y2 ${durationMs.coerceAtLeast(500L)}" else "${inputCommand()} swipe $x1 $y1 $x2 $y2 $durationMs"
            val res = privilegedExec(backend, cmd, timeoutSec = 15, mutating = true)
            if (res == null || res.exitCode != 0) throw IllegalStateException("${backend.label} 滑动失败：${res?.stdout}")
            true
        }
        MobileBackendKind.NONE -> throw IllegalStateException("手机操控驱动未就绪")
    }

    private suspend fun doType(backend: MobileBackendKind, params: JSONObject): JSONObject {
        val text = params.optString("text")
        if (text.isEmpty()) throw IllegalArgumentException("输入文本不能为空")
        val clearFirst = params.optBoolean("clearFirst", false)
        val submit = params.optBoolean("submit", false)
        val isPureSafeAscii = text.all { it.code in 0x20..0x7E && it != '\'' && it != '"' && it != '\\' && it != '$' && it != '`' }
        if (lastUiNodes.any { it.focused && it.isPassword }) {
            throw SecurityException("安全护栏拦截：当前焦点位于密码输入框，禁止自动化注入文本")
        }

        var methodUsed = ""
        ensureMutationAllowed(backend)
        val ok = when (backend) {
            MobileBackendKind.ACCESSIBILITY -> {
                val svc = SolbraidAccessibilityService.instance ?: throw IllegalStateException("无障碍服务未连接")
                methodUsed = "accessibility_set_text"
                svc.performTextInput(text, clearFirst, submit, ::ensureOperationActive)
            }
            MobileBackendKind.ROOT, MobileBackendKind.SHIZUKU -> {
                val a11y = SolbraidAccessibilityService.instance
                if (a11y != null && !isPureSafeAscii && a11y.performTextInput(text, clearFirst, submit, ::ensureOperationActive)) {
                    methodUsed = "accessibility_unicode_assist"
                    true
                } else {
                    if (clearFirst) {
                        val select = privilegedExec(backend, "input keycombination 113 29", timeoutSec = 10, mutating = true)
                        check(select != null && select.exitCode == 0) { "无法选择已有文本，请手动清空输入框" }
                        privilegedExec(backend, "input keyevent 67", timeoutSec = 10, mutating = true)
                    }
                    if (isPureSafeAscii) {
                        val escaped = text.replace(" ", "%s")
                        val res = privilegedExec(backend, "input text ${shQuote(escaped)}", timeoutSec = 15, mutating = true)
                        if (res == null || res.exitCode != 0) throw IllegalStateException("${backend.label} 输入文本失败：${res?.stdout}")
                        methodUsed = "${backend.id}_input_text"
                    } else {
                        writeClipboardInternal(text)
                        delay(90)
                        val res = privilegedExec(backend, "input keyevent 279", timeoutSec = 10, mutating = true)
                        if (res == null || res.exitCode != 0) throw IllegalStateException("${backend.label} 粘贴中文文本失败：${res?.stdout}")
                        methodUsed = "${backend.id}_clipboard_paste"
                    }
                    if (submit) {
                        delay(60)
                        privilegedExec(backend, "input keyevent 66", timeoutSec = 10, mutating = true)
                    }
                    true
                }
            }
            MobileBackendKind.NONE -> throw IllegalStateException("手机操控驱动未就绪")
        }
        return JSONObject()
            .put("ok", ok)
            .put("backend", backend.id)
            .put("method", methodUsed)
            .put("length", text.length)
            .put("submitted", submit)
    }

    private suspend fun doKey(backend: MobileBackendKind, params: JSONObject): JSONObject {
        val rawKey = params.optString("key").trim()
        if (rawKey.isEmpty()) throw IllegalArgumentException("请指定要按下的系统按键（如 back / home / recents / enter）")
        val canonical = MobileUseLogic.normalizeKeyName(rawKey)
        val ok = when (backend) {
            MobileBackendKind.ACCESSIBILITY -> {
                val svc = SolbraidAccessibilityService.instance ?: throw IllegalStateException("无障碍服务未连接")
                ensureMutationAllowed(backend)
                val handled = svc.performSystemKey(canonical, ::ensureOperationActive)
                if (!handled) {
                    throw IllegalStateException("无障碍模式不支持按键「$rawKey」（支持 back / home / recents / notifications / quick_settings / power / screenshot）")
                }
                true
            }
            MobileBackendKind.ROOT, MobileBackendKind.SHIZUKU -> {
                val cmd = when (canonical) {
                    "notifications" -> "cmd statusbar expand-notifications"
                    "quick_settings" -> "cmd statusbar expand-settings"
                    else -> {
                        val code = MobileUseLogic.toAndroidKeyCode(canonical)
                            ?: throw IllegalArgumentException("无法识别的按键名称：$rawKey")
                        "input keyevent $code"
                    }
                }
                val res = privilegedExec(backend, cmd, timeoutSec = 10, mutating = true)
                if (res == null || res.exitCode != 0) throw IllegalStateException("${backend.label} 按键执行失败：${res?.stdout}")
                true
            }
            MobileBackendKind.NONE -> throw IllegalStateException("手机操控驱动未就绪")
        }
        return JSONObject()
            .put("ok", ok)
            .put("backend", backend.id)
            .put("key", canonical)
    }

    private fun resolveLaunchPackage(params: JSONObject): String {
        val explicit = params.optString("packageName").trim()
        if (explicit.isNotEmpty()) return explicit
        val name = params.optString("name").trim()
        require(name.isNotEmpty()) { "请提供 packageName 或 name 以启动应用" }
        val pm = app.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        return activities.firstOrNull { it.loadLabel(pm).toString().equals(name, ignoreCase = true) }?.activityInfo?.packageName
            ?: activities.firstOrNull { it.loadLabel(pm).toString().contains(name, ignoreCase = true) }?.activityInfo?.packageName
            ?: error("未找到名称匹配「$name」的已安装应用")
    }

    private suspend fun doApp(backend: MobileBackendKind, params: JSONObject): JSONObject {
        val op = params.optString("operation", "list").trim().lowercase()
        val pm = app.packageManager
        when (op) {
            "foreground" -> {
                val pkg = detectForegroundPackage(backend)
                val label = pkg.takeIf { it.isNotEmpty() }?.let {
                    runCatching { pm.getApplicationLabel(pm.getApplicationInfo(it, 0)).toString() }.getOrNull()
                }.orEmpty()
                return JSONObject()
                    .put("ok", true)
                    .put("backend", backend.id)
                    .put("packageName", pkg)
                    .put("label", label)
            }
            "list" -> {
                val query = params.optString("query").trim()
                val limit = params.optInt("limit", 60).coerceIn(1, 200)
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(intent, 0)
                }
                val seen = HashSet<String>()
                val items = resolved.mapNotNull { ri ->
                    val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                    if (!seen.add(pkg)) return@mapNotNull null
                    val label = ri.loadLabel(pm).toString()
                    if (query.isNotEmpty() && !pkg.contains(query, ignoreCase = true) && !label.contains(query, ignoreCase = true)) {
                        return@mapNotNull null
                    }
                    pkg to label
                }.sortedBy { it.second.lowercase() }.take(limit)
                val arr = JSONArray()
                items.forEach { (pkg, label) -> arr.put(JSONObject().put("packageName", pkg).put("label", label)) }
                return JSONObject().put("ok", true).put("count", items.size).put("apps", arr)
            }
            "launch" -> {
                val pkg = resolveLaunchPackage(params)
                val launchIntent = pm.getLaunchIntentForPackage(pkg)
                if (launchIntent != null) {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                    ensureMutationAllowed(backend)
                    withContext(Dispatchers.Main) { ensureOperationActive(); app.startActivity(launchIntent) }
                    return JSONObject().put("ok", true).put("method", "android_intent").put("packageName", pkg)
                }
                if (backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU) {
                    val res = privilegedExec(backend, "monkey -p ${shQuote(pkg)} -c android.intent.category.LAUNCHER 1", timeoutSec = 15, mutating = true)
                    if (res == null || res.exitCode != 0) throw IllegalStateException("启动应用失败：$pkg")
                    return JSONObject().put("ok", true).put("method", "${backend.id}_monkey").put("packageName", pkg)
                }
                throw IllegalStateException("无法获取应用启动入口：$pkg")
            }
            "info" -> {
                val pkg = params.optString("packageName").trim()
                require(pkg.isNotEmpty()) { "info 操作必须提供 packageName" }
                val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS)
                }
                val ai = pi.applicationInfo
                val perms = JSONArray()
                pi.requestedPermissions?.take(60)?.forEach { perms.put(it) }
                return JSONObject()
                    .put("ok", true)
                    .put("packageName", pkg)
                    .put("label", ai?.let { pm.getApplicationLabel(it).toString() }.orEmpty())
                    .put("versionName", pi.versionName.orEmpty())
                    .put("versionCode", pi.longVersionCode)
                    .put("enabled", ai?.enabled ?: false)
                    .put("targetSdk", ai?.targetSdkVersion ?: 0)
                    .put("sourceDir", ai?.sourceDir.orEmpty())
                    .put("requestedPermissions", perms)
            }
            "open_settings" -> {
                val pkg = params.optString("packageName").trim().ifEmpty { app.packageName }
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$pkg"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                withContext(Dispatchers.Main) { app.startActivity(intent) }
                return JSONObject().put("ok", true).put("operation", "open_settings").put("packageName", pkg)
            }
            "extract_apk" -> {
                val pkg = params.optString("packageName").trim()
                require(pkg.isNotEmpty()) { "extract_apk 必须提供 packageName" }
                val src = File(pm.getApplicationInfo(pkg, 0).sourceDir)
                require(src.isFile && src.canRead()) { "无法读取应用安装包：${src.absolutePath}" }
                val guestRel = params.optString("destPath").trim().ifEmpty { "/home/agent/workspace/extracted-$pkg.apk" }
                require(guestRel.startsWith("/") && !guestRel.contains("..")) { "目标路径无效：$guestRel" }
                val dst = File(activeLinuxRootDir(), guestRel.removePrefix("/")).apply { parentFile?.mkdirs() }
                src.copyTo(dst, overwrite = true)
                dst.setReadable(true, false)
                return JSONObject().put("ok", true).put("packageName", pkg).put("guestPath", guestRel).put("bytes", dst.length())
            }
            "install" -> {
                val apkPath = params.optString("apkPath").trim()
                require(apkPath.isNotEmpty() && apkPath.endsWith(".apk") && !apkPath.contains("..") && !apkPath.contains('\u0000')) { "请提供有效的 .apk 路径" }
                val sdcardCanon = android.os.Environment.getExternalStorageDirectory().canonicalFile
                val linuxCanon = activeLinuxRootDir().canonicalFile
                val src = if (apkPath.startsWith("/sdcard/") || apkPath.startsWith("/storage/")) {
                    val norm = apkPath.replace(Regex("^/sdcard(?=/|$)"), sdcardCanon.path)
                    val cand = File(norm).canonicalFile
                    require(cand.path == sdcardCanon.path || cand.path.startsWith(sdcardCanon.path + File.separator)) {
                        "拒绝访问共享存储之外的 APK：$apkPath"
                    }
                    cand
                } else {
                    val cand = File(linuxCanon, apkPath.removePrefix("/")).canonicalFile
                    require(cand.path == linuxCanon.path || cand.path.startsWith(linuxCanon.path + File.separator)) {
                        "拒绝访问容器目录之外的 APK：$apkPath"
                    }
                    cand
                }
                require(src.isFile && src.canRead()) { "未找到 APK 文件：$apkPath" }
                val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
                if (hasPriv && params.optBoolean("silent", true)) {
                    val tmpApk = "/data/local/tmp/solbraid-inst-${System.currentTimeMillis()}.apk"
                    val staged = File(File(app.cacheDir, "self-build-apks").apply { mkdirs() }, "inst-${System.currentTimeMillis()}.apk")
                    src.copyTo(staged, overwrite = true)
                    staged.setReadable(true, false)
                    try {
                        // 移除 -g，防止静默安装时自动授予全部危险运行时权限
                        val cmd = "cp -f ${shQuote(staged.absolutePath)} ${shQuote(tmpApk)} && pm install -r ${shQuote(tmpApk)}; __rc=\$?; rm -f ${shQuote(tmpApk)}; (exit \$__rc)"
                        val res = privilegedExec(backend, cmd, timeoutSec = 90, mutating = true)
                        if (res == null || res.exitCode != 0 || !res.stdout.contains("Success", ignoreCase = true)) {
                            throw IllegalStateException("静默安装失败：${res?.stdout}")
                        }
                        return JSONObject().put("ok", true).put("backend", backend.id).put("method", "pm_install").put("output", res.stdout.trim())
                    } finally {
                        runCatching { staged.delete() }
                    }
                }
                val stageDir = File(app.cacheDir, "self-build-apks").apply { mkdirs() }
                val staged = File(stageDir, src.name)
                src.copyTo(staged, overwrite = true)
                val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", staged)
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                withContext(Dispatchers.Main) { app.startActivity(intent) }
                return JSONObject().put("ok", true).put("method", "android_system_installer").put("apkPath", apkPath)
            }
            "uninstall" -> {
                val pkg = params.optString("packageName").trim()
                require(pkg.isNotEmpty() && pkg != app.packageName) { "请提供有效的目标 packageName（禁止卸载 Solbraid 自身）" }
                val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
                if (hasPriv && params.optBoolean("silent", true)) {
                    val res = privilegedExec(backend, "pm uninstall ${shQuote(pkg)}", timeoutSec = 30, mutating = true)
                    if (res == null || res.exitCode != 0) throw IllegalStateException("静默卸载失败：${res?.stdout}")
                    return JSONObject().put("ok", true).put("backend", backend.id).put("packageName", pkg).put("output", res.stdout.trim())
                }
                val intent = Intent(Intent.ACTION_DELETE, android.net.Uri.parse("package:$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                withContext(Dispatchers.Main) { app.startActivity(intent) }
                return JSONObject().put("ok", true).put("method", "android_uninstall_prompt").put("packageName", pkg)
            }
            "stop", "clear_data", "freeze", "unfreeze", "grant", "revoke" -> {
                val pkg = params.optString("packageName").trim()
                require(pkg.isNotEmpty()) { "请提供目标 packageName" }
                if (pkg == app.packageName && op in setOf("stop", "clear_data", "freeze")) {
                    throw IllegalStateException("禁止对 Solbraid 自身执行 $op")
                }
                val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
                if (!hasPriv) {
                    throw IllegalStateException("免 Root 无障碍模式无法静默执行 $op（请启用 Root 或接入 Shizuku 进阶驱动）")
                }
                val cmd = when (op) {
                    "stop" -> "am force-stop ${shQuote(pkg)}"
                    "clear_data" -> "pm clear ${shQuote(pkg)}"
                    "freeze" -> "pm disable-user --user 0 ${shQuote(pkg)}"
                    "unfreeze" -> "pm enable ${shQuote(pkg)}"
                    "grant", "revoke" -> {
                        val perm = params.optString("permission").trim()
                        require(Regex("^[a-zA-Z0-9._]+$").matches(perm)) { "请提供合法 Android 权限名（如 android.permission.CAMERA）" }
                        "pm $op ${shQuote(pkg)} ${shQuote(perm)}"
                    }
                    else -> error("unreachable")
                }
                val res = privilegedExec(backend, cmd, timeoutSec = 20, mutating = true)
                if (res == null || res.exitCode != 0) throw IllegalStateException("执行 $op 失败：${res?.stdout}")
                return JSONObject().put("ok", true).put("backend", backend.id).put("operation", op).put("packageName", pkg).put("output", res.stdout.trim())
            }
            else -> throw IllegalArgumentException(
                "不支持的 app 操作：$op（可选 list / launch / foreground / info / open_settings / extract_apk / install / uninstall / stop / clear_data / freeze / unfreeze / grant / revoke）",
            )
        }
    }

    private suspend fun doClipboard(params: JSONObject): JSONObject {
        val op = params.optString("operation", "read").trim().lowercase()
        return when (op) {
            "write" -> {
                val text = params.optString("text")
                writeClipboardInternal(text)
                JSONObject().put("ok", true).put("operation", "write").put("length", text.length)
            }
            "read" -> {
                val text = withContext(Dispatchers.Main) {
                    val cm = app.getSystemService(ClipboardManager::class.java)
                    val clip = cm?.primaryClip
                    if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(app).toString() else ""
                }
                JSONObject().put("ok", true).put("operation", "read").put("text", text)
            }
            else -> throw IllegalArgumentException("不支持的剪贴板操作：$op（可选 read / write）")
        }
    }

    private suspend fun writeClipboardInternal(text: String) = withContext(Dispatchers.Main) {
        ensureOperationActive()
        val cm = app.getSystemService(ClipboardManager::class.java)
            ?: throw IllegalStateException("系统剪贴板服务不可用")
        cm.setPrimaryClip(ClipData.newPlainText("Solbraid Mobile-Use", text))
    }

    suspend fun selfBuildHostStatus(): JSONObject = withContext(Dispatchers.IO) {
        if (runtimeMode == RUNTIME_MODE_PROOT) return@withContext JSONObject().put("hasBackup", false)
        val result = fileManager.rootDaemon.exec(
            RuntimeKeepAliveManager.trustedHostScriptCommand(app, "self-update-watchdog.sh", listOf("--status")),
        )
        check(result.exitCode == 0) { "无法读取自更新状态：${result.stdout.take(300)}" }
        parseSelfBuildHostStatus(result.stdout)
    }

    suspend fun cleanupSelfBuildWatchdog(): JSONObject = withContext(Dispatchers.IO) {
        check(runtimeMode != RUNTIME_MODE_PROOT) { "清理看门狗事务目录需要 Root 权限" }
        val result = fileManager.rootDaemon.exec(
            RuntimeKeepAliveManager.trustedHostScriptCommand(app, "self-update-watchdog.sh", listOf("--cleanup")),
            retryOnDisconnect = false,
        )
        check(result.exitCode == 0) { "清理看门狗缓存失败：${result.stdout.take(300)}" }
        extractLastJsonObject(result.stdout) ?: JSONObject().put("ok", true).put("cleaned", true)
    }

    /** 应用冷启首帧后检查一次看门狗最近状态：若刚发生自动回滚或回滚失败，立即向用户弹出提示。 */
    fun checkRecentWatchdogOutcomeOnce() {
        if (!startupWatchdogChecked.compareAndSet(false, true)) return
        if (runtimeMode == RUNTIME_MODE_PROOT || !settings.state.value.selfBuild.enabled) return
        selfBuildScope.launch {
            runCatching {
                val host = selfBuildHostStatus()
                val wd = host.optJSONObject("watchdogStatus") ?: return@launch
                val notice = formatWatchdogOutcomeNotice(wd, expectedTxId = null) ?: return@launch
                val txKey = "${wd.optString("txId")}:${wd.optString("phase")}:${wd.optLong("ts")}"
                val prefs = app.getSharedPreferences("solbraid_watchdog_ui", android.content.Context.MODE_PRIVATE)
                if (prefs.getString("last_noticed_tx", null) == txKey) return@launch
                prefs.edit().putString("last_noticed_tx", txKey).apply()
                onNotify(notice)
            }
        }
    }

    private fun startPostHandoffWatchdogMonitor(txId: String, timeoutSec: Int) {
        if (txId.isBlank() || runtimeMode == RUNTIME_MODE_PROOT) return
        watchdogMonitorJob?.cancel()
        watchdogMonitorJob = selfBuildScope.launch {
            val deadlineMs = System.currentTimeMillis() + (timeoutSec.coerceIn(10, 120) + 45L) * 1000L
            while (System.currentTimeMillis() < deadlineMs) {
                delay(1_500L)
                val host = runCatching { selfBuildHostStatus() }.getOrNull() ?: continue
                val wd = host.optJSONObject("watchdogStatus") ?: continue
                val phase = wd.optString("phase").trim()
                if (wd.optString("txId").trim() != txId) continue
                val notice = formatWatchdogOutcomeNotice(wd, expectedTxId = txId)
                if (notice != null) {
                    val txKey = "$txId:$phase:${wd.optLong("ts")}"
                    runCatching {
                        app.getSharedPreferences("solbraid_watchdog_ui", android.content.Context.MODE_PRIVATE)
                            .edit().putString("last_noticed_tx", txKey).apply()
                    }
                    onNotify(notice)
                    return@launch
                }
                if (isWatchdogTerminalPhase(phase)) return@launch
            }
        }
    }

    suspend fun rollbackSelfBuildApk(requireConfirmation: Boolean = false): JSONObject = withContext(Dispatchers.IO) {
        selfBuildCoordinator.cancel()
        selfUpdateMutex.withLock {
            check(settings.state.value.selfBuild.enabled) { "本机 APK 自构建已关闭" }
            check(runtimeMode != RUNTIME_MODE_PROOT) { "版本回滚需要 Root 权限" }
            if (requireConfirmation) {
                opMutex.withLock {
                    requestUserConfirmation(Approval(UUID.randomUUID().toString(), "回滚应用", app.packageName,
                        "安装上一版本并重启应用，当前任务将中断。", returnToApp = false))
                }
            }
            val result = fileManager.rootDaemon.exec(
                RuntimeKeepAliveManager.trustedHostScriptCommand(app, "self-update-watchdog.sh", listOf("--spawn-rollback")),
                retryOnDisconnect = false,
            )
            check(result.exitCode == 0) { "启动版本回滚失败：${result.stdout.take(300)}" }
            val resp = extractLastJsonObject(result.stdout)
                ?: throw IllegalStateException("回滚看门狗返回格式异常：${result.stdout.take(300)}")
            val txId = resp.optString("txId").trim()
            if (txId.isNotEmpty()) {
                startPostHandoffWatchdogMonitor(txId, settings.state.value.selfBuild.watchdogTimeoutSec)
            }
            resp
        }
    }

    /** 在宿主校验包名与签名后，按策略立即或等待全部 Agent 回复结束后交给 Root 看门狗或系统安装器。 */
    suspend fun installSelfBuildApk(
        guestApkPath: String,
        requireConfirmation: Boolean = false,
        details: String? = null,
        deferUntilIdle: Boolean = false,
    ): JSONObject = withContext(Dispatchers.IO) {
        val cfg = settings.state.value.selfBuild
        check(cfg.enabled) { "本机 APK 自构建已关闭" }
        val clean = guestApkPath.trim()
        require(clean.startsWith("/") && clean.endsWith(".apk") && !clean.contains("..")) { "无效的 APK 路径：$clean" }
        val root = activeLinuxRootDir().canonicalFile
        val src = File(root, clean.removePrefix("/")).canonicalFile
        check(src.path.startsWith(root.path + File.separator) && src.isFile) { "未在本地运行环境中找到 APK 文件：$clean" }
        val stageDir = File(app.cacheDir, "self-build-apks").apply { mkdirs() }
        stagedLeases.prune(stageDir)
        val staged = File(stageDir, "solbraid-${UUID.randomUUID()}.apk")
        val stagedDm = File(stageDir, staged.name.removeSuffix(".apk") + ".dm")
        stagedLeases.acquire(staged)
        try {
            src.copyTo(staged)
            verifyStagedSelfBuildApk(staged)
            runCatching { buildBaselineDexMetadata(staged, stagedDm) }
            val resolvedDetails = details?.takeIf { it.isNotBlank() } ?: buildDefaultSelfBuildDetails(clean, src.length(), cfg)
            if (deferUntilIdle && agentBusyFlow.value) {
                val pending = PendingSelfBuildInstall(
                    id = UUID.randomUUID().toString(),
                    guestApkPath = clean,
                    stagedApkPath = staged.absolutePath,
                    fileName = File(clean).name,
                    requireConfirmation = requireConfirmation,
                    details = resolvedDetails,
                    phase = DeferredInstallPhase.WAITING_FOR_IDLE,
                )
                selfBuildCoordinator.schedule(pending)
                return@withContext JSONObject()
                    .put("ok", true)
                    .put("deferred", true)
                    .put("deferredUntilTurnIdle", true)
                    .put("requireConfirmation", requireConfirmation)
                    .put("apkPath", clean)
                    .put("stagedPath", staged.absolutePath)
                    .put(
                        "message",
                        if (requireConfirmation) {
                            "已编译并通过签名校验，将在本轮回复结束后弹出安装确认窗口；请正常完成本轮总结回复。"
                        } else {
                            "已编译并通过签名校验，将在本轮回复结束后自动触发看门狗安装并重启；请正常完成本轮总结回复。"
                        },
                    )
            }
            selfBuildCoordinator.cancel()
            return@withContext executeVerifiedStagedApk(
                staged = staged,
                guestApkPath = clean,
                requireConfirmation = requireConfirmation,
                details = resolvedDetails,
            )
        } catch (error: Exception) {
            stagedLeases.discard(staged)
            throw error
        }
    }

    private data class VerifiedSelfBuildApk(
        val candidateVersionCode: Long,
        val installedVersionCode: Long,
        val candidateSha256: String,
    )

    private fun verifyStagedSelfBuildApk(staged: File): VerifiedSelfBuildApk {
        val pm = app.packageManager
        val candidate = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(staged.absolutePath, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(staged.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
        } ?: error("无法解析候选 APK，请重新构建")
        check(candidate.packageName == app.packageName) { "候选 APK 包名不匹配" }
        val installed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        }
        val installedSigners = installed.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet().orEmpty()
        val candidateSigners = candidate.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet().orEmpty()
        check(installedSigners.isNotEmpty() && installedSigners == candidateSigners) {
            "APK 签名与已安装版本不匹配。请使用原签名密钥重新构建。"
        }
        return VerifiedSelfBuildApk(
            candidateVersionCode = candidate.longVersionCode,
            installedVersionCode = installed.longVersionCode,
            candidateSha256 = computeFileSha256Hex(staged),
        )
    }

    private fun buildDefaultSelfBuildDetails(guestApkPath: String, byteSize: Long, cfg: com.galiais.agent.engine.SelfBuildConfig): String = buildString {
        append(File(guestApkPath).name)
        val mb = byteSize / (1024.0 * 1024.0)
        append("（%.1f MB）".format(mb))
        append('\n')
        if (cfg.watchdogEnabled) {
            append("已启用首帧心跳看门狗（${cfg.watchdogTimeoutSec}s），启动异常将自动回滚。")
        } else {
            append("注意：看门狗已关闭，安装将重启应用。")
        }
    }

    private suspend fun executeVerifiedStagedApk(
        staged: File,
        guestApkPath: String,
        requireConfirmation: Boolean,
        details: String?,
    ): JSONObject = withContext(Dispatchers.IO) {
        selfUpdateMutex.withLock {
            val cfg = settings.state.value.selfBuild
            check(cfg.enabled) { "本机 APK 自构建已关闭" }
            check(staged.isFile) { "待安装 APK 暂存文件已失效，请重新触发安装" }
            var handedOff = false
            try {
                if (requireConfirmation) {
                    val resolvedDetails = details?.takeIf { it.isNotBlank() } ?: buildDefaultSelfBuildDetails(guestApkPath, staged.length(), cfg)
                    opMutex.withLock {
                        requestUserConfirmation(
                            Approval(
                                id = UUID.randomUUID().toString(),
                                action = SELF_BUILD_INSTALL_APPROVAL_ACTION,
                                packageName = app.packageName,
                                details = resolvedDetails,
                                returnToApp = false,
                            ),
                            timeoutMs = 180_000L,
                        )
                    }
                }
                if (runtimeMode != RUNTIME_MODE_PROOT) {
                    val verified = verifyStagedSelfBuildApk(staged)
                    val extraEnv = linkedMapOf(
                        "SOLBRAID_TARGET_VERSION" to verified.candidateVersionCode.toString(),
                        "SOLBRAID_CURRENT_VERSION" to verified.installedVersionCode.toString(),
                        "SOLBRAID_CANDIDATE_SHA256" to verified.candidateSha256,
                        "SOLBRAID_WATCHDOG_ENABLED" to cfg.watchdogEnabled.toString(),
                        "SOLBRAID_WATCHDOG_TIMEOUT" to cfg.watchdogTimeoutSec.toString(),
                    )
                    app.applicationInfo.sourceDir?.takeIf { it.startsWith("/") && it.endsWith(".apk") }?.let {
                        extraEnv["SOLBRAID_CURRENT_APK"] = it
                    }
                    app.applicationInfo.splitSourceDirs
                        ?.filter { it.startsWith("/") && it.endsWith(".apk") }
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { splits ->
                            extraEnv["SOLBRAID_CURRENT_SPLIT_APKS"] = splits.joinToString("\n") { "package:$it" }
                        }
                    val command = RuntimeKeepAliveManager.trustedHostScriptCommand(
                        context = app,
                        entry = "self-update-watchdog.sh",
                        arguments = listOf("--spawn", staged.absolutePath),
                        extraEnv = extraEnv,
                    )
                    stagedLeases.handOff(staged)
                    handedOff = true
                    val result = fileManager.rootDaemon.exec(command, retryOnDisconnect = false)
                    if (result.exitCode != 0) {
                        stagedLeases.releaseFailedHandoff(staged)
                        error("启动自更新失败：${result.stdout.take(300)}")
                    }
                    val resp = extractLastJsonObject(result.stdout)
                        ?: throw IllegalStateException("自更新看门狗返回格式异常：${result.stdout.take(300)}")
                    val txId = resp.optString("txId").trim()
                    if (txId.isNotEmpty()) {
                        startPostHandoffWatchdogMonitor(txId, cfg.watchdogTimeoutSec)
                    }
                    return@withLock resp
                }
                val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", staged)
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                withContext(Dispatchers.Main) {
                    stagedLeases.handOff(staged)
                    try {
                        app.startActivity(intent)
                    } catch (failure: Exception) {
                        stagedLeases.releaseFailedHandoff(staged)
                        throw failure
                    }
                    handedOff = true
                }
                JSONObject().put("ok", true).put("mode", "android_system_installer")
                    .put("apkPath", guestApkPath).put("stagedPath", staged.absolutePath)
                    .put("message", "已调起系统安装器，请确认更新")
            } catch (error: Exception) {
                if (!handedOff) stagedLeases.discard(staged)
                throw error
            }
        }
    }
}
