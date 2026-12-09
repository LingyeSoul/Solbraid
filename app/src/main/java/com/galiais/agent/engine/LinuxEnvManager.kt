package com.galiais.agent.engine

import android.app.Application
import android.net.Uri
import android.os.Process
import android.util.Log
import com.galiais.agent.LinuxRuntime
import com.galiais.agent.RunControl
import com.galiais.agent.launchPlatformProcess
import com.galiais.agent.quote
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** 多 Linux 环境管理器（Root chroot + 免 Root PRoot，全发行版生命周期、快照、挂载、网络、换源与服务管控）。 */
class LinuxEnvManager(
    private val app: Application,
    private val runtime: RuntimeClient,
    private val settings: AppSettings,
    private val onNotify: (String) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val statesFlow = MutableStateFlow<Map<String, LinuxEnvRuntimeState>>(emptyMap())
    val states: StateFlow<Map<String, LinuxEnvRuntimeState>> = statesFlow.asStateFlow()

    private val activeTaskFlow = MutableStateFlow<String?>(null)
    val activeTask: StateFlow<String?> = activeTaskFlow.asStateFlow()

    init {
        refreshAllStates()
    }

    fun getEnv(envId: String): LinuxEnvConfig =
        settings.state.value.linuxEnvs.firstOrNull { it.id == envId }
            ?: LinuxEnvConfig.defaultPrimary(settings.state.value.effectiveRuntimeMode)

    fun refreshAllStates() {
        scope.launch {
            val envs = settings.state.value.linuxEnvs
            val next = withContext(Dispatchers.IO) {
                envs.associate { env ->
                    val root = LinuxEnvOps.resolveEnvRoot(app, env)
                    val installed = if (env.isPrimaryDefault) {
                        File(root, ".galiais-ready").isFile
                    } else {
                        File(root, ".galiais-ready").isFile || File(root, "bin").isDirectory || File(root, "usr/bin").isDirectory
                    }
                    val phase = when {
                        env.isPrimaryDefault && runtime.snapshot.value.ready -> "running"
                        !installed -> "stopped"
                        else -> statesFlow.value[env.id]?.phase?.takeIf { it != "installing" } ?: "stopped"
                    }
                    val (disk, ws, cache) = if (installed) LinuxEnvOps.computeSafeDiskStats(app, env) else Triple(0L, 0L, 0L)
                    env.id to LinuxEnvRuntimeState(
                        envId = env.id,
                        phase = phase,
                        installed = installed,
                        diskBytes = disk,
                        workspaceBytes = ws,
                        cacheBytes = cache,
                    )
                }
            }
            statesFlow.value = next
        }
    }

    private fun updateEnvState(envId: String, transform: (LinuxEnvRuntimeState) -> LinuxEnvRuntimeState) {
        val cur = statesFlow.value[envId] ?: LinuxEnvRuntimeState(envId = envId)
        statesFlow.value = statesFlow.value + (envId to transform(cur))
    }

    /** 保存环境配置（自动同步自定义挂载清单与基础安全字段）。 */
    fun saveEnvConfig(config: LinuxEnvConfig): LinuxEnvConfig {
        val normalized = config.normalized()
        settings.saveLinuxEnv(normalized)
        runCatching { LinuxEnvOps.writeExtraMountsFile(app, normalized) }
        refreshAllStates()
        return normalized
    }

    /** 在线查询镜像站中指定发行版的全部可用版本号，供用户实时挑选历史版或最新版。 */
    suspend fun listOnlineVersions(lxcDistroKey: String, mirrorPreset: String = "tuna"): List<String> = withContext(Dispatchers.IO) {
        if (runtime.hubAvailable) {
            val res = runCatching {
                runtime.hubRequest("linux/listDistroVersions", jsonOf("lxcDistroKey" to lxcDistroKey, "mirrorPreset" to mirrorPreset), timeoutMs = 15_000)
            }.getOrNull()
            val arr = res?.optJSONArray("versions")
            if (arr != null && arr.length() > 0) {
                return@withContext (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
            }
        }
        val bases = when (mirrorPreset.lowercase()) {
            "ustc" -> listOf("https://mirrors.ustc.edu.cn/lxc-images/images", "https://images.linuxcontainers.org/images")
            "official", "aliyun" -> listOf("https://images.linuxcontainers.org/images", "https://mirrors.tuna.tsinghua.edu.cn/lxc-images/images")
            else -> listOf("https://mirrors.tuna.tsinghua.edu.cn/lxc-images/images", "https://images.linuxcontainers.org/images")
        }
        var lastErr: Exception? = null
        for (base in bases) {
            try {
                val conn = (URL("$base/$lxcDistroKey/").openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 12_000
                    readTimeout = 12_000
                }
                if (conn.responseCode !in 200..299) {
                    lastErr = IllegalStateException("HTTP ${conn.responseCode}")
                    continue
                }
                val html = conn.inputStream.bufferedReader().use { it.readText() }
                val versions = Regex("""href="([a-zA-Z0-9._-]+)/"""").findAll(html)
                    .map { it.groupValues[1] }
                    .filter { it.isNotBlank() && it != ".." && !it.startsWith(".") }
                    .distinct()
                    .sortedWith(::compareVersionDesc)
                    .toList()
                if (versions.isNotEmpty()) return@withContext versions
            } catch (err: Exception) {
                lastErr = err
            }
        }
        error("获取在线版本列表失败：${lastErr?.message ?: "目录为空"}")
    }

    /** 创建并安装任意发行版与指定版本（优先镜像站 LXC / 直链，不存在时自动回退官方源或 OCI 镜像）。 */
    suspend fun createFromPreset(
        name: String,
        preset: LinuxDistroPreset,
        backend: String,
        mirrorPreset: String = "tuna",
    ): LinuxEnvConfig {
        val arch = LinuxEnvOps.hostArch()
        val id = LinuxEnvConfig.newShortEnvId()
        val config = LinuxEnvConfig(
            id = id,
            name = name.ifBlank { preset.label },
            distroId = preset.distroId,
            distroVersion = preset.version,
            distroLabel = preset.label,
            arch = arch,
            backend = backend,
            sourceKind = "builtin",
            sourceRef = "${preset.distroId}:${preset.version}",
            isMusl = preset.isMusl,
            tuning = LinuxRuntimeTuning(loginShell = preset.defaultShell),
            distroOps = LinuxDistroOpsConfig(mirrorPreset = mirrorPreset),
        ).normalized()
        settings.saveLinuxEnv(config)
        updateEnvState(config.id) { it.copy(phase = "installing", progressMessage = "准备下载 ${preset.label}…", lastError = "") }
        activeTaskFlow.value = "正在安装 ${config.name}…"
        return try {
            val root = LinuxEnvOps.resolveEnvRoot(app, config)
            withContext(Dispatchers.IO) {
                if (config.isMusl) LinuxEnvOps.ensureAlpineGlibcLayer(app)
                val primaryUrl = if (arch == "amd64") preset.rootfsUrlX86_64 else preset.rootfsUrlArm64
                val fallbackDirect = if (arch == "amd64") preset.fallbackUrlX86_64 else preset.fallbackUrlArm64
                val officialFallbackUrl = LinuxDistroCatalog.buildLxcIndexUrl(
                    preset.lxcDistroKey,
                    preset.lxcRelease,
                    arch,
                    "official",
                    preset.lxcVariant,
                )
                val candidateUrls = listOf(primaryUrl, fallbackDirect, officialFallbackUrl)
                    .filter { it.isNotBlank() }
                    .distinct()
                var downloaded = false
                var lastErr: Exception? = null
                val archive = File(app.cacheDir, "lx-dl-${config.id}.tar.archive")
                try {
                    for (cand in candidateUrls) {
                        try {
                            val resolved = if (cand.endsWith("/")) resolveLxcIndexUrl(cand) else cand
                            updateEnvState(config.id) { it.copy(progressMessage = "正在下载 RootFS 镜像…") }
                            downloadFile(resolved, archive)
                            updateEnvState(config.id) { it.copy(progressMessage = "正在解压 RootFS…") }
                            extractRootfsArchive(archive, root, config)
                            downloaded = true
                            break
                        } catch (err: Exception) {
                            lastErr = err
                            archive.delete()
                        }
                    }
                    if (!downloaded) {
                        if (runtime.hubAvailable && preset.defaultOciRef.isNotBlank()) {
                            updateEnvState(config.id) { it.copy(progressMessage = "镜像站未命中，自动拉取 OCI 镜像 ${preset.defaultOciRef}…") }
                            pullOciIntoRoot(preset.defaultOciRef, arch, root, config)
                        } else {
                            throw lastErr ?: IllegalStateException("未能下载 ${preset.label} 镜像")
                        }
                    }
                    provisionGuestBaseDirs(root, config)
                } finally {
                    archive.delete()
                }
            }
            val detected = runCatching { detectDistro(config.id) }.getOrNull()
            val finalCfg = if (detected != null) {
                saveEnvConfig(
                    config.copy(
                        isMusl = config.isMusl || detected.optBoolean("isMusl", false),
                    ),
                )
            } else config
            if (mirrorPreset != "official") {
                runCatching { applyMirrors(finalCfg.id, mirrorPreset) }
            }
            updateEnvState(finalCfg.id) { it.copy(phase = "stopped", installed = true, progressMessage = "") }
            refreshAllStates()
            onNotify("已安装 ${finalCfg.name}")
            finalCfg
        } catch (err: Exception) {
            updateEnvState(config.id) { it.copy(phase = "error", lastError = err.message ?: "安装失败", progressMessage = "") }
            throw err
        } finally {
            activeTaskFlow.value = null
        }
    }

    /** 通过 Docker / OCI Registry v2 直接拉取任意镜像作为独立 Linux 环境。 */
    suspend fun createFromOci(name: String, imageRef: String, backend: String): LinuxEnvConfig {
        val ref = imageRef.trim()
        require(ref.isNotEmpty()) { "请输入有效的镜像名称，例如 alpine:3.21 或 python:3.12-slim" }
        val arch = LinuxEnvOps.hostArch()
        val id = LinuxEnvConfig.newShortEnvId()
        val isMusl = ref.contains("alpine", ignoreCase = true)
        val config = LinuxEnvConfig(
            id = id,
            name = name.ifBlank { ref.substringAfterLast('/') },
            distroId = if (isMusl) "alpine" else "custom",
            distroVersion = ref.substringAfter(':', "latest"),
            distroLabel = ref,
            arch = arch,
            backend = backend,
            sourceKind = "oci",
            sourceRef = ref,
            isMusl = isMusl,
        ).normalized()
        settings.saveLinuxEnv(config)
        updateEnvState(config.id) { it.copy(phase = "installing", progressMessage = "正在拉取 OCI 镜像 $ref…", lastError = "") }
        activeTaskFlow.value = "正在拉取镜像 $ref…"
        return try {
            val root = LinuxEnvOps.resolveEnvRoot(app, config)
            withContext(Dispatchers.IO) {
                if (isMusl) LinuxEnvOps.ensureAlpineGlibcLayer(app)
                pullOciIntoRoot(ref, arch, root, config)
                provisionGuestBaseDirs(root, config)
            }
            val detected = runCatching { detectDistro(config.id) }.getOrNull()
            val finalCfg = if (detected != null) saveEnvConfig(config.copy(
                distroId = detected.optString("id", config.distroId),
                distroVersion = detected.optString("version", config.distroVersion),
                distroLabel = detected.optString("prettyName", config.distroLabel),
                isMusl = detected.optBoolean("isMusl", config.isMusl),
            )) else config
            if (finalCfg.isMusl) withContext(Dispatchers.IO) { LinuxEnvOps.ensureAlpineGlibcLayer(app) }
            updateEnvState(finalCfg.id) { it.copy(phase = "stopped", installed = true, progressMessage = "") }
            refreshAllStates()
            onNotify("已拉取 OCI 环境：${finalCfg.name}")
            finalCfg
        } catch (err: Exception) {
            updateEnvState(config.id) { it.copy(phase = "error", lastError = err.message ?: "OCI 拉取失败", progressMessage = "") }
            throw err
        } finally {
            activeTaskFlow.value = null
        }
    }

    /** 从本地 `.tar.gz` / `.tar.xz` / `.tar.zst` rootfs 压缩包导入独立 Linux 环境。 */
    suspend fun createFromLocalTar(name: String, uri: Uri, backend: String, distroHint: String = "custom"): LinuxEnvConfig {
        val id = LinuxEnvConfig.newShortEnvId()
        val isMusl = distroHint.equals("alpine", ignoreCase = true)
        val config = LinuxEnvConfig(
            id = id,
            name = name.ifBlank { "本地导入 $id" },
            distroId = distroHint.lowercase().ifBlank { "custom" },
            distroVersion = "local",
            distroLabel = name.ifBlank { "本地 RootFS" },
            arch = LinuxEnvOps.hostArch(),
            backend = backend,
            sourceKind = "tar",
            sourceRef = uri.lastPathSegment ?: "local.tar",
            isMusl = isMusl,
        ).normalized()
        settings.saveLinuxEnv(config)
        updateEnvState(config.id) { it.copy(phase = "installing", progressMessage = "正在读取本地 RootFS 压缩包…") }
        activeTaskFlow.value = "正在导入 ${config.name}…"
        return try {
            val root = LinuxEnvOps.resolveEnvRoot(app, config)
            withContext(Dispatchers.IO) {
                if (isMusl) LinuxEnvOps.ensureAlpineGlibcLayer(app)
                val tmp = File(app.cacheDir, "lx-import-${config.id}.tar.archive")
                try {
                    app.contentResolver.openInputStream(uri)?.use { input ->
                        tmp.outputStream().use { out -> input.copyTo(out) }
                    } ?: error("无法读取所选 RootFS 文件")
                    updateEnvState(config.id) { it.copy(progressMessage = "正在解压 RootFS…") }
                    extractRootfsArchive(tmp, root, config)
                    provisionGuestBaseDirs(root, config)
                } finally { tmp.delete() }
            }
            val detected = runCatching { detectDistro(config.id) }.getOrNull()
            val finalCfg = if (detected != null) saveEnvConfig(config.copy(
                distroId = detected.optString("id", config.distroId),
                distroVersion = detected.optString("version", config.distroVersion),
                distroLabel = detected.optString("prettyName", config.distroLabel),
                isMusl = detected.optBoolean("isMusl", config.isMusl),
            )) else config
            if (finalCfg.isMusl) withContext(Dispatchers.IO) { LinuxEnvOps.ensureAlpineGlibcLayer(app) }
            updateEnvState(finalCfg.id) { it.copy(phase = "stopped", installed = true, progressMessage = "") }
            refreshAllStates()
            onNotify("已导入 Linux 环境：${finalCfg.name}")
            finalCfg
        } catch (err: Exception) {
            updateEnvState(config.id) { it.copy(phase = "error", lastError = err.message ?: "导入失败", progressMessage = "") }
            throw err
        } finally { activeTaskFlow.value = null }
    }

    /** 完整克隆已有 Linux 环境（含全部已安装软件、源与系统配置，新分配短 ID）。 */
    suspend fun cloneEnv(sourceEnvId: String, newName: String): LinuxEnvConfig {
        val src = getEnv(sourceEnvId)
        val srcRoot = LinuxEnvOps.resolveEnvRoot(app, src)
        check(srcRoot.isDirectory) { "源环境目录不存在" }
        val newId = LinuxEnvConfig.newShortEnvId()
        val copy = src.copy(
            id = newId,
            name = newName.ifBlank { "${src.name} 副本" },
            isDefault = false,
            sourceKind = "clone",
            sourceRef = src.id,
            createdAt = System.currentTimeMillis(),
        ).normalized()
        settings.saveLinuxEnv(copy)
        updateEnvState(copy.id) { it.copy(phase = "installing", progressMessage = "正在克隆 ${src.name}…") }
        activeTaskFlow.value = "正在克隆 ${src.name}…"
        return try {
            val dstRoot = LinuxEnvOps.resolveEnvRoot(app, copy)
            withContext(Dispatchers.IO) {
                dstRoot.mkdirs()
                val tarBin = resolveTarBinary()
                val cmd = "cd ${quote(srcRoot.absolutePath)} && $tarBin --one-file-system --exclude='./proc/*' --exclude='./sys/*' --exclude='./dev/*' --exclude='./tmp/*' --exclude='./opt/solbraid-profiles/*' --exclude='./opt/solbraid-oci-stage/*' --exclude='./opt/galiais-codex/*' --exclude='./opt/galiais-native/*' --exclude='./opt/galiais-glibc/*' --exclude='./sdcard/*' -cf - . | $tarBin -xf - -C ${quote(dstRoot.absolutePath)}"
                val res = if (src.backend == RUNTIME_MODE_ROOT) LinuxEnvOps.runRootOneShot(cmd, 300) else runLocalShell(cmd, 300)
                if (res.code != 0) error("克隆失败：${res.stderr.ifBlank { res.stdout }}")
                provisionGuestBaseDirs(dstRoot, copy)
            }
            updateEnvState(copy.id) { it.copy(phase = "stopped", installed = true, progressMessage = "") }
            refreshAllStates()
            onNotify("已克隆 Linux 环境：${copy.name}")
            copy
        } catch (err: Exception) {
            updateEnvState(copy.id) { it.copy(phase = "error", lastError = err.message ?: "克隆失败", progressMessage = "") }
            throw err
        } finally { activeTaskFlow.value = null }
    }

    /** 启动或唤醒环境（执行启动前/后 Hook、自动写入网络配置、启动自启后台服务）。 */
    suspend fun startEnv(envId: String) {
        val env = getEnv(envId)
        if (env.isPrimaryDefault) {
            runtime.start()
            return
        }
        updateEnvState(envId) { it.copy(phase = "starting", progressMessage = "正在准备挂载与环境…", lastError = "") }
        try {
            if (env.isMusl) withContext(Dispatchers.IO) { LinuxEnvOps.ensureAlpineGlibcLayer(app) }
            if (env.distroOps.preStartHook.isNotBlank()) {
                LinuxEnvOps.execInEnv(app, env, listOf("/bin/sh", "-lc", env.distroOps.preStartHook), 60)
            }
            applyNetworkConfig(envId)
            val probe = LinuxEnvOps.execInEnv(app, env, listOf("/bin/sh", "-c", "uname -a"), 30)
            if (probe.code != 0) error(probe.stderr.ifBlank { probe.stdout }.ifBlank { "环境自检失败" })
            if (env.distroOps.postStartHook.isNotBlank()) {
                LinuxEnvOps.execInEnv(app, env, listOf("/bin/sh", "-lc", env.distroOps.postStartHook), 60)
            }
            for (svc in env.distroOps.services.filter { it.autoStart }) {
                runCatching { startService(envId, svc) }
            }
            updateEnvState(envId) { it.copy(phase = "running", installed = true, progressMessage = "") }
            onNotify("已启动环境：${env.name}")
        } catch (err: Exception) {
            updateEnvState(envId) { it.copy(phase = "error", lastError = err.message ?: "启动失败", progressMessage = "") }
            throw err
        }
    }

    /** 停止单个 Linux 环境（仅精准终止该环境内进程并按逆序安全卸载，不影响默认环境及其他发行版）。 */
    suspend fun stopEnv(envId: String) {
        val env = getEnv(envId)
        if (env.isPrimaryDefault) {
            runtime.stop()
            return
        }
        val root = LinuxEnvOps.resolveEnvRoot(app, env)
        withContext(Dispatchers.IO) {
            if (env.backend == RUNTIME_MODE_ROOT) {
                LinuxEnvOps.runRootOneShot(LinuxEnvOps.buildSafeUnmountAndDeleteScript(root, deleteAfterUnmount = false), 30)
            }
        }
        updateEnvState(envId) { it.copy(phase = "stopped", activeProcesses = 0, progressMessage = "") }
        onNotify("已停止环境：${env.name}")
    }

    /** Fail-Closed 彻底删除非默认 Linux 环境（硬校验零残余挂载后才执行 rm -rf，保护 /sdcard 与 /shared）。 */
    suspend fun deleteEnv(envId: String) {
        val env = getEnv(envId)
        require(!env.isPrimaryDefault) { "不能直接删除默认主环境，请在运行环境维护中使用重置/卸载" }
        val root = LinuxEnvOps.resolveEnvRoot(app, env)
        activeTaskFlow.value = "正在安全卸载并删除 ${env.name}…"
        try {
            withContext(Dispatchers.IO) {
                if (env.backend == RUNTIME_MODE_ROOT) {
                    val res = LinuxEnvOps.runRootOneShot(LinuxEnvOps.buildSafeUnmountAndDeleteScript(root, deleteAfterUnmount = true), 60)
                    if (res.code == 42 || res.stderr.contains("ABORT_MOUNT_STILL_ACTIVE")) {
                        error("检测到仍有活跃挂载点未卸载，已终止删除以保护外部目录，请先停止占用进程后重试")
                    }
                    if (res.code != 0 && root.exists()) error("删除目录失败：${res.stderr.ifBlank { res.stdout }}")
                } else {
                    if (root.exists()) check(root.deleteRecursively()) { "无法删除 PRoot 环境目录" }
                }
                File(app.filesDir, "lx-mounts-${env.id}.list").delete()
                File(app.filesDir, "lx-env-${env.id}.env").delete()
                File(app.filesDir, ".linux-mount-${env.id}.lock").delete()
                LinuxEnvOps.stageDir(app, env.id).deleteRecursively()
                LinuxEnvOps.backupsDir(app, env.id).deleteRecursively()
            }
            settings.deleteLinuxEnv(envId)
            statesFlow.value = statesFlow.value - envId
            onNotify("已删除环境 ${env.name}")
        } finally { activeTaskFlow.value = null }
    }

    /** 导出环境快照（`.tar.gz`）并自动按保留策略修剪旧备份。 */
    suspend fun exportSnapshot(envId: String, destFile: File? = null): File {
        val env = getEnv(envId)
        val root = LinuxEnvOps.resolveEnvRoot(app, env)
        check(root.isDirectory) { "环境目录不存在" }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        val target = destFile ?: File(LinuxEnvOps.backupsDir(app, env.id), "${env.id}-$stamp.tar.gz")
        activeTaskFlow.value = "正在导出 ${env.name} 快照…"
        return try {
            withContext(Dispatchers.IO) {
                target.parentFile?.mkdirs()
                val tarBin = resolveTarBinary()
                val excludeWs = if (!env.backup.includeWorkspace) "--exclude='./home/*/workspace/*'" else ""
                val excludeCache = if (!env.backup.includeCache) "--exclude='./var/cache/*' --exclude='./tmp/*'" else ""
                val cmd = "cd ${quote(root.absolutePath)} && $tarBin --one-file-system --exclude='./proc/*' --exclude='./sys/*' --exclude='./dev/*' --exclude='./opt/solbraid-profiles/*' --exclude='./opt/solbraid-oci-stage/*' --exclude='./opt/galiais-codex/*' --exclude='./opt/galiais-native/*' --exclude='./opt/galiais-glibc/*' --exclude='./sdcard/*' $excludeWs $excludeCache -czf ${quote(target.absolutePath)} ."
                val res = if (env.backend == RUNTIME_MODE_ROOT) LinuxEnvOps.runRootOneShot(cmd, 300) else runLocalShell(cmd, 300)
                if (res.code != 0) error("快照导出失败：${res.stderr.ifBlank { res.stdout }}")
                pruneOldBackups(env)
            }
            onNotify("已导出快照：${target.name}")
            target
        } finally { activeTaskFlow.value = null }
    }

    /** 从快照 `.tar.gz` 恢复环境（保留配置元信息）。 */
    suspend fun restoreSnapshot(envId: String, snapshotFile: File) {
        val env = getEnv(envId)
        require(!env.isPrimaryDefault) { "请先克隆或创建新环境后再恢复快照" }
        check(snapshotFile.isFile) { "快照文件不存在" }
        stopEnv(envId)
        activeTaskFlow.value = "正在从快照恢复 ${env.name}…"
        try {
            val root = LinuxEnvOps.resolveEnvRoot(app, env)
            withContext(Dispatchers.IO) {
                extractRootfsArchive(snapshotFile, root, env)
                provisionGuestBaseDirs(root, env)
            }
            refreshAllStates()
            onNotify("已恢复快照：${env.name}")
        } finally { activeTaskFlow.value = null }
    }

    fun listSnapshots(envId: String): List<File> =
        LinuxEnvOps.backupsDir(app, envId).listFiles { f -> f.isFile && f.name.endsWith(".tar.gz") }
            ?.sortedByDescending { it.lastModified() }.orEmpty()

    private fun pruneOldBackups(env: LinuxEnvConfig) {
        val keep = env.backup.maxKeep.coerceAtLeast(1)
        listSnapshots(env.id).drop(keep).forEach { runCatching { it.delete() } }
    }

    /** 一键清理该环境包管理器缓存与 `/tmp`（不影响项目与配置）。 */
    suspend fun clearEnvCache(envId: String) {
        val env = getEnv(envId)
        val cmd = "rm -rf /tmp/* /var/cache/apt/archives/*.deb /var/cache/apk/* /var/cache/pacman/pkg/* /var/cache/dnf/* 2>/dev/null || true"
        LinuxEnvOps.execInEnv(app, env, listOf("/bin/sh", "-c", cmd), 30)
        refreshAllStates()
        onNotify("已清理 ${env.name} 缓存")
    }

    fun exportRecipeJson(envId: String): String = getEnv(envId).toRecipeJson()

    fun importRecipeJson(rawJson: String): LinuxEnvConfig {
        val parsed = LinuxEnvConfig.fromRecipeJson(rawJson)
        return saveEnvConfig(parsed)
    }

    /** 自动识别发行版 `/etc/os-release` 与包管理器（主环境走 Hub，子环境直接读宿主机 RootFS 避免 chroot 路径越界）。 */
    suspend fun detectDistro(envId: String): JSONObject = withContext(Dispatchers.IO) {
        val env = getEnv(envId)
        if (env.isPrimaryDefault && runtime.hubAvailable) {
            return@withContext runtime.hubRequest("linux/detectDistro", jsonOf("rootDir" to "/"), timeoutMs = 10_000)
        }
        val root = LinuxEnvOps.resolveEnvRoot(app, env)
        val osReleaseFile = File(root, "etc/os-release")
        val rawText = runCatching {
            if (osReleaseFile.canRead()) osReleaseFile.readText(Charsets.UTF_8) else null
        }.getOrNull() ?: if (env.backend == RUNTIME_MODE_ROOT) {
            LinuxEnvOps.runRootOneShot("cat ${quote(osReleaseFile.absolutePath)} 2>/dev/null || true", 10).stdout
        } else ""
        val fields = linkedMapOf<String, String>()
        rawText.lineSequence().forEach { line ->
            val t = line.trim()
            if (t.isNotEmpty() && !t.startsWith("#")) {
                val eq = t.indexOf('=')
                if (eq > 0) {
                    fields[t.substring(0, eq).trim()] = t.substring(eq + 1).trim().trim('"', '\'')
                }
            }
        }
        val id = fields["ID"]?.lowercase()?.ifBlank { null } ?: env.distroId
        val version = fields["VERSION_ID"]?.ifBlank { null } ?: env.distroVersion
        val codename = fields["VERSION_CODENAME"]?.ifBlank { null } ?: ""
        val pretty = fields["PRETTY_NAME"]?.ifBlank { null } ?: env.distroLabel.ifBlank { "$id $version".trim() }
        val hasMuslLib = listOf(File(root, "lib"), File(root, "usr/lib")).any { dir ->
            dir.listFiles()?.any { it.name.startsWith("ld-musl-") } == true
        }
        val isMusl = env.isMusl || id == "alpine" || id == "openwrt" || hasMuslLib
        JSONObject()
            .put("id", id)
            .put("version", version)
            .put("versionId", version)
            .put("codename", codename)
            .put("prettyName", pretty)
            .put("pkgManager", LinuxDistroCatalog.pkgManagerFor(id))
            .put("isMusl", isMusl)
    }

    /** 一键换源（官方 / 清华 TUNA / 中科大 USTC / 阿里云 / 自定义 URL），主子环境均精准写入目标 RootFS。 */
    suspend fun applyMirrors(envId: String, preset: String, customUrl: String = ""): JSONObject = withContext(Dispatchers.IO) {
        val env = getEnv(envId)
        val updated = saveEnvConfig(env.copy(distroOps = env.distroOps.copy(mirrorPreset = preset, customMirrorUrl = customUrl)))
        if (updated.isPrimaryDefault && runtime.hubAvailable) {
            return@withContext runtime.hubRequest(
                "linux/applyMirrors",
                jsonOf("rootDir" to "/", "distroId" to updated.distroId, "preset" to preset, "customUrl" to customUrl, "version" to updated.distroVersion),
                timeoutMs = 15_000,
            )
        }
        val detected = runCatching { detectDistro(updated.id) }.getOrNull()
        val distroId = detected?.optString("id")?.ifBlank { null } ?: updated.distroId
        val version = detected?.optString("version")?.ifBlank { null } ?: updated.distroVersion
        val codename = detected?.optString("codename").orEmpty()
        val isMusl = updated.isMusl || detected?.optBoolean("isMusl", false) == true
        val files = if (runtime.hubAvailable) {
            val res = runCatching {
                runtime.hubRequest(
                    "linux/buildMirrorFiles",
                    jsonOf("distroId" to distroId, "version" to version, "codename" to codename, "isMusl" to isMusl, "preset" to preset, "customUrl" to customUrl),
                    timeoutMs = 10_000,
                )
            }.getOrNull()
            val arr = res?.optJSONArray("files")
            buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val rel = obj.optString("file").trim()
                        val content = obj.optString("content")
                        if (rel.startsWith("/") && content.isNotBlank()) add(rel to content)
                    }
                }
            }
        } else {
            emptyList()
        }
        val root = LinuxEnvOps.resolveEnvRoot(app, updated)
        val written = JSONArray()
        for ((relPath, content) in files) {
            writeGuestFile(root, updated.backend, relPath, content)
            written.put(relPath)
        }
        JSONObject().put("ok", true).put("written", written)
    }

    /** 统一多包管理器执行（apt / apk / pacman / dnf / zypper / xbps / emerge），内置核心依赖防误删护栏。 */
    suspend fun pkgExec(envId: String, action: String, packages: List<String> = emptyList()): JSONObject {
        val env = getEnv(envId)
        val pm = LinuxDistroCatalog.pkgManagerFor(env.distroId)
        if (env.isPrimaryDefault && runtime.hubAvailable) {
            return runtime.hubRequest("linux/pkgExec", jsonOf("pm" to pm, "action" to action, "packages" to JSONArray(packages)), timeoutMs = 300_000)
        }
        val safePkgs = packages.map { it.trim() }.filter { Regex("^[a-zA-Z0-9.+:@/_-]{1,128}$").matches(it) }
        if (action == "remove") {
            val protectedSet = setOf(
                "base-files", "bash", "libc6", "libc-bin", "coreutils", "dpkg", "apt", "dash", "glibc",
                "musl", "musl-utils", "busybox", "alpine-baselayout", "apk-tools", "pacman", "dnf", "rpm",
                "zypper", "xbps", "ca-certificates", "openssl",
            )
            val hit = safePkgs.firstOrNull { it in protectedSet }
            if (hit != null) error("禁止卸载系统核心保护包：$hit")
        }
        val joined = safePkgs.joinToString(" ") { quote(it) }
        val first = safePkgs.firstOrNull()?.let { quote(it) } ?: "''"
        val cmd = when (pm) {
            "apk" -> when (action) {
                "update" -> "apk update"
                "upgrade" -> "apk upgrade"
                "install" -> "apk add --no-cache $joined"
                "remove" -> "apk del $joined"
                "search" -> "apk search $first"
                "clean" -> "rm -rf /var/cache/apk/*"
                else -> "apk info"
            }
            "pacman" -> when (action) {
                "update" -> "pacman -Sy --noconfirm"
                "upgrade" -> "pacman -Syu --noconfirm"
                "install" -> "pacman -S --noconfirm --needed $joined"
                "remove" -> "pacman -Rs --noconfirm $joined"
                "search" -> "pacman -Ss $first"
                "clean" -> "pacman -Scc --noconfirm"
                else -> "pacman -Q"
            }
            "dnf" -> when (action) {
                "update" -> "dnf makecache"
                "upgrade" -> "dnf upgrade -y"
                "install" -> "dnf install -y $joined"
                "remove" -> "dnf remove -y $joined"
                "search" -> "dnf search $first"
                "clean" -> "dnf clean all"
                else -> "dnf list installed"
            }
            "zypper" -> when (action) {
                "update" -> "zypper --non-interactive refresh"
                "upgrade" -> "zypper --non-interactive dup"
                "install" -> "zypper --non-interactive install $joined"
                "remove" -> "zypper --non-interactive remove $joined"
                "search" -> "zypper search $first"
                "clean" -> "zypper clean --all"
                else -> "zypper se --installed-only"
            }
            "xbps" -> when (action) {
                "update" -> "xbps-install -S"
                "upgrade" -> "xbps-install -Suy"
                "install" -> "xbps-install -Sy $joined"
                "remove" -> "xbps-remove -Ry $joined"
                "search" -> "xbps-query -Rs $first"
                "clean" -> "xbps-remove -O"
                else -> "xbps-query -l"
            }
            "emerge" -> when (action) {
                "update" -> "emerge --sync"
                "upgrade" -> "emerge -uDN @world"
                "install" -> "emerge --quiet-build=y $joined"
                "remove" -> "emerge --depclean $joined"
                "search" -> "emerge --search $first"
                "clean" -> "eclean-dist -d"
                else -> "qlist -I"
            }
            else -> when (action) {
                "update" -> "apt-get update"
                "upgrade" -> "DEBIAN_FRONTEND=noninteractive apt-get upgrade -y"
                "install" -> "DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends $joined"
                "remove" -> "DEBIAN_FRONTEND=noninteractive apt-get remove -y $joined"
                "search" -> "apt-cache search $first"
                "clean" -> "apt-get clean && apt-get autoremove -y"
                else -> "dpkg -l"
            }
        }
        val res = LinuxEnvOps.execInEnv(app, env, listOf("/bin/sh", "-c", cmd), 300)
        return JSONObject().put("ok", res.code == 0).put("code", res.code).put("stdout", res.stdout).put("stderr", res.stderr)
    }

    /** 将独立 DNS / `/etc/hosts` / hostname 写入指定环境。 */
    suspend fun applyNetworkConfig(envId: String) {
        val env = getEnv(envId)
        val root = LinuxEnvOps.resolveEnvRoot(app, env)
        withContext(Dispatchers.IO) {
            if (env.network.dnsMode == "custom" && env.network.dnsServers.isNotEmpty()) {
                val content = env.network.dnsServers.joinToString("\n") { "nameserver $it" } + "\n"
                runCatching { writeGuestFile(root, env.backend, "/etc/resolv.conf", content) }
            }
            if (env.network.hostsEntries.isNotEmpty()) {
                val base = "127.0.0.1 localhost ${env.network.hostname.ifBlank { "solbraid" }}\n::1 localhost\n"
                runCatching { writeGuestFile(root, env.backend, "/etc/hosts", base + env.network.hostsEntries.joinToString("\n") + "\n") }
            }
            if (env.network.hostname.isNotBlank()) {
                runCatching { writeGuestFile(root, env.backend, "/etc/hostname", env.network.hostname + "\n") }
            }
        }
    }

    suspend fun startService(envId: String, service: LinuxManagedService): JSONObject {
        val env = getEnv(envId)
        if (env.isPrimaryDefault && runtime.hubAvailable) {
            return runtime.hubRequest("linux/services", jsonOf("action" to "start", "service" to service.toJson()), timeoutMs = 15_000)
        }
        val logPath = "/tmp/solbraid-svc-${service.id}.log"
        val cmd = "cd ${quote(service.cwd)} && nohup /bin/sh -lc ${quote(service.command)} >$logPath 2>&1 </dev/null & echo \$!"
        val res = LinuxEnvOps.execInEnv(app, env, listOf("/bin/sh", "-c", cmd), 20)
        return JSONObject().put("ok", res.code == 0).put("pid", res.stdout.trim().toIntOrNull() ?: 0)
    }

    suspend fun readServiceLogs(envId: String, serviceId: String): String {
        val env = getEnv(envId)
        if (env.isPrimaryDefault && runtime.hubAvailable) {
            val res = runtime.hubRequest("linux/services", jsonOf("action" to "logs", "id" to serviceId), timeoutMs = 10_000)
            return res.optString("logs", "")
        }
        val res = LinuxEnvOps.execInEnv(app, env, listOf("/bin/sh", "-c", "tail -n 120 /tmp/solbraid-svc-${serviceId}.log 2>/dev/null || true"), 15)
        return res.stdout
    }

    /** 为非默认 Linux 环境拉起一次性本地回环 PTY 桥接器，返回 (port, token) 供统一多标签终端直连。 */
    suspend fun spawnEnvTerminalBridge(envId: String, cwd: String, cols: Int, rows: Int): Pair<Int, String> = withContext(Dispatchers.IO) {
        val env = getEnv(envId)
        if (env.isMusl) LinuxEnvOps.ensureAlpineGlibcLayer(app)
        val token = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "").take(16)
        val scriptName = if (env.backend == RUNTIME_MODE_PROOT) "run-proot.sh" else "run-linux.sh"
        val script = File(app.filesDir, "vm-runtime/$scriptName")
        val envMap = LinuxEnvOps.buildEnvVars(app, env)
        val args = listOf(
            "/opt/galiais-codex/usr/lib/chatgpt/resources/node",
            "/opt/galiais-codex/android/env-pty-bridge.mjs",
            token,
            env.tuning.loginShell.ifBlank { "/bin/bash" },
            cwd.ifBlank { "/home/${env.tuning.defaultUser}/workspace" },
            cols.toString(),
            rows.toString(),
        )
        val managed = launchPlatformProcess(app, env.backend, script, args, envMap)
        try {
            val reader = BufferedReader(InputStreamReader(managed.process.inputStream, Charsets.UTF_8))
            managed.acknowledge(reader)
            val line = reader.readLine()
            if (line == null) {
                val errText = runCatching { managed.process.errorStream.bufferedReader(Charsets.UTF_8).readText().trim() }.getOrDefault("")
                error(if (errText.isNotBlank()) "目标环境终端桥接启动失败：$errText" else "目标环境终端桥接启动失败")
            }
            val port = line.removePrefix("READY ").trim().toIntOrNull()
                ?: error("目标环境终端桥接返回无效端口：$line")
            kotlin.concurrent.thread(start = true, isDaemon = true, name = "solbraid-env-pty-${env.id}") {
                runCatching { managed.process.waitFor() }
                runCatching { managed.close(0) }
            }
            updateEnvState(envId) { it.copy(phase = "running", installed = true) }
            port to token
        } catch (err: Exception) {
            runCatching { managed.close(1) }
            throw err
        }
    }

    private suspend fun resolveLxcIndexUrl(indexUrl: String): String {
        if (runtime.hubAvailable) {
            val res = runCatching {
                runtime.hubRequest("linux/resolveLxcUrl", jsonOf("indexUrl" to indexUrl), timeoutMs = 20_000)
            }.getOrNull()
            res?.optString("url")?.takeIf { it.startsWith("http") }?.let { return it }
        }
        val conn = (URL(indexUrl).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 15_000
        }
        if (conn.responseCode !in 200..299) error("拉取 LXC 镜像索引失败 HTTP ${conn.responseCode}：$indexUrl")
        val html = conn.inputStream.bufferedReader().use { it.readText() }
        val dirs = Regex("""href="([0-9]{8}_[0-9]{2}(?::|%3[aA])[0-9]{2})/?"""").findAll(html)
            .map { it.groupValues[1] }
            .distinct()
            .sortedBy { it.replace("%3A", ":", ignoreCase = true) }
            .toList()
        val latest = dirs.lastOrNull() ?: error("未能解析 LXC 镜像索引：$indexUrl")
        val subUrl = "$indexUrl$latest/"
        val subConn = (URL(subUrl).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 15_000
        }
        if (subConn.responseCode in 200..299) {
            val subHtml = subConn.inputStream.bufferedReader().use { it.readText() }
            for (name in listOf("rootfs.tar.xz", "rootfs.tar.gz", "rootfs.tar.zst")) {
                if (subHtml.contains(name)) return "$subUrl$name"
            }
        }
        return "${subUrl}rootfs.tar.xz"
    }

    private fun downloadFile(urlStr: String, dest: File) {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 20_000
            readTimeout = 120_000
        }
        if (conn.responseCode !in 200..299) error("下载失败 HTTP ${conn.responseCode}：$urlStr")
        conn.inputStream.use { input -> dest.outputStream().use { out -> input.copyTo(out) } }
    }

    /** 通过主环境共享暂存卷 `/opt/solbraid-oci-stage` 拉取 OCI 镜像并原子迁入目标 RootFS 目录。 */
    private suspend fun pullOciIntoRoot(imageRef: String, arch: String, targetRoot: File, config: LinuxEnvConfig) {
        check(runtime.hubAvailable) { "拉取 OCI 镜像需要先启动主运行环境" }
        val stageHostDir = LinuxEnvOps.stageDir(app, "oci-${config.id}")
        stageHostDir.deleteRecursively()
        stageHostDir.mkdirs()
        try {
            val guestStageDir = "/opt/solbraid-oci-stage/${stageHostDir.name}"
            val res = runtime.hubRequest(
                "linux/pullOci",
                jsonOf("ref" to imageRef, "arch" to arch, "targetDir" to guestStageDir),
                timeoutMs = 600_000,
            )
            if (!res.optBoolean("ok", true)) error(res.optString("error", "OCI 镜像拉取失败"))
            promoteStageToRoot(stageHostDir, targetRoot, config.backend)
        } finally {
            stageHostDir.deleteRecursively()
        }
    }

    /** 将暂存目录原子迁入最终 RootFS 路径（Root 模式同时归整属主为 root:root）。 */
    private fun promoteStageToRoot(stageHostDir: File, targetRoot: File, backend: String) {
        targetRoot.parentFile?.mkdirs()
        if (backend == RUNTIME_MODE_ROOT) {
            val qStage = quote(stageHostDir.absolutePath)
            val qRoot = quote(targetRoot.absolutePath)
            val cmd = "rm -rf -- $qRoot && mv $qStage $qRoot && chown -R 0:0 $qRoot"
            val res = LinuxEnvOps.runRootOneShot(cmd, 120)
            if (res.code != 0) error("部署 RootFS 目录失败：${res.stderr.ifBlank { res.stdout }}")
        } else {
            if (targetRoot.exists()) targetRoot.deleteRecursively()
            if (!stageHostDir.renameTo(targetRoot)) {
                stageHostDir.copyRecursively(targetRoot, overwrite = true)
                stageHostDir.deleteRecursively()
            }
        }
    }

    private fun detectArchiveKind(archive: File): String {
        val header = ByteArray(6)
        val n = runCatching { archive.inputStream().use { it.read(header) } }.getOrDefault(0)
        if (n >= 6 && header[0] == 0xFD.toByte() && header[1] == 0x37.toByte() && header[2] == 0x7A.toByte() &&
            header[3] == 0x58.toByte() && header[4] == 0x5A.toByte() && header[5] == 0x00.toByte()
        ) return "xz"
        if (n >= 2 && header[0] == 0x1F.toByte() && header[1] == 0x8B.toByte()) return "gz"
        if (n >= 3 && header[0] == 0x42.toByte() && header[1] == 0x5A.toByte() && header[2] == 0x68.toByte()) return "bz2"
        if (n >= 4 && header[0] == 0x28.toByte() && header[1] == 0xB5.toByte() && header[2] == 0x2F.toByte() && header[3] == 0xFD.toByte()) return "zst"
        return "tar"
    }

    private suspend fun extractRootfsArchive(archive: File, targetRoot: File, config: LinuxEnvConfig) {
        val kind = detectArchiveKind(archive)
        if (config.backend == RUNTIME_MODE_ROOT) {
            targetRoot.mkdirs()
            val tarBin = resolveTarBinary()
            val qArc = quote(archive.absolutePath)
            val qRoot = quote(targetRoot.absolutePath)
            val directCmd: String? = when (kind) {
                "gz" -> "$tarBin -xzf $qArc -C $qRoot"
                "tar" -> "$tarBin -xf $qArc -C $qRoot"
                "xz", "bz2" -> buildHostDecompressPipeCmd(kind, qArc, "$tarBin -xf - -C $qRoot")
                "zst" -> "if command -v zstd >/dev/null 2>&1; then zstd -dc $qArc | $tarBin -xf - -C $qRoot; else exit 127; fi"
                else -> "$tarBin -xf $qArc -C $qRoot"
            }
            if (directCmd != null) {
                val res = LinuxEnvOps.runRootOneShot(directCmd, 300)
                if (res.code == 0) return
                if (!runtime.hubAvailable) error("解压 RootFS 失败：${res.stderr.ifBlank { res.stdout }}")
            }
            extractArchiveViaStage(archive, targetRoot, config)
            return
        }
        // 免 Root PRoot 模式：优先经由主环境暂存目录用 GNU tar + xz/bzip2/gzip 解包（借助 PRoot --link2symlink 规避 Android 10+ link(2) 拒绝）
        if (runtime.hubAvailable) {
            extractArchiveViaStage(archive, targetRoot, config)
            return
        }
        if (kind == "gz") {
            targetRoot.mkdirs()
            LinuxRuntime(app, RUNTIME_MODE_PROOT).extractTarGzNonRoot(archive, targetRoot, RunControl())
            return
        }
        targetRoot.mkdirs()
        val tarBin = resolveTarBinary()
        val res = runLocalShell("$tarBin -xf ${quote(archive.absolutePath)} -C ${quote(targetRoot.absolutePath)}", 300)
        if (res.code != 0) error("解压 RootFS 失败（请先启动主运行环境以启用 .tar.$kind 解包能力）：${res.stderr.ifBlank { res.stdout }}")
    }

    /** 优先调用默认主环境内置的离线 xz / bzip2 二进制（经 glibc 动态加载器直跑）解压 .tar.xz / .tar.bz2。 */
    private fun buildHostDecompressPipeCmd(kind: String, quotedArchive: String, tarPipeCmd: String): String {
        val toolName = if (kind == "xz") "xz" else "bzip2"
        val primaryRoot = File(app.filesDir, "linux")
        val toolsDir = File(primaryRoot, "opt/galiais-install-tools/current")
        val triplet = if (LinuxEnvOps.hostArch() == "amd64") "x86_64-linux-gnu" else "aarch64-linux-gnu"
        val ldName = if (LinuxEnvOps.hostArch() == "amd64") "ld-linux-x86-64.so.2" else "ld-linux-aarch64.so.1"
        val ldFile = listOf(
            File(primaryRoot, "lib/$triplet/$ldName"),
            File(primaryRoot, "usr/lib/$triplet/$ldName"),
            File(primaryRoot, "lib/$ldName"),
        ).firstOrNull { it.isFile }
        val toolFile = File(toolsDir, "usr/bin/$toolName")
        if (ldFile != null && toolFile.isFile) {
            val libPath = listOf(
                File(toolsDir, "usr/lib/$triplet").absolutePath,
                File(toolsDir, "lib/$triplet").absolutePath,
                File(primaryRoot, "usr/lib/$triplet").absolutePath,
                File(primaryRoot, "lib/$triplet").absolutePath,
            ).joinToString(":")
            return "${quote(ldFile.absolutePath)} --library-path ${quote(libPath)} ${quote(toolFile.absolutePath)} -dc $quotedArchive | $tarPipeCmd"
        }
        return "if command -v $toolName >/dev/null 2>&1; then $toolName -dc $quotedArchive | $tarPipeCmd; else exit 127; fi"
    }

    private suspend fun extractArchiveViaStage(archive: File, targetRoot: File, config: LinuxEnvConfig) {
        check(runtime.hubAvailable) { "当前压缩格式需要主运行环境提供解包支持，请先启动主运行环境" }
        val stageArc = LinuxEnvOps.stageDir(app, "arc-${config.id}.tar")
        val stageOut = LinuxEnvOps.stageDir(app, "out-${config.id}")
        stageOut.deleteRecursively()
        stageOut.mkdirs()
        try {
            archive.copyTo(stageArc, overwrite = true)
            val res = runtime.hubRequest(
                "linux/extractArchive",
                jsonOf(
                    "archivePath" to "/opt/solbraid-oci-stage/${stageArc.name}",
                    "destDir" to "/opt/solbraid-oci-stage/${stageOut.name}",
                ),
                timeoutMs = 600_000,
            )
            if (!res.optBoolean("ok", true)) error(res.optString("error", "解压 RootFS 失败"))
            promoteStageToRoot(stageOut, targetRoot, config.backend)
        } finally {
            stageArc.delete()
            stageOut.deleteRecursively()
        }
    }

    /** 初始化目标发行版的基础运行目录、用户/网络组（AID_INET=3003）、DNS 与就绪标记。 */
    private fun provisionGuestBaseDirs(root: File, env: LinuxEnvConfig) {
        val user = env.tuning.defaultUser.trim().ifBlank { "agent" }
        val shell = env.tuning.loginShell.trim().ifBlank { "/bin/sh" }
        val appUid = Process.myUid()
        val hostResolv = listOf(File(app.filesDir, "linux/etc/resolv.conf"), File(app.filesDir, "linux-proot/etc/resolv.conf"))
            .firstOrNull { it.canRead() && it.length() > 0L }
            ?.let { runCatching { it.readText(Charsets.UTF_8) }.getOrNull() }
            ?.takeIf { it.contains("nameserver") }
            ?: "nameserver 223.5.5.5\nnameserver 1.1.1.1\n"
        val resolvContent = if (env.network.dnsMode == "custom" && env.network.dnsServers.isNotEmpty()) {
            env.network.dnsServers.joinToString("\n") { "nameserver $it" } + "\n"
        } else hostResolv
        val hostName = env.network.hostname.trim().ifBlank { "solbraid" }
        val hostsContent = "127.0.0.1 localhost $hostName\n::1 localhost\n" +
            env.network.hostsEntries.filter { it.isNotBlank() }.joinToString("\n").let { if (it.isEmpty()) "" else "$it\n" }

        if (env.backend == RUNTIME_MODE_ROOT) {
            val qRoot = quote(root.absolutePath)
            val qUser = quote(user)
            val qShell = quote(shell)
            val script = buildString {
                append("set -e\n")
                append("mkdir -p $qRoot/etc $qRoot/tmp $qRoot/opt/solbraid-profiles $qRoot/opt/galiais-codex $qRoot/opt/galiais-native")
                if (env.isMusl) append(" $qRoot/opt/galiais-glibc")
                if (user != "root") append(" $qRoot/home/$qUser/workspace")
                append("\n")
                append("chmod 1777 $qRoot/tmp\n")
                if (user != "root") {
                    append("touch $qRoot/etc/passwd $qRoot/etc/group\n")
                    append("if grep -q '^${user}:' $qRoot/etc/passwd; then ")
                    append("sed -i \"s|^${user}:x:[0-9]*:[0-9]*:|${user}:x:$appUid:$appUid:|\" $qRoot/etc/passwd; ")
                    append("else printf '%s:x:%s:%s:Agent:/home/%s:%s\\n' $qUser '$appUid' '$appUid' $qUser $qShell >> $qRoot/etc/passwd; fi\n")
                    append("grep -q '^appdata:x:$appUid:' $qRoot/etc/group || printf 'appdata:x:%s:\\n' '$appUid' >> $qRoot/etc/group\n")
                    append("grep -q '^inet:x:3003:' $qRoot/etc/group || printf 'inet:x:3003:%s\\n' $qUser >> $qRoot/etc/group\n")
                    append("chown -R $appUid:$appUid $qRoot/home/$qUser\n")
                }
                append("printf '%s' ${quote(hostsContent)} > $qRoot/etc/hosts\n")
                append("if [ -L $qRoot/etc/resolv.conf ]; then rm -f $qRoot/etc/resolv.conf; fi\n")
                append("printf '%s' ${quote(resolvContent)} > $qRoot/etc/resolv.conf\n")
                append("printf 'multi-env-v1\\n' > $qRoot/.galiais-ready\n")
            }
            val res = LinuxEnvOps.runRootOneShot(script, 30)
            if (res.code != 0) Log.w("LinuxEnvManager", "provisionGuestBaseDirs root warning: ${res.stderr}")
            return
        }
        if (user != "root") File(root, "home/$user/workspace").mkdirs()
        File(root, "etc").mkdirs()
        File(root, "opt/solbraid-profiles").mkdirs()
        File(root, "opt/galiais-codex").mkdirs()
        File(root, "opt/galiais-native").mkdirs()
        if (env.isMusl) File(root, "opt/galiais-glibc").mkdirs()
        File(root, "tmp").mkdirs()
        if (user != "root") {
            val passwd = File(root, "etc/passwd")
            val curPasswd = runCatching { if (passwd.isFile) passwd.readText(Charsets.UTF_8) else "" }.getOrDefault("")
            if (!curPasswd.lines().any { it.startsWith("$user:") }) {
                runCatching { passwd.appendText("$user:x:60000:60000:Agent:/home/$user:$shell\n", Charsets.UTF_8) }
            }
            val group = File(root, "etc/group")
            val curGroup = runCatching { if (group.isFile) group.readText(Charsets.UTF_8) else "" }.getOrDefault("")
            if (!curGroup.lines().any { it.startsWith("inet:") }) {
                runCatching { group.appendText("inet:x:3003:$user\n", Charsets.UTF_8) }
            }
        }
        val resolvFile = File(root, "etc/resolv.conf")
        if (resolvFile.exists()) resolvFile.delete()
        runCatching { resolvFile.writeText(resolvContent, Charsets.UTF_8) }
        runCatching { File(root, "etc/hosts").writeText(hostsContent, Charsets.UTF_8) }
        File(root, ".galiais-ready").writeText("multi-env-v1\n", Charsets.UTF_8)
    }

    private fun writeGuestFile(root: File, backend: String, relPath: String, content: String) {
        val cleanRel = relPath.trimStart('/')
        require(cleanRel.isNotEmpty() && !cleanRel.contains("..")) { "非法目标路径：$relPath" }
        val target = File(root, cleanRel)
        if (backend == RUNTIME_MODE_ROOT) {
            val qParent = quote(target.parentFile?.absolutePath ?: root.absolutePath)
            val qTarget = quote(target.absolutePath)
            val res = LinuxEnvOps.runRootOneShot(
                "mkdir -p $qParent && if [ -L $qTarget ]; then rm -f $qTarget; fi && printf '%s' ${quote(content)} > $qTarget",
                15,
            )
            if (res.code != 0) error("写入文件失败 $relPath：${res.stderr}")
        } else {
            target.parentFile?.mkdirs()
            if (target.exists() && !target.isFile) target.delete()
            target.writeText(content, Charsets.UTF_8)
        }
    }

    private fun compareVersionDesc(a: String, b: String): Int {
        val pa = a.split(Regex("[^0-9a-zA-Z]+")).filter { it.isNotEmpty() }
        val pb = b.split(Regex("[^0-9a-zA-Z]+")).filter { it.isNotEmpty() }
        val max = maxOf(pa.size, pb.size)
        for (i in 0 until max) {
            val sa = pa.getOrNull(i) ?: ""
            val sb = pb.getOrNull(i) ?: ""
            val na = sa.toLongOrNull()
            val nb = sb.toLongOrNull()
            val cmp = if (na != null && nb != null) nb.compareTo(na) else sb.compareTo(sa, ignoreCase = true)
            if (cmp != 0) return cmp
        }
        return b.compareTo(a, ignoreCase = true)
    }

    private fun resolveTarBinary(): String {
        val bundled = File(app.applicationInfo.nativeLibraryDir, "libbin_tar.so")
        return if (bundled.canExecute()) quote(bundled.absolutePath) else "tar"
    }

    private fun runLocalShell(cmd: String, timeoutSeconds: Long): LinuxExecResult {
        val proc = ProcessBuilder("/system/bin/sh", "-c", cmd).start()
        val out = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
        val err = proc.errorStream.bufferedReader(Charsets.UTF_8).readText()
        val ok = proc.waitFor(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
        if (!ok) { proc.destroyForcibly(); return LinuxExecResult(124, out, err + "\n超时") }
        return LinuxExecResult(proc.exitValue(), out, err)
    }
}
