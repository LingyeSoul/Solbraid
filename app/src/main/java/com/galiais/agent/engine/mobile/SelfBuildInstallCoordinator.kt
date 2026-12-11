package com.galiais.agent.engine.mobile

import androidx.compose.runtime.Immutable

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

enum class DeferredInstallPhase {
    /** 已完成编译与签名校验，等待当前运行的 Agent 回合结束。 */
    WAITING_FOR_IDLE,
    /** 所有 Agent 已空闲，短暂等待会话记录落盘后自动触发安装。 */
    SETTLING,
    /** 弹窗确认模式下正在等待用户确认安装。 */
    CONFIRMING,
    /** 正在交由看门狗或系统安装器执行更新重启。 */
    INSTALLING,
}

@Immutable
data class PendingSelfBuildInstall(
    val id: String,
    val guestApkPath: String,
    val stagedApkPath: String,
    val fileName: String,
    val requireConfirmation: Boolean,
    val details: String,
    val phase: DeferredInstallPhase,
    val queuedAtMs: Long = System.currentTimeMillis(),
)

/**
 * 延迟自更新安装协调器：
 * 当 Agent 在运行回合中调用 `solbraid_self_build(action="build_and_apply")` 时，
 * 先同步完成编译与签名校验，并将已校验的暂存 APK 交由本协调器托管；
 * 等全部 Agent 回合自然结束且连续空闲 [settleDelayMs] 毫秒（确保会话与步骤清单完整落盘）后，
 * 再自动触发看门狗安装重启（或在弹窗模式下弹出确认窗口），根治重装中断导致「Agent 已停止」的问题。
 */
class SelfBuildInstallCoordinator(
    private val scope: CoroutineScope,
    private val agentBusyFlow: StateFlow<Boolean>,
    private val settleDelayMs: Long = 2_000L,
    private val executeInstall: suspend (PendingSelfBuildInstall) -> Unit,
    private val onCleanupStaged: (String) -> Unit = { path -> discardStagedFiles(File(path)) },
    private val onNotify: (String) -> Unit = {},
) {
    private val lock = Any()
    private val pendingFlow = MutableStateFlow<PendingSelfBuildInstall?>(null)
    val pendingInstall: StateFlow<PendingSelfBuildInstall?> = pendingFlow.asStateFlow()

    private var current: PendingSelfBuildInstall? = null
    private var watcherJob: Job? = null
    private var triggeredId: String? = null

    fun schedule(install: PendingSelfBuildInstall) {
        val stalePath: String?
        synchronized(lock) {
            if (current?.id != triggeredId) watcherJob?.cancel()
            watcherJob = null
            stalePath = current?.takeIf { triggeredId != it.id }?.stagedApkPath
            val initialPhase = if (agentBusyFlow.value) {
                DeferredInstallPhase.WAITING_FOR_IDLE
            } else {
                DeferredInstallPhase.SETTLING
            }
            val queued = install.copy(phase = initialPhase)
            current = queued
            pendingFlow.value = queued
            watcherJob = scope.launch {
                watchUntilIdleAndTrigger(queued)
            }
        }
        if (stalePath != null && stalePath != install.stagedApkPath) {
            onCleanupStaged(stalePath)
        }
    }

    /** 用户在横幅点击「立即安装」时跳过等待直接触发。 */
    fun installNow(id: String? = null): Boolean {
        val target: PendingSelfBuildInstall = synchronized(lock) {
            val item = current ?: return false
            if (id != null && item.id != id) return false
            if (triggeredId == item.id) return false
            watcherJob?.cancel()
            watcherJob = null
            item
        }
        scope.launch { triggerExecution(target) }
        return true
    }

    /** 取消尚未开始安装的待安装任务（同时清理 cache 暂存副本，保留原始编译产物）。 */
    fun cancel(reason: String? = null, id: String? = null): Boolean {
        val removed: PendingSelfBuildInstall = synchronized(lock) {
            val item = current ?: return false
            if (id != null && item.id != id) return false
            if (triggeredId == item.id) return false
            watcherJob?.cancel()
            watcherJob = null
            current = null
            pendingFlow.value = null
            item
        }
        onCleanupStaged(removed.stagedApkPath)
        if (!reason.isNullOrBlank()) onNotify(reason)
        return true
    }

    private suspend fun watchUntilIdleAndTrigger(initial: PendingSelfBuildInstall) {
        try {
            while (true) {
                if (agentBusyFlow.value) {
                    updatePhase(initial.id, DeferredInstallPhase.WAITING_FOR_IDLE)
                    agentBusyFlow.first { !it }
                }
                updatePhase(initial.id, DeferredInstallPhase.SETTLING)
                val becameBusyAgain = if (settleDelayMs > 0L) {
                    withTimeoutOrNull(settleDelayMs) {
                        agentBusyFlow.first { it }
                        true
                    } ?: false
                } else {
                    agentBusyFlow.value
                }
                if (!becameBusyAgain) break
            }
            triggerExecution(initial)
        } catch (cancel: CancellationException) {
            throw cancel
        }
    }

    private fun updatePhase(id: String, phase: DeferredInstallPhase) {
        synchronized(lock) {
            val item = current ?: return
            if (item.id != id || triggeredId == id) return
            val updated = item.copy(phase = phase)
            current = updated
            pendingFlow.value = updated
        }
    }

    private suspend fun triggerExecution(initial: PendingSelfBuildInstall) {
        val active: PendingSelfBuildInstall = synchronized(lock) {
            val item = current ?: return
            if (item.id != initial.id || triggeredId == item.id) return
            triggeredId = item.id
            val nextPhase = if (item.requireConfirmation) {
                DeferredInstallPhase.CONFIRMING
            } else {
                DeferredInstallPhase.INSTALLING
            }
            val updated = item.copy(phase = nextPhase)
            current = updated
            pendingFlow.value = updated
            updated
        }
        try {
            executeInstall(active)
        } catch (cancel: CancellationException) {
            onCleanupStaged(active.stagedApkPath)
            throw cancel
        } catch (err: Exception) {
            onCleanupStaged(active.stagedApkPath)
            val msg = err.message.orEmpty()
            val userDeclined = active.requireConfirmation && ("拒绝" in msg || "超时" in msg || "取消" in msg)
            onNotify(
                if (userDeclined) "已暂缓安装，编译好的 APK 已保留在本地"
                else "自动安装未完成：${msg.ifBlank { "未知错误" }}",
            )
        } finally {
            synchronized(lock) {
                if (current?.id == active.id) {
                    current = null
                    pendingFlow.value = null
                }
            }
        }
    }
}

private fun discardStagedFiles(apk: File) {
    val dm = File(apk.parentFile, apk.nameWithoutExtension + ".dm")
    for (file in listOf(apk, dm, File(dm.path + ".tmp"), File(apk.path + ".tmp"))) file.delete()
}

/** The watchdog unlinks its source only after copying both files. An ambiguous
 * IPC disconnect leaves the same grace period as the system installer. */
internal class StagedApkLeases {
    private val active = mutableSetOf<File>()
    private val handedOff = mutableMapOf<File, Long>()
    private val retentionMs = 30 * 60_000L

    @Synchronized fun acquire(apk: File) { active.add(apk) }

    @Synchronized fun handOff(apk: File) {
        val now = System.currentTimeMillis()
        // Persist the grace period across package replacement or host process death.
        for (file in listOf(apk, File(apk.parentFile, apk.nameWithoutExtension + ".dm"))) {
            if (file.exists()) check(file.setLastModified(now))
        }
        handedOff[apk] = now
        active.remove(apk)
    }

    @Synchronized fun discard(apk: File) {
        if (apk in handedOff) return
        active.remove(apk)
        discardStagedFiles(apk)
    }

    @Synchronized fun releaseFailedHandoff(apk: File) {
        handedOff.remove(apk)
        discard(apk)
    }

    @Synchronized fun prune(directory: File) {
        val cutoff = System.currentTimeMillis() - retentionMs
        handedOff.entries.removeAll { it.value <= cutoff }
        directory.listFiles()?.forEach { file ->
            val artifact = File(directory, file.name.removeSuffix(".tmp"))
            if (!artifact.name.startsWith("solbraid-") || artifact.extension !in setOf("apk", "dm")) return@forEach
            val apk = File(directory, artifact.nameWithoutExtension + ".apk")
            if (apk !in active && apk !in handedOff && file.lastModified() <= cutoff) file.delete()
        }
    }
}

internal fun extractLastJsonObject(raw: String): JSONObject? {
    val trimmed = raw.trim()
    if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
        runCatching { return JSONObject(trimmed) }
    }
    for (line in raw.lineSequence().map { it.trim() }.toList().asReversed()) {
        if (line.startsWith("{") && line.endsWith("}")) {
            runCatching { return JSONObject(line) }
        }
    }
    return null
}

internal fun computeFileSha256Hex(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(64 * 1024)
    file.inputStream().use { input ->
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

internal fun parseSelfBuildHostStatus(raw: String): JSONObject {
    val data = extractLastJsonObject(raw)
        ?: throw IllegalStateException("自更新状态 JSON 解析失败：${raw.take(240)}")
    return JSONObject()
        .put("hasBackup", data.optBoolean("hasBackup", false))
        .put("backupApk", data.optString("backupApk", ""))
        .put("backupGeneration", data.optString("backupGeneration", ""))
        .put("backupVersionCode", data.optLong("backupVersionCode", 0L))
        .put("backupSizeBytes", data.optLong("backupSizeBytes", 0L))
        .put("backupCreatedTs", data.optLong("backupCreatedTs", 0L))
        .put("watchdogActive", data.optBoolean("active", false))
        .put("watchdogActivePid", data.optInt("activePid", 0))
        .put("watchdogActiveTxId", data.optString("activeTxId", ""))
        .put("diskFreeMb", data.optLong("diskFreeMb", 0L))
        .put("watchdogLogFile", data.optString("logFile", ""))
        .put("watchdogLogTail", data.optString("logTail", ""))
        .put("heartbeat", data.optJSONObject("heartbeat") ?: JSONObject())
        .put("watchdogStatus", data.optJSONObject("status") ?: JSONObject())
}

internal fun watchdogPhaseLabel(phase: String): String = when (phase) {
    "preparing" -> "准备与备份"
    "installing" -> "安装中"
    "verifying" -> "首帧心跳校验"
    "healthy" -> "健康通过"
    "installed_no_watchdog" -> "已直接安装"
    "rolling_back" -> "正在回滚"
    "verifying_rollback" -> "回滚校验中"
    "rolled_back" -> "已回滚"
    "backup_failed" -> "旧版备份失败"
    "insufficient_space" -> "空间不足"
    "stage_failed" -> "候选包校验失败"
    "install_failed" -> "安装失败"
    "rollback_launch_failed" -> "回滚后未确认首帧"
    "rollback_failed" -> "回滚安装失败"
    "rollback_unavailable" -> "无可用回滚点"
    "error" -> "执行错误"
    else -> phase.ifBlank { "未知状态" }
}

private val WATCHDOG_TERMINAL_FAILURE_PHASES = setOf(
    "backup_failed",
    "insufficient_space",
    "stage_failed",
    "install_failed",
    "error",
    "rollback_failed",
    "rollback_unavailable",
    "rollback_launch_failed",
)

internal fun isWatchdogTerminalPhase(phase: String): Boolean =
    phase in WATCHDOG_TERMINAL_FAILURE_PHASES || phase in setOf("healthy", "installed_no_watchdog", "rolled_back")

internal fun formatWatchdogOutcomeNotice(
    status: JSONObject,
    expectedTxId: String? = null,
    nowMs: Long = System.currentTimeMillis(),
    maxAgeMs: Long = 5 * 60_000L,
): String? {
    val phase = status.optString("phase").trim()
    if (phase.isEmpty()) return null
    val txId = status.optString("txId").trim()
    val ok = status.optBoolean("ok", false)
    val rolledBack = status.optBoolean("rolledBack", false)
    val detail = status.optString("detail").trim()

    if (expectedTxId != null) {
        if (txId != expectedTxId) return null
        if (phase in WATCHDOG_TERMINAL_FAILURE_PHASES) {
            val label = watchdogPhaseLabel(phase)
            return if (detail.isNotEmpty()) "自更新看门狗已中止（$label）：$detail"
            else "自更新看门狗已中止（$label）"
        }
        if (phase == "rolled_back" && !ok) {
            return detail.ifEmpty { "新版本启动异常，看门狗已自动回滚至上一稳定版本" }
        }
        return null
    }

    val ts = status.optLong("ts", 0L)
    if (ts <= 0L || (nowMs - ts) > maxAgeMs || (ts - nowMs) > 60_000L) return null
    return when {
        phase == "rolled_back" && rolledBack && !ok ->
            detail.ifEmpty { "新版本启动异常，看门狗已自动回滚至上一稳定版本" }
        phase in setOf("rollback_launch_failed", "rollback_failed", "rollback_unavailable") ->
            "看门狗回滚告警（${watchdogPhaseLabel(phase)}）：${detail.ifEmpty { "请检查看门狗日志" }}"
        else -> null
    }
}
