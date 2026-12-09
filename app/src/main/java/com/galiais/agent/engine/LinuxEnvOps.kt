package com.galiais.agent.engine

import android.content.Context
import android.os.Build
import com.galiais.agent.RootShell
import com.galiais.agent.launchPlatformProcess
import com.galiais.agent.quote
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

internal data class LinuxExecResult(val code: Int, val stdout: String, val stderr: String)

/**
 * 多 Linux 环境底层运行助手：
 * - 构造单环境安全参数、自定义挂载列表文件与隔离 env map；
 * - 离线从内置 Ubuntu rootfs 提取 ~6MB 只读 glibc 兼容层供 Alpine/musl 无缝运行三 Agent；
 * - Fail-Closed 安全卸载与清理（严格校验 `/proc/<pid>/root` 与 `/proc/mounts` 后才允许 `rm -rf`）。
 */
internal object LinuxEnvOps {
    private val SAFE_KEY_RE = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    fun resolveEnvRoot(context: Context, env: LinuxEnvConfig): File =
        if (env.isPrimaryDefault) {
            File(context.filesDir, if (env.backend == RUNTIME_MODE_PROOT) "linux-proot" else "linux")
        } else {
            File(context.filesDir, "lx/${env.id}")
        }

    fun sharedVolumeDir(context: Context): File = File(context.filesDir, "lx-shared").apply { mkdirs() }
    fun backupsDir(context: Context, envId: String): File = File(context.filesDir, "lx-backups/$envId").apply { mkdirs() }
    fun glibcLayerDir(context: Context): File = File(context.filesDir, "lx-glibc")
    fun stageBaseDir(context: Context): File = File(context.filesDir, "lx-stage").apply { mkdirs() }
    fun stageDir(context: Context, name: String): File = File(stageBaseDir(context), name)

    /** 写入该环境专属的自定义环境变量文件，供 run-linux.sh / run-proot.sh 安全注入容器。 */
    fun writeUserEnvFile(context: Context, env: LinuxEnvConfig): File? {
        val file = File(context.filesDir, "lx-env-${env.id}.env")
        val lines = buildList {
            for ((k, v) in env.distroOps.envVars) {
                val cleanK = k.trim()
                if (SAFE_KEY_RE.matches(cleanK) && !cleanK.startsWith("GALIAIS_") && !v.contains('\n') && !v.contains('\r')) {
                    add("$cleanK=$v")
                }
            }
        }
        if (lines.isEmpty()) {
            file.delete()
            return null
        }
        file.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8)
        return file
    }

    /** 写入该环境专属的自定义绑定挂载清单，供 run-linux.sh / run-proot.sh 读取。 */
    fun writeExtraMountsFile(context: Context, env: LinuxEnvConfig): File {
        val file = File(context.filesDir, "lx-mounts-${env.id}.list")
        val lines = buildList {
            for (m in env.mounts) {
                if (!m.enabled) continue
                val host = when (m.kind) {
                    "sdcard" -> "/sdcard"
                    "shared" -> sharedVolumeDir(context).absolutePath
                    else -> m.hostPath.trim()
                }
                val guest = m.guestPath.trim()
                if (host.startsWith("/") && guest.startsWith("/") && !host.contains('\n') && !guest.contains('\n')) {
                    val mode = if (m.readOnly) "ro" else "rw"
                    add("$host|$guest|$mode")
                }
            }
        }
        file.writeText(lines.joinToString("\n") + if (lines.isNotEmpty()) "\n" else "", Charsets.UTF_8)
        return file
    }

    /** 构造传给 run-linux.sh / run-proot.sh 的完整隔离环境变量表。 */
    fun buildEnvVars(context: Context, env: LinuxEnvConfig): Map<String, String> {
        val root = resolveEnvRoot(context, env)
        val mountsFile = writeExtraMountsFile(context, env)
        val userEnvFile = writeUserEnvFile(context, env)
        val map = linkedMapOf<String, String>()
        map["GALIAIS_ENV_ID"] = env.id
        map["GALIAIS_ENV_ROOT"] = root.absolutePath
        map["GALIAIS_EXTRA_MOUNTS_FILE"] = mountsFile.absolutePath
        map["GALIAIS_RUN_USER"] = env.tuning.defaultUser
        map["GALIAIS_ENV_USER"] = env.tuning.defaultUser
        map["GALIAIS_ENV_UID"] = env.tuning.uid.toString()
        if (env.isMusl) map["GALIAIS_IS_MUSL"] = "1"
        LinuxDistroCatalog.findFamily(env.distroId)?.caCertPath?.takeIf { it.isNotBlank() }?.let {
            map["GALIAIS_CA_CERT_FILE"] = it
        }
        if (env.tuning.loginShell.isNotBlank()) map["GALIAIS_ENV_SHELL"] = env.tuning.loginShell
        if (env.network.hostname.isNotBlank()) map["GALIAIS_ENV_HOSTNAME"] = env.network.hostname
        if (env.network.proxyMode == "custom" && env.network.proxyUrl.isNotBlank()) {
            map["GALIAIS_HTTP_PROXY"] = env.network.proxyUrl
            map["GALIAIS_HTTPS_PROXY"] = env.network.proxyUrl
            map["GALIAIS_ALL_PROXY"] = env.network.proxyUrl
            map["GALIAIS_NO_PROXY"] = env.network.noProxy
        } else if (env.network.proxyMode == "direct") {
            map["GALIAIS_HTTP_PROXY"] = ""
            map["GALIAIS_HTTPS_PROXY"] = ""
            map["GALIAIS_ALL_PROXY"] = ""
            map["GALIAIS_NO_PROXY"] = env.network.noProxy
            map["GALIAIS_ENV_PROXY_DIRECT"] = "1"
        }
        // Root chroot 调优与设备透传（与 run-linux.sh 字段严格一致）
        map["GALIAIS_SHM_MB"] = env.tuning.shmSizeMb.toString()
        map["GALIAIS_HIDEPID"] = if (env.tuning.hidePid) "1" else "0"
        map["GALIAIS_OOM_ADJ"] = env.tuning.oomScoreAdj.toString()
        map["GALIAIS_ULIMIT_NOFILE"] = env.tuning.ulimitNoFile.toString()
        map["GALIAIS_ULIMIT_NPROC"] = env.tuning.ulimitNproc.toString()
        if (env.tuning.cpuQuotaPercent > 0) map["GALIAIS_CPU_QUOTA_PCT"] = env.tuning.cpuQuotaPercent.toString()
        if (env.tuning.cpuSet.isNotBlank()) map["GALIAIS_CPU_SET"] = env.tuning.cpuSet
        if (env.tuning.memoryMaxMb > 0) map["GALIAIS_MEMORY_MAX_MB"] = env.tuning.memoryMaxMb.toString()
        if (env.tuning.mountNoExec) map["GALIAIS_MOUNT_NOEXEC"] = "1"
        if (env.tuning.mountNoSuid) map["GALIAIS_MOUNT_NOSUID"] = "1"
        if (env.tuning.mountNoDev) map["GALIAIS_MOUNT_NODEV"] = "1"
        if (env.devices.usb) map["GALIAIS_DEV_USB"] = "1"
        if (env.devices.gpu) map["GALIAIS_DEV_GPU"] = "1"
        if (env.devices.tun) map["GALIAIS_DEV_TUN"] = "1"
        if (env.devices.kvm) map["GALIAIS_DEV_KVM"] = "1"
        map["GALIAIS_SYS_MODE"] = env.devices.sysMountMode
        if (env.devices.customDevNodes.isNotEmpty()) {
            map["GALIAIS_CUSTOM_DEVS"] = env.devices.customDevNodes.joinToString(":")
        }
        // PRoot 调优（与 run-proot.sh 字段严格一致）
        if (env.tuning.prootFakeRoot) map["GALIAIS_PROOT_FAKE_ROOT"] = "1"
        map["GALIAIS_PROOT_LINK2SYMLINK"] = if (env.tuning.prootLink2Symlink) "1" else "0"
        if (env.tuning.prootKernelRelease.isNotBlank()) map["GALIAIS_PROOT_KERNEL"] = env.tuning.prootKernelRelease
        map["GALIAIS_PROOT_KILL_ON_EXIT"] = if (env.tuning.prootKillOnExit) "1" else "0"
        if (env.tuning.prootNoSeccomp) {
            map["GALIAIS_PROOT_NO_SECCOMP"] = "1"
            map["PROOT_NO_SECCOMP"] = "1"
        }
        if (env.tuning.prootExtraArgs.isNotEmpty()) {
            map["GALIAIS_PROOT_EXTRA_ARGS"] = env.tuning.prootExtraArgs.joinToString("\n")
        }
        if (userEnvFile != null) {
            map["GALIAIS_USER_ENV_FILE"] = userEnvFile.absolutePath
        }
        return map
    }

    /** 离线从已安装的默认 Ubuntu rootfs 提取 ~6MB 只读 glibc 兼容层（供 Alpine / musl 环境使用）。 */
    fun ensureAlpineGlibcLayer(context: Context): Boolean {
        val dst = glibcLayerDir(context)
        val marker = File(dst, ".ready-v1")
        if (marker.isFile) return true
        val candidates = listOf(File(context.filesDir, "linux"), File(context.filesDir, "linux-proot"))
        val srcRoot = candidates.firstOrNull { File(it, "usr/lib").isDirectory || File(it, "lib").isDirectory } ?: return false
        val dstLib = File(dst, "lib").apply { mkdirs() }
        val libDirs = listOf(
            File(srcRoot, "usr/lib/aarch64-linux-gnu"),
            File(srcRoot, "lib/aarch64-linux-gnu"),
            File(srcRoot, "usr/lib/x86_64-linux-gnu"),
            File(srcRoot, "lib/x86_64-linux-gnu"),
            File(srcRoot, "lib"),
        ).filter { it.isDirectory }
        val neededPrefixes = listOf(
            "ld-linux-", "libc.so", "libm.so", "libdl.so", "librt.so", "libpthread.so",
            "libresolv.so", "libnss_", "libstdc++.so", "libgcc_s.so", "libz.so",
        )
        var copied = 0
        for (dir in libDirs) {
            dir.listFiles()?.forEach { f ->
                val name = f.name
                if (neededPrefixes.any { name.startsWith(it) }) {
                    val out = File(dstLib, name)
                    if (!out.exists()) {
                        runCatching {
                            f.copyTo(out, overwrite = true)
                            out.setReadable(true, false)
                            out.setExecutable(true, false)
                            copied++
                        }
                    }
                }
            }
        }
        if (copied > 0) {
            marker.writeText("v1\n", Charsets.UTF_8)
            return true
        }
        return false
    }

    /** 在指定 Linux 环境内执行命令并返回 stdout/stderr/exitCode。 */
    suspend fun execInEnv(
        context: Context,
        env: LinuxEnvConfig,
        commandArgs: List<String>,
        timeoutSeconds: Long = 120,
    ): LinuxExecResult = withContext(Dispatchers.IO) {
        val scriptName = if (env.backend == RUNTIME_MODE_PROOT) "run-proot.sh" else "run-linux.sh"
        val script = File(context.filesDir, "vm-runtime/$scriptName")
        check(script.isFile) { "缺少启动脚本 $scriptName，请先初始化主运行环境" }
        val envMap = buildEnvVars(context, env)
        val managed = launchPlatformProcess(context, env.backend, script, commandArgs, envMap)
        try {
            val stdout = StringBuilder()
            val stderr = StringBuilder()
            val outReader = BufferedReader(InputStreamReader(managed.process.inputStream, Charsets.UTF_8))
            managed.acknowledge(outReader)
            val errThread = kotlin.concurrent.thread(start = true, isDaemon = true) {
                runCatching {
                    managed.process.errorStream.bufferedReader(Charsets.UTF_8).use { r ->
                        val buf = CharArray(4096)
                        while (true) {
                            val n = r.read(buf)
                            if (n < 0) break
                            if (stderr.length < 256_000) stderr.append(buf, 0, n)
                        }
                    }
                }
            }
            val buf = CharArray(4096)
            while (true) {
                val n = outReader.read(buf)
                if (n < 0) break
                if (stdout.length < 512_000) stdout.append(buf, 0, n)
            }
            val finished = managed.process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            errThread.join(2000)
            if (!finished) {
                managed.close(1)
                return@withContext LinuxExecResult(124, stdout.toString(), stderr.toString() + "\n命令执行超时")
            }
            LinuxExecResult(managed.process.exitValue(), stdout.toString(), stderr.toString())
        } finally {
            runCatching { managed.close(1) }
        }
    }

    /**
     * Fail-Closed 安全终止与卸载单个 Root chroot 环境：
     * 1. 仅终止 `/proc/<pid>/root` 精确指向该环境目录（兼容 `/data/user/<uId>/...` 与 `/data/data/...`）的进程；
     * 2. 按路径深度倒序 `umount` 该目录下所有挂载点；
     * 3. 删除前硬校验 `/proc/mounts` 仍有挂载则强制返回非零退出码（保护 `/sdcard` 与 `/shared`）。
     */
    fun buildSafeUnmountAndDeleteScript(targetRoot: File, deleteAfterUnmount: Boolean): String {
        val abs = targetRoot.absolutePath
        val alt = abs.replace(Regex("^/data/user/0/"), "/data/data/")
        val qAbs = quote(abs)
        val qAlt = quote(alt)
        val deleteBlock = if (deleteAfterUnmount) {
            """
            if grep -qE " (${abs.replace(".", "\\.")}|${alt.replace(".", "\\.")})(/| )" /proc/mounts 2>/dev/null; then
              echo "ABORT_MOUNT_STILL_ACTIVE" >&2
              exit 42
            fi
            rm -rf $qAbs
            """.trimIndent()
        } else ""
        return """
            set -u
            TARGET=$qAbs
            TARGET_ALT=$qAlt
            for p in /proc/[0-9]*; do
              r=${'$'}(readlink "${'$'}p/root" 2>/dev/null || true)
              if [ "${'$'}r" = "${'$'}TARGET" ] || [ "${'$'}r" = "${'$'}TARGET_ALT" ]; then
                kill -TERM "${'$'}{p#/proc/}" 2>/dev/null || true
              fi
            done
            sleep 0.4 2>/dev/null || sleep 1
            for p in /proc/[0-9]*; do
              r=${'$'}(readlink "${'$'}p/root" 2>/dev/null || true)
              if [ "${'$'}r" = "${'$'}TARGET" ] || [ "${'$'}r" = "${'$'}TARGET_ALT" ]; then
                kill -KILL "${'$'}{p#/proc/}" 2>/dev/null || true
              fi
            done
            MOUNTS=${'$'}(awk -v a="${'$'}TARGET" -v b="${'$'}TARGET_ALT" '{mp=${'$'}2; if (mp==a || index(mp,a"/")==1 || mp==b || index(mp,b"/")==1) print length(mp), mp}' /proc/mounts 2>/dev/null | sort -rn | awk '{print ${'$'}2}')
            for mp in ${'$'}MOUNTS; do
              umount "${'$'}mp" 2>/dev/null || umount -l "${'$'}mp" 2>/dev/null || true
            done
            $deleteBlock
        """.trimIndent()
    }

    /** 跳过挂载点、仅统计真实属于该环境 rootfs 的磁盘占用（杜绝把 /sdcard 或 /shared 误算进去）。 */
    fun computeSafeDiskStats(context: Context, env: LinuxEnvConfig): Triple<Long, Long, Long> {
        val root = resolveEnvRoot(context, env)
        if (!root.isDirectory) return Triple(0L, 0L, 0L)
        val rootDev = runCatching { android.system.Os.lstat(root.absolutePath).st_dev }.getOrNull() ?: return Triple(0L, 0L, 0L)
        fun dirBytes(dir: File): Long {
            if (!dir.isDirectory) return 0L
            var total = 0L
            val stack = ArrayDeque<File>()
            stack.addLast(dir)
            while (stack.isNotEmpty()) {
                val cur = stack.removeLast()
                val st = runCatching { android.system.Os.lstat(cur.absolutePath) }.getOrNull() ?: continue
                if (st.st_dev != rootDev) continue
                cur.listFiles()?.forEach { child ->
                    val cst = runCatching { android.system.Os.lstat(child.absolutePath) }.getOrNull() ?: return@forEach
                    if (cst.st_dev != rootDev) return@forEach
                    if (android.system.OsConstants.S_ISDIR(cst.st_mode)) {
                        stack.addLast(child)
                    } else if (android.system.OsConstants.S_ISREG(cst.st_mode)) {
                        total += cst.st_blocks * 512L
                    }
                }
            }
            return total
        }
        val total = dirBytes(root)
        val ws = dirBytes(File(root, "home/${env.tuning.defaultUser}/workspace"))
        val cache = listOf("var/cache/apt", "var/cache/apk", "var/cache/pacman", "var/cache/dnf", "tmp")
            .sumOf { dirBytes(File(root, it)) }
        return Triple(total, ws, cache)
    }

    fun hostArch(): String = when (Build.SUPPORTED_ABIS.firstOrNull()?.lowercase()) {
        "x86_64" -> "amd64"
        "armeabi-v7a" -> "armhf"
        else -> "arm64"
    }

    fun runRootOneShot(scriptBody: String, timeoutSeconds: Long = 60): LinuxExecResult {
        val cmd = RootShell.cleanCommand(scriptBody)
        val proc = RootShell.process(cmd).start()
        val out = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
        val err = proc.errorStream.bufferedReader(Charsets.UTF_8).readText()
        val ok = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!ok) {
            proc.destroyForcibly()
            return LinuxExecResult(124, out, err + "\n操作超时")
        }
        return LinuxExecResult(proc.exitValue(), out, err)
    }
}
