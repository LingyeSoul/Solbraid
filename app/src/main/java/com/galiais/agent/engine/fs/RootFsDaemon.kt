package com.galiais.agent.engine.fs

import android.content.Context
import android.os.Process
import com.galiais.agent.RootShell
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 常驻 Root 文件引擎守护进程（基于 `su --mount-master -s /system/bin/sh` 单长连接）：
 * - 避免每次 ls/stat/chmod 重复 fork `su` 的 200ms 延迟与 Root 日志刷屏；
 * - 支持毫秒级批量目录读取（含属主、八进制权限、SELinux 上下文与软链解析）；
 * - 支持大文件零 Base64 膨胀的分片/暂存流式读写，写回自动保留原 mode / uid:gid / SELinux 上下文并原子替换；
 * - 即使 Linux 运行环境未启动，也能独立访问手机宿主 `/`、`/data`、`/data/adb`、`/system`、`/sdcard` 及容器内 root 目录。
 */
internal class RootFsDaemon(
    private val context: Context,
    private val isProtectedWriteUnlocked: () -> Boolean = { false },
) {
    private val lock = Any()
    private var process: java.lang.Process? = null
    private var shellPgid: Long? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null
    private val watchdog = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "RootFsDaemon-Watchdog").apply { isDaemon = true }
    }

    private val stageRoot: File get() = File(context.cacheDir, "root-fs-stage").apply { mkdirs() }
    private val appUid: Int get() = Process.myUid()

    data class ExecOutput(val exitCode: Int, val stdout: String)

    /** One operation owns this handle, including the race between stop and process publication. */
    class CommandHandle : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        companion object Key : kotlin.coroutines.CoroutineContext.Key<CommandHandle>
        private var interrupted = false
        private var stop: (() -> Unit)? = null

        @Synchronized fun attach(callback: () -> Unit) {
            check(stop == null)
            stop = callback
            if (interrupted) callback()
        }
        @Synchronized fun interrupt() {
            interrupted = true
            stop?.invoke()
        }
        @Synchronized fun checkActive() {
            if (interrupted) throw java.util.concurrent.CancellationException("Root 操控已中断")
        }
        @Synchronized fun detach() { stop = null }
    }

    fun execInterruptible(script: String, timeoutMs: Long, handle: CommandHandle, beforeExecute: () -> Unit): ExecOutput {
        handle.checkActive()
        beforeExecute()
        val managed = com.galiais.agent.ManagedRootProcess(context, File("/proc/self/fd/0"))
        val close = java.util.concurrent.FutureTask<Unit> { managed.close(0L) }
        val closing = AtomicBoolean(false)
        val interrupt = {
            if (closing.compareAndSet(false, true)) {
                Thread(close, "MobileRoot-Interrupt").apply { isDaemon = true; start() }
            }
            Unit
        }
        handle.attach(interrupt)
        val timer = watchdog.schedule({ interrupt() }, timeoutMs, TimeUnit.MILLISECONDS)
        try {
            val reader = managed.process.inputStream.bufferedReader()
            managed.acknowledge(reader)
            beforeExecute()
            handle.checkActive()
            managed.process.outputStream.bufferedWriter().use { it.write("(\n$script\n) 2>&1\n") }
            val output = StringBuilder()
            val buf = CharArray(8192)
            while (true) {
                val n = reader.read(buf)
                if (n < 0) break
                output.append(buf, 0, minOf(n, MAX_OUTPUT_CHARS - output.length))
            }
            val code = managed.process.waitFor()
            handle.checkActive()
            check(!closing.get()) { "Root 操控超时" }
            return ExecOutput(code, output.toString().trimEnd('\n'))
        } finally {
            timer.cancel(false)
            close.run()
            try {
                close.get()
            } catch (failure: java.util.concurrent.ExecutionException) {
                // Keep ownership until the driver confirms exit, even if the first reap timed out.
                var retryDelay = 250L
                while (runCatching { managed.close(0L) }.isFailure) {
                    Thread.sleep(retryDelay)
                    retryDelay = minOf(retryDelay * 2, 5_000L)
                }
                throw failure
            } finally {
                handle.detach()
            }
        }
    }

    fun isProtectedSystemPath(path: String): Boolean {
        val p = normalizeVfsPath(path)
        return PROTECTED_PREFIXES.any { p == it || p.startsWith("$it/") }
    }

    fun isUnremovablePath(scope: FileScope, path: String): Boolean {
        val p = normalizeVfsPath(path)
        if (p == "/") return true
        return when (scope) {
            FileScope.HOST_ROOT -> p in setOf(
                "/data", "/data/data", "/data/user", "/data/user/0", "/data/system",
                "/system", "/vendor", "/product", "/odm", "/apex", "/proc", "/sys", "/dev",
                "/storage", "/storage/emulated", "/storage/emulated/0",
            )
            FileScope.LINUX_WORKSPACE, FileScope.LINUX_ROOT -> p in setOf(
                "/home", "/home/agent", "/home/agent/workspace", "/etc", "/usr", "/bin", "/lib", "/opt", "/proc", "/dev",
            )
            FileScope.ANDROID_STORAGE -> p in setOf("/storage", "/storage/emulated", "/storage/emulated/0")
        }
    }


    fun guestTargetExists(file: File, root: File): Boolean {
        if (file == root) return exec(enterGuestDirectory(root, root)).exitCode == 0
        val path = shQuote("./" + file.name)
        return exec(enterGuestDirectory(requireNotNull(file.parentFile), root) + "[ ! -L $path ] && [ -e $path ]").exitCode == 0
    }

    /** Called for a single component after its parent has been resolved under the guest root. */
    fun guestLinkTarget(file: File, domainRoot: File): String? {
        val path = shQuote("./" + file.name)
        val parent = requireNotNull(file.parentFile)
        val out = exec("""
            ${enterGuestDirectory(parent, domainRoot)}
            printf '.'
            if [ -L $path ]; then readlink -n -- $path || exit 23; fi
            printf '.'
        """.trimIndent())
        if (out.exitCode != 0 || !out.stdout.startsWith('.') || !out.stdout.endsWith('.') || out.stdout.length < 2) {
            throw SecurityException("无法安全解析 Linux 符号链接")
        }
        return out.stdout.substring(1, out.stdout.lastIndex).ifEmpty { null }
    }

    private fun ensureConnectedLocked() {
        val cur = process
        if (cur != null && cur.isAlive && writer != null && reader != null) return
        closeLocked()
        val key = UUID.randomUUID().toString()
        val useSetsid = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
        val cmd = if (useSetsid) {
            "exec /system/bin/setsid -w /system/bin/env -i PATH=/system/bin:/system/xbin /system/bin/sh"
        } else {
            "exec /system/bin/env -i PATH=/system/bin:/system/xbin /system/bin/sh"
        }
        val proc = RootShell.process(cmd)
            .redirectErrorStream(true)
            .start()
        val w = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
        val r = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
        // 使用 RootShell 同款能力与挂载命名空间校验握手，确保确实拿到 uid=0
        w.write(RootShell.metadataCommand(key))
        w.write("\n")
        w.flush()
        val packet = try {
            RootShell.readHandshake(r, key)
        } catch (e: Exception) {
            runCatching { proc.destroyForcibly() }
            throw e
        }
        try {
            RootShell.validate(packet)
        } catch (e: Exception) {
            runCatching { proc.destroyForcibly() }
            throw e
        }
        process = proc
        shellPgid = if (useSetsid) packet.optLong("galiaisProcessGroup", 0L).takeIf { it > 1L } else null
        writer = w
        reader = r
    }

    private fun killPgidAsync(pgid: Long?) {
        if (pgid == null || pgid <= 1L) return
        Thread({
            runCatching {
                val p = RootShell.process("kill -KILL -- -$pgid 2>/dev/null || true").start()
                p.waitFor(3, TimeUnit.SECONDS)
                runCatching { p.destroyForcibly() }
            }
        }, "RootFsDaemon-Reap").apply { isDaemon = true; start() }
    }

    private fun closeLocked() {
        val pgid = shellPgid
        shellPgid = null
        runCatching { writer?.close() }
        runCatching { reader?.close() }
        runCatching { process?.destroyForcibly() }
        killPgidAsync(pgid)
        writer = null
        reader = null
        process = null
    }

    fun close() = synchronized(lock) { closeLocked() }

    /** 在常驻 su 会话中同步执行一条命令并返回完整 stdout 与退出码；支持超时强杀自愈、输出上限保护与断连重连。 */
    fun exec(
        script: String,
        retryOnDisconnect: Boolean = true,
        timeoutMs: Long = DEFAULT_CMD_TIMEOUT_MS,
        beforeExecute: () -> Unit = {},
    ): ExecOutput = synchronized(lock) {
        val lastAttempt = if (retryOnDisconnect) 1 else 0
        for (attempt in 0..lastAttempt) {
            var timer: java.util.concurrent.ScheduledFuture<*>? = null
            val timedOut = AtomicBoolean(false)
            try {
                beforeExecute()
                ensureConnectedLocked()
                val curProc = process!!
                val curPgid = shellPgid
                val w = writer!!
                val r = reader!!
                val sentinel = "__GALIAIS_RFS_${UUID.randomUUID().toString().replace("-", "")}__"
                beforeExecute()
                if (timeoutMs > 0L) {
                    timer = watchdog.schedule({
                        timedOut.set(true)
                        // 同时强杀进程组并关闭管道，防止孙进程继承写端导致 r.readLine() 永久死锁在 synchronized(lock) 内
                        killPgidAsync(curPgid)
                        runCatching { curProc.destroyForcibly() }
                        runCatching { r.close() }
                        runCatching { w.close() }
                    }, timeoutMs, TimeUnit.MILLISECONDS)
                }
                w.write("(\n")
                w.write(script)
                w.write("\n) 2>&1\n")
                w.write("__rfs_rc=\$?\nprintf '\\n%s:%s\\n' '$sentinel' \"\$__rfs_rc\"\n")
                w.flush()
                val sb = StringBuilder()
                var truncated = false
                var rc = -1
                while (true) {
                    val line = r.readLine() ?: throw IllegalStateException(
                        if (timedOut.get()) "Root 文件命令执行超时（${timeoutMs / 1000}s），已自动重置连接"
                        else "Root 文件服务连接意外断开",
                    )
                    if (line.startsWith("$sentinel:")) {
                        rc = line.substringAfter(':').trim().toIntOrNull() ?: 1
                        break
                    }
                    if (!truncated) {
                        if (sb.length + line.length + 1 <= MAX_OUTPUT_CHARS) {
                            if (sb.isNotEmpty()) sb.append('\n')
                            sb.append(line)
                        } else {
                            truncated = true
                        }
                    }
                }
                return ExecOutput(rc, sb.toString())
            } catch (e: Exception) {
                closeLocked()
                if (timedOut.get()) throw IllegalStateException("Root 文件命令执行超时（${timeoutMs / 1000}s），已自动重置连接", e)
                if (attempt == lastAttempt) throw e
            } finally {
                timer?.cancel(false)
            }
        }
        error("Root 命令执行失败")
    }

    /** 毫秒级列出任意 Root 目录（使用 find -exec stat {} + 批量系统调用，百项目录 ~20ms，支持空格/中文/软链断链与 SELinux）。 */
    fun listDirectory(physicalDir: String, scope: FileScope, virtualDir: String, domainRoot: File? = null): List<FileNode> {
        val qDir = if (domainRoot == null) shQuote(physicalDir) else "."
        val sep = "\u001F"
        val marker = "__RFS_LINKS_${UUID.randomUUID().toString().replace("-", "")}__"
        val script = """
            ${if (domainRoot == null) "" else enterGuestDirectory(File(physicalDir), domainRoot)}
            if [ ! -d $qDir ]; then echo "NOT_A_DIRECTORY"; exit 2; fi
            cd -- $qDir || exit 1
            find . -maxdepth 1 -mindepth 1 -exec stat -c '%A$sep%a$sep%U$sep%G$sep%s$sep%Y$sep%C$sep%n' {} + 2>/dev/null
            printf '%s\n' '$marker'
            for __f in .* *; do
              case "${'$'}__f" in .|..) continue ;; esac
              [ -L "${'$'}__f" ] || continue
              __tgt=${'$'}(readlink -- "${'$'}__f" 2>/dev/null || true)
              __dir=0; __broken=0
              if [ "${domainRoot == null}" = true ]; then
                if [ -d "${'$'}__f" ]; then __dir=1; elif [ ! -e "${'$'}__f" ]; then __broken=1; fi
              fi
              printf '%s$sep%s$sep%s$sep%s\n' "${'$'}__dir" "${'$'}__broken" "${'$'}__tgt" "${'$'}__f"
            done
        """.trimIndent()
        val out = exec(script)
        if (out.exitCode != 0) {
            throw IllegalStateException(out.stdout.ifBlank { "无法读取目录：$virtualDir" })
        }
        val markerIdx = out.stdout.indexOf(marker)
        val statSection = if (markerIdx >= 0) out.stdout.substring(0, markerIdx) else out.stdout
        val linkSection = if (markerIdx >= 0) out.stdout.substring(markerIdx + marker.length) else ""

        // 解析软链元数据表：name -> Triple(isDir, isBroken, target)
        val linkMeta = HashMap<String, Triple<Boolean, Boolean, String?>>()
        for (line in linkSection.lineSequence()) {
            if (line.isBlank()) continue
            val p = line.split(sep)
            if (p.size < 4) continue
            val name = p.drop(3).joinToString(sep)
            if (name.isNotEmpty()) {
                linkMeta[name] = Triple(p[0] == "1", p[1] == "1", p[2].takeIf { it.isNotEmpty() })
            }
        }

        val base = normalizeVfsPath(virtualDir)
        val nodes = ArrayList<FileNode>()
        for (line in statSection.lineSequence()) {
            if (line.isBlank()) continue
            val parts = line.split(sep)
            if (parts.size < 8) continue
            val perm = parts[0]
            val octal = parts[1]
            val owner = parts[2]
            val group = parts[3]
            val size = parts[4].toLongOrNull() ?: 0L
            val mtimeSec = parts[5].toLongOrNull() ?: 0L
            val selinux = parts[6].takeIf { it.isNotBlank() && it != "?" }
            val name = parts.drop(7).joinToString(sep).removePrefix("./")
            if (name.isEmpty() || name == "." || name == "..") continue
            val firstChar = perm.firstOrNull() ?: '-'
            val isLink = firstChar == 'l'
            val lm = if (isLink) linkMeta[name] else null
            val resolvedLink = if (isLink && domainRoot != null) runCatching {
                LocalFsHelper.resolveGuestPath(domainRoot, joinVfsPath(base, name)) { guestLinkTarget(it, domainRoot) }
            }.getOrNull() else null
            val isDir = if (domainRoot != null && isLink) {
                resolvedLink != null && exec(enterGuestDirectory(resolvedLink, domainRoot)).exitCode == 0
            } else if (isLink) (lm?.first == true) else (firstChar == 'd')
            val broken = if (domainRoot != null && isLink) resolvedLink == null || !guestTargetExists(resolvedLink, domainRoot) else lm?.second == true
            val tgt = lm?.third
            val vPath = if (base == "/") "/$name" else "$base/$name"
            nodes += FileNode(
                scope = scope,
                path = vPath,
                name = name,
                isDirectory = isDir,
                isSymlink = isLink,
                symlinkTarget = tgt,
                isBrokenSymlink = broken,
                size = size,
                lastModifiedMs = mtimeSec * 1000L,
                permissions = perm,
                octalMode = octal,
                owner = owner,
                group = group,
                selinuxContext = selinux,
                mimeType = if (isDir) "inode/directory" else TextCodec.guessMimeType(name),
                isSpecialFile = firstChar in setOf('c', 'b', 'p', 's'),
            )
        }
        return nodes
    }

    fun statNode(physicalPath: String, scope: FileScope, virtualPath: String, targetPath: String = physicalPath, domainRoot: File? = null): FileNode {
        val file = File(physicalPath)
        val qPath = shQuote(if (domainRoot == null) physicalPath else if (file == domainRoot) "." else "./" + file.name)
        val enter = if (domainRoot == null) "" else enterGuestDirectory(if (file == domainRoot) file else requireNotNull(file.parentFile), domainRoot)
        val qTarget = shQuote(targetPath)
        val sep = "\u001F"
        val script = enter + """
            [ -L $qPath ] || [ -e $qPath ] || { echo "ENOENT"; exit 2; }
            __st=${'$'}(stat -c '%A$sep%a$sep%U$sep%G$sep%s$sep%Y$sep%C' -- $qPath 2>/dev/null) || exit 1
            __dir=0; __broken=0; __tgt=""
            if [ -L $qPath ]; then
              __tgt=${'$'}(readlink -- $qPath 2>/dev/null || true)
              ${if (domainRoot == null) "if [ -d $qTarget ]; then __dir=1; elif [ ! -e $qTarget ]; then __broken=1; fi" else ":"}
            elif [ -d $qPath ]; then
              __dir=1
            fi
            printf '%s$sep%s$sep%s$sep%s\n' "${'$'}__st" "${'$'}__dir" "${'$'}__broken" "${'$'}__tgt"
        """.trimIndent()
        val out = exec(script)
        if (out.exitCode != 0) throw IllegalStateException(out.stdout.ifBlank { "文件不存在：$virtualPath" })
        val line = out.stdout.lineSequence().firstOrNull { it.contains(sep) }
            ?: throw IllegalStateException("读取文件属性失败：$virtualPath")
        val parts = line.split(sep)
        val perm = parts.getOrElse(0) { "-" }
        val firstChar = perm.firstOrNull() ?: '-'
        val norm = normalizeVfsPath(virtualPath)
        val name = norm.substringAfterLast('/').ifEmpty { "/" }
        val guestLink = firstChar == 'l' && domainRoot != null
        val isDir = if (guestLink) exec(enterGuestDirectory(File(targetPath), requireNotNull(domainRoot))).exitCode == 0 else parts.getOrNull(7) == "1"
        return FileNode(
            scope = scope,
            path = norm,
            name = name,
            isDirectory = isDir,
            isSymlink = firstChar == 'l',
            symlinkTarget = parts.getOrNull(9)?.takeIf { it.isNotEmpty() },
            isBrokenSymlink = if (guestLink) !guestTargetExists(File(targetPath), requireNotNull(domainRoot)) else parts.getOrNull(8) == "1",
            size = parts.getOrNull(4)?.toLongOrNull() ?: 0L,
            lastModifiedMs = (parts.getOrNull(5)?.toLongOrNull() ?: 0L) * 1000L,
            permissions = perm,
            octalMode = parts.getOrElse(1) { "" },
            owner = parts.getOrElse(2) { "" },
            group = parts.getOrElse(3) { "" },
            selinuxContext = parts.getOrNull(6)?.takeIf { it.isNotBlank() && it != "?" },
            mimeType = if (isDir) "inode/directory" else TextCodec.guessMimeType(name),
            isSpecialFile = firstChar in setOf('c', 'b', 'p', 's'),
        )
    }

    /** 将任意 Root 权限文件高速拷贝到应用私有缓存文件（自动赋权为应用可读，兼容 /proc /sys 与容器内 proc/sys 伪文件并拦截特殊设备）。 */
    fun stageFileToReadable(physicalSrc: String, destFile: File, maxBytes: Long = -1L, domainRoot: File? = null) {
        destFile.parentFile?.mkdirs()
        val qSrc = if (domainRoot == null) shQuote(physicalSrc) else "/proc/self/fd/8"
        val qDst = shQuote(destFile.absolutePath)
        val isPseudoFs = physicalSrc.startsWith("/proc/") || physicalSrc.startsWith("/sys/") ||
            physicalSrc.contains("/proc/") || physicalSrc.contains("/sys/")
        val effectiveLimit = when {
            maxBytes > 0L -> maxBytes
            isPseudoFs -> 1_048_576L // /proc 与 /sys 伪文件默认封顶 1 MB，避免无限流或 cp 读空
            else -> -1L
        }
        val specialGuard = if (isPseudoFs) "" else {
            "if [ -b $qSrc ] || [ -c $qSrc ] || [ -p $qSrc ] || [ -S $qSrc ]; then echo \"不支持直接读取特殊设备或管道文件\"; exit 21; fi"
        }
        val copyCmd = if (effectiveLimit > 0L) {
            "head -c $effectiveLimit -- $qSrc > $qDst 2>/dev/null || dd if=$qSrc of=$qDst bs=65536 count=${(effectiveLimit + 65_535L) / 65_536L} 2>/dev/null"
        } else {
            "cp -fL -- $qSrc $qDst || cat -- $qSrc > $qDst"
        }
        val script = if (domainRoot != null) {
            val src = File(physicalSrc)
            val qLeaf = shQuote("./" + src.name)
            """
                ${enterGuestDirectory(requireNotNull(src.parentFile), domainRoot).trimEnd()}
                [ ! -L $qLeaf ] && [ -f $qLeaf ] || exit 23
                (
                  [ "${'$'}(readlink -n /proc/self/fd/8 && printf .)" = ${shQuote(physicalSrc + ".")} ] || { echo 'Linux 读取目标已变更'; exit 23; }
                  [ -e $qSrc ] || { echo "源文件不存在"; exit 2; }
                  $specialGuard
                  $copyCmd || exit 1
                ) 8<$qLeaf || exit ${'$'}?
                chown $appUid:$appUid $qDst 2>/dev/null || true
                chmod 600 $qDst 2>/dev/null || true
            """.trimIndent()
        } else {
            """
                [ -e $qSrc ] || { echo "源文件不存在"; exit 2; }
                $specialGuard
                $copyCmd || exit 1
                chown $appUid:$appUid $qDst 2>/dev/null || true
                chmod 600 $qDst 2>/dev/null || true
            """.trimIndent()
        }
        val out = exec(script)
        if (out.exitCode != 0) throw IllegalStateException(out.stdout.ifBlank { "Root 读取文件失败：$physicalSrc" })
    }

    /** 将任意 Root 权限目录递归暂存到应用可读缓存目录（用于打包导出 Root 目录）。 */
    fun stageDirectoryToReadable(physicalSrc: String, destDir: File) {
        destDir.mkdirs()
        val qSrc = shQuote(physicalSrc)
        val qDst = shQuote(destDir.absolutePath)
        val script = """
            [ -d $qSrc ] || { echo "源目录不存在"; exit 2; }
            cp -a -- $qSrc/. $qDst/ || exit 1
            chown -R $appUid:$appUid $qDst 2>/dev/null || true
            chmod -R u+rX $qDst 2>/dev/null || true
        """.trimIndent()
        val out = exec(script)
        if (out.exitCode != 0) throw IllegalStateException(out.stdout.ifBlank { "Root 读取目录失败：$physicalSrc" })
    }

    /**
     * 将本地暂存文件原子写入 Root 目标路径：
     * - 若目标是符号链接：先 `readlink -f` 解析真实目标（拒绝悬空软链），在真实目标目录执行原子替换，绝不摧毁原软链；
     * - 完整保留原文件的 mode / uid:gid / SELinux 上下文（新建时按 `createModeOctal` 赋权）；
     * - 当 `failIfExists = true` 时，目标已存在直接返回 EEXIST(17)，防止静默覆盖；
     * - 可选生成 `.bak` 自动备份。
     */
    fun commitStagedFileAtomic(
        stagedSrc: File,
        physicalDst: String,
        createBackup: Boolean = false,
        createModeOctal: String = "644",
        failIfExists: Boolean = false,
        domainRoot: File? = null,
    ) {
        val safeMode = createModeOctal.trim().takeIf { Regex("^[0-7]{3,4}$").matches(it) } ?: "644"
        val qSrc = shQuote(stagedSrc.absolutePath)
        val qDst = shQuote(physicalDst)
        val failGuard = if (failIfExists) {
            "if [ -e $qDst ] || [ -L $qDst ]; then echo \"EEXIST\"; exit 17; fi"
        } else ""
        val backupPart = if (createBackup) backupBeforeCommitScript else ""
        val protectedGuard = protectedShellGuard("__target")
        val script = """
            $failGuard
            __target=$qDst
            if [ "${domainRoot != null}" = true ]; then
              [ ! -L $qDst ] || exit 23
            elif [ -L $qDst ]; then
              [ -e $qDst ] || { echo "DANGLING_SYMLINK"; exit 22; }
              __target=${'$'}(readlink -f -- $qDst 2>/dev/null) || { echo "无法解析符号链接目标"; exit 22; }
            else
              __parent_raw=${'$'}(dirname -- $qDst)
              __parent_real=${'$'}(readlink -f -- "${'$'}__parent_raw" 2>/dev/null || printf '%s' "${'$'}__parent_raw")
              __leaf=${'$'}(basename -- $qDst)
              if [ "${'$'}__parent_real" = "/" ]; then __target="/${'$'}__leaf"; else __target="${'$'}__parent_real/${'$'}__leaf"; fi
            fi
            $protectedGuard
            ${if (domainRoot != null) {
                val dst = File(physicalDst)
                enterGuestDirectory(requireNotNull(dst.parentFile), domainRoot, create = true) +
                    "__target=" + shQuote("./" + dst.name)
            } else ""}
            if [ -d "${'$'}__target" ]; then echo "EISDIR"; exit 21; fi
            __parent=${'$'}(dirname -- "${'$'}__target")
            mkdir -p -- "${'$'}__parent" || exit 1
            __leaf=${'$'}{__target##*/}
            cd -P -- "${'$'}__parent" || exit 1
            __target=./${'$'}__leaf
            __work_path=${'$'}(mktemp -d -- ./.solbraid-edit.XXXXXXXX) || exit 1
            (
              trap 'rm -f -- "${'$'}__work/body" "${'$'}__work/backup"; rmdir -- "${'$'}__work_path" 2>/dev/null || true' EXIT
              __work=/proc/self/fd/7
              __cwd=${'$'}(readlink -n /proc/self/cwd && printf .) || exit 1
              __cwd=${'$'}{__cwd%.}
              [ "${'$'}(readlink -n "${'$'}__work" && printf .)" = "${'$'}{__cwd%/}/${'$'}{__work_path#./}." ] || exit 1
              [ "${'$'}(stat -L -c '%u:%a' "${'$'}__work")" = "0:700" ] && [ -d "${'$'}__work" ] || exit 1
              __tmp="${'$'}__work/body"
              __has=0; __mode=""; __ug=""; __ctx=""
              if [ -e "${'$'}__target" ]; then
                __has=1
                __mode=${'$'}(stat -c '%a' -- "${'$'}__target" 2>/dev/null || true)
                __ug=${'$'}(stat -c '%u:%g' -- "${'$'}__target" 2>/dev/null || true)
                __ctx=${'$'}(stat -c '%C' -- "${'$'}__target" 2>/dev/null || true)
              fi
              $backupPart
              (dd if=$qSrc of="${'$'}__tmp" bs=65536 conv=fsync 2>/dev/null || cp -f -- $qSrc "${'$'}__tmp") || { rm -f -- "${'$'}__tmp"; exit 1; }
              if [ "${'$'}__has" = 1 ]; then
                [ -n "${'$'}__mode" ] && chmod "${'$'}__mode" "${'$'}__tmp" 2>/dev/null || true
                [ -n "${'$'}__ug" ] && chown "${'$'}__ug" "${'$'}__tmp" 2>/dev/null || true
                if [ -n "${'$'}__ctx" ] && [ "${'$'}__ctx" != "?" ]; then chcon "${'$'}__ctx" "${'$'}__tmp" 2>/dev/null || true; fi
              else
                chmod $safeMode "${'$'}__tmp" 2>/dev/null || true
                __pug=${'$'}(stat -c '%u:%g' -- "${'$'}__parent" 2>/dev/null || true)
                [ -n "${'$'}__pug" ] && chown "${'$'}__pug" "${'$'}__tmp" 2>/dev/null || true
              fi
              ${if (failIfExists) {
                  "{ ln -T -- \"\$__tmp\" \"\$__target\" 2>/dev/null || { [ ! -e \"\$__target\" ] && [ ! -L \"\$__target\" ] && { ln -- \"\$__tmp\" \"\$__target\" 2>/dev/null || { (set -C; cat -- \"\$__tmp\" > \"\$__target\") && { chmod $safeMode \"\$__target\" 2>/dev/null || true; }; }; }; }; } || { echo EEXIST; exit 17; }"
              } else {
                  "{ mv -fT -- \"\$__tmp\" \"\$__target\" 2>/dev/null || { [ ! -d \"\$__target\" ] && mv -f -- \"\$__tmp\" \"\$__target\"; }; } || exit 1"
              }}
            ) 7<"${'$'}__work_path" || { __rc=${'$'}?; rmdir -- "${'$'}__work_path" 2>/dev/null || true; exit ${'$'}__rc; }
        """.trimIndent()
        val out = exec(script, retryOnDisconnect = false)
        if (out.exitCode != 0) {
            val msg = out.stdout.trim()
            if (out.exitCode == 13 || msg.startsWith("PROTECTED_SYSTEM_PATH")) {
                throw IllegalStateException("系统保护分区当前处于只读保护状态，已拦截写入：$physicalDst")
            }
            if (out.exitCode == 17 || msg == "EEXIST") throw IllegalStateException("EEXIST")
            if (out.exitCode == 22 || msg == "DANGLING_SYMLINK") throw IllegalStateException("目标为悬空符号链接，已拒绝覆盖：$physicalDst")
            if (msg.contains("Read-only file system", ignoreCase = true)) {
                throw IllegalStateException("目标分区处于只读挂载状态（Read-only file system），无法写入：$physicalDst")
            }
            throw IllegalStateException(msg.ifBlank { "Root 原子写入失败：$physicalDst" })
        }
    }

    private fun protectedShellGuard(varName: String): String {
        if (isProtectedWriteUnlocked()) return ""
        return """
            case "${'$'}$varName" in
              /system|/system/*|/vendor|/vendor/*|/product|/product/*|/odm|/odm/*|/system_ext|/system_ext/*|/apex|/apex/*|/proc|/proc/*|/sys|/sys/*|/dev|/dev/*)
                echo "PROTECTED_SYSTEM_PATH:${'$'}$varName"; exit 13 ;;
            esac
        """.trimIndent()
    }

    private fun unremovableHostShellGuard(varName: String): String = """
        case "${'$'}$varName" in
          /|/data|/data/data|/data/user|/data/user/0|/data/system|/system|/vendor|/product|/odm|/apex|/proc|/sys|/dev|/storage|/storage/emulated|/storage/emulated/0)
            echo "UNREMOVABLE_SYSTEM_PATH:${'$'}$varName"; exit 14 ;;
        esac
    """.trimIndent()

    private fun resolveRealPathScript(varName: String, rawQuoted: String, followLeafSymlink: Boolean): String = if (followLeafSymlink) {
        """$varName=${'$'}(readlink -f -- $rawQuoted 2>/dev/null || printf '%s' $rawQuoted)"""
    } else {
        """
            __rp_dir=${'$'}(dirname -- $rawQuoted)
            __rp_real=${'$'}(readlink -f -- "${'$'}__rp_dir" 2>/dev/null || printf '%s' "${'$'}__rp_dir")
            __rp_leaf=${'$'}(basename -- $rawQuoted)
            if [ "${'$'}__rp_leaf" = "/" ]; then $varName="/"; elif [ "${'$'}__rp_real" = "/" ]; then $varName="/${'$'}__rp_leaf"; else $varName="${'$'}__rp_real/${'$'}__rp_leaf"; fi
        """.trimIndent()
    }

    fun mkdir(physicalPath: String, domainRoot: File? = null) {
        if (domainRoot != null) {
            requireOk(enterGuestDirectory(File(physicalPath), domainRoot, create = true), "无法安全创建 Linux 目录")
            return
        }
        val q = shQuote(physicalPath)
        requireOk(
            """
                ${resolveRealPathScript("__p", q, followLeafSymlink = false)}
                ${protectedShellGuard("__p")}
                mkdir -p -- $q
            """.trimIndent(),
            "创建目录失败",
        )
    }

    fun rename(oldPhysical: String, newPhysical: String, domainRoot: File? = null) {
        if (domainRoot != null) {
            val old = File(oldPhysical)
            val new = File(newPhysical)
            val qOldFd = shQuote("/proc/self/fd/8/" + old.name)
            val qNewLeaf = shQuote("./" + new.name)
            val script = enterGuestDirectory(requireNotNull(old.parentFile), domainRoot) +
                "(\n" +
                enterGuestDirectory(requireNotNull(new.parentFile), domainRoot) +
                "{ mv -T -- $qOldFd $qNewLeaf 2>/dev/null || { [ ! -d $qNewLeaf ] && mv -- $qOldFd $qNewLeaf; }; }\n" +
                ") 8<."
            requireOk(script, "无法安全移动 Linux 文件")
            return
        }
        val qOld = shQuote(oldPhysical)
        val qNew = shQuote(newPhysical)
        requireOk(
            """
                ${resolveRealPathScript("__old", qOld, followLeafSymlink = false)}
                ${resolveRealPathScript("__new", qNew, followLeafSymlink = false)}
                ${unremovableHostShellGuard("__old")}
                ${protectedShellGuard("__old")}
                ${protectedShellGuard("__new")}
                { mv -T -- $qOld $qNew 2>/dev/null || { [ ! -d $qNew ] && mv -- $qOld $qNew; }; }
            """.trimIndent(),
            "重命名/移动失败",
        )
    }

    fun copyRecursive(srcPhysical: String, dstPhysical: String) {
        val qSrc = shQuote(srcPhysical)
        val qDst = shQuote(dstPhysical)
        requireOk(
            """
                ${resolveRealPathScript("__dst", qDst, followLeafSymlink = false)}
                ${protectedShellGuard("__dst")}
                cp -a -- $qSrc $qDst
            """.trimIndent(),
            "复制失败",
        )
    }

    fun copyDirectoryContents(srcPhysical: String, dstPhysical: String) {
        val qSrc = shQuote(srcPhysical.trimEnd('/') + "/.")
        val qDst = shQuote(dstPhysical.trimEnd('/') + "/")
        requireOk(
            """
                ${resolveRealPathScript("__dst", shQuote(dstPhysical), followLeafSymlink = true)}
                ${protectedShellGuard("__dst")}
                cp -a -- $qSrc $qDst
            """.trimIndent(),
            "复制目录失败",
        )
    }

    fun remove(physicalPath: String, domainRoot: File? = null) {
        if (domainRoot != null) {
            val file = File(physicalPath)
            requireOk(enterGuestDirectory(requireNotNull(file.parentFile), domainRoot) +
                "rm -rf -- " + shQuote("./" + file.name), "无法安全删除 Linux 文件")
            return
        }
        val q = shQuote(physicalPath)
        requireOk(
            """
                ${resolveRealPathScript("__p", q, followLeafSymlink = false)}
                ${unremovableHostShellGuard("__p")}
                ${protectedShellGuard("__p")}
                rm -rf -- $q
            """.trimIndent(),
            "删除失败",
        )
    }

    fun chmod(physicalPath: String, octal: String, recursive: Boolean) {
        require(Regex("^[0-7]{3,4}$").matches(octal.trim())) { "权限格式无效（需 3-4 位八进制，例如 755 或 0644）" }
        val q = shQuote(physicalPath)
        val flag = if (recursive) "-R " else ""
        requireOk(
            """
                ${resolveRealPathScript("__p", q, followLeafSymlink = true)}
                ${protectedShellGuard("__p")}
                chmod $flag${octal.trim()} -- $q
            """.trimIndent(),
            "修改权限失败",
        )
    }

    fun chown(physicalPath: String, ownerSpec: String, recursive: Boolean) {
        require(Regex("^[a-zA-Z0-9_.-]+(:[a-zA-Z0-9_.-]+)?$").matches(ownerSpec.trim())) { "属主格式无效（例如 root:root 或 1000:1000）" }
        val q = shQuote(physicalPath)
        val flag = if (recursive) "-R " else ""
        requireOk(
            """
                ${resolveRealPathScript("__p", q, followLeafSymlink = true)}
                ${protectedShellGuard("__p")}
                chown $flag${shQuote(ownerSpec.trim())} -- $q
            """.trimIndent(),
            "修改属主失败",
        )
    }

    fun chcon(physicalPath: String, contextSpec: String, recursive: Boolean) {
        require(Regex("^[a-zA-Z0-9_.:-]+$").matches(contextSpec.trim())) { "SELinux 上下文格式无效" }
        val q = shQuote(physicalPath)
        val flag = if (recursive) "-R " else ""
        requireOk(
            """
                ${resolveRealPathScript("__p", q, followLeafSymlink = true)}
                ${protectedShellGuard("__p")}
                chcon $flag${shQuote(contextSpec.trim())} -- $q
            """.trimIndent(),
            "修改 SELinux 上下文失败",
        )
    }

    fun createSymlink(target: String, linkPhysical: String) {
        val qLink = shQuote(linkPhysical)
        requireOk(
            """
                ${resolveRealPathScript("__p", qLink, followLeafSymlink = false)}
                ${protectedShellGuard("__p")}
                ln -s -- ${shQuote(target)} $qLink
            """.trimIndent(),
            "创建符号链接失败",
        )
    }

    fun queryMountInfo(physicalPath: String): MountInfo? {
        val q = shQuote(physicalPath)
        val out = exec("""
            __mp=${'$'}(stat -c '%m' -- $q 2>/dev/null || true)
            __fs=${'$'}(stat -f -c '%T' -- $q 2>/dev/null || true)
            __line=""
            if [ -r /proc/mounts ] && [ -n "${'$'}__mp" ]; then
              while IFS=' ' read -r __mdev __mmp __mfs __mopts __mrest; do
                if [ "${'$'}__mmp" = "${'$'}__mp" ]; then __line="${'$'}__mdev|${'$'}__mfs|${'$'}__mopts"; fi
              done < /proc/mounts
            fi
            printf '%s|%s|%s\n' "${'$'}__mp" "${'$'}__fs" "${'$'}__line"
        """.trimIndent())
        if (out.exitCode != 0) return null
        val parts = out.stdout.trim().split('|')
        val mp = parts.getOrNull(0).orEmpty().ifBlank { "/" }
        val fs = parts.getOrNull(3)?.ifBlank { parts.getOrNull(1).orEmpty() } ?: parts.getOrNull(1).orEmpty()
        val opts = parts.getOrNull(4).orEmpty().split(',')
        return MountInfo(mountPoint = mp, fsType = fs.ifBlank { "unknown" }, readOnly = "ro" in opts, device = parts.getOrNull(2).orEmpty())
    }

    fun computeDirStats(physicalPath: String): DirStats {
        val q = shQuote(physicalPath)
        val out = exec("""
            __du=${'$'}(du -sk -- $q 2>/dev/null || true)
            set -- ${'$'}__du
            __kb="${'$'}{1:-0}"
            __fc=${'$'}(find $q -type f 2>/dev/null | wc -l)
            __dc=${'$'}(find $q -type d 2>/dev/null | wc -l)
            printf '%s|%s|%s\n' "${'$'}__kb" "${'$'}__fc" "${'$'}__dc"
        """.trimIndent())
        val parts = out.stdout.trim().split('|')
        return DirStats(
            totalBytes = (parts.getOrNull(0)?.trim()?.toLongOrNull() ?: 0L) * 1024L,
            fileCount = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: 0,
            dirCount = ((parts.getOrNull(2)?.trim()?.toIntOrNull() ?: 1) - 1).coerceAtLeast(0),
        )
    }

    fun analyzeDiskUsage(physicalDir: String, virtualDir: String): List<DiskUsageEntry> {
        val q = shQuote(physicalDir)
        val out = exec("""
            cd -- $q || exit 1
            for __f in .* *; do
              case "${'$'}__f" in .|..) continue ;; esac
              [ -e "${'$'}__f" ] || continue
              __du=${'$'}(du -sk -- "${'$'}__f" 2>/dev/null || true)
              set -- ${'$'}__du
              __kb="${'$'}{1:-0}"
              __d=0; [ -d "${'$'}__f" ] && __d=1
              printf '%s\t%s\t%s\n' "${'$'}__kb" "${'$'}__d" "${'$'}__f"
            done | sort -rn | head -n 60
        """.trimIndent())
        if (out.exitCode != 0) return emptyList()
        val base = normalizeVfsPath(virtualDir)
        return out.stdout.lineSequence().mapNotNull { line ->
            val tab1 = line.indexOf('\t')
            if (tab1 < 0) return@mapNotNull null
            val tab2 = line.indexOf('\t', tab1 + 1)
            if (tab2 < 0) return@mapNotNull null
            val kb = line.substring(0, tab1).trim().toLongOrNull() ?: 0L
            val isDir = line.substring(tab1 + 1, tab2).trim() == "1"
            val name = line.substring(tab2 + 1)
            if (name.isBlank()) return@mapNotNull null
            DiskUsageEntry(name = name, path = if (base == "/") "/$name" else "$base/$name", isDirectory = isDir, bytes = kb * 1024L)
        }.toList()
    }

    fun searchByName(physicalRoot: String, virtualRoot: String, scope: FileScope, query: String, maxResults: Int = 120): List<SearchHit> {
        val qRoot = shQuote(physicalRoot)
        val qPat = shQuote("*${query.trim()}*")
        val out = exec("find $qRoot -maxdepth 7 -iname $qPat 2>/dev/null | head -n $maxResults")
        if (out.exitCode != 0 && out.stdout.isBlank()) return emptyList()
        val physPrefix = physicalRoot.trimEnd('/')
        val vPrefix = normalizeVfsPath(virtualRoot).trimEnd('/')
        return out.stdout.lineSequence().map { it.trim() }.filter { it.isNotBlank() && it != physicalRoot }.map { phys ->
            val rel = if (physPrefix.isEmpty()) phys else phys.removePrefix(physPrefix)
            val vPath = normalizeVfsPath(vPrefix + "/" + rel.trimStart('/'))
            SearchHit(scope = scope, path = vPath, name = vPath.substringAfterLast('/'))
        }.toList()
    }

    /** 在 Root 权限目录内执行递归全文 Grep（自动跳过二进制文件）。 */
    fun grepContent(
        physicalRoot: String,
        virtualRoot: String,
        scope: FileScope,
        query: String,
        useRegex: Boolean,
        caseSensitive: Boolean,
        maxResults: Int = 120,
    ): List<SearchHit> {
        val qRoot = shQuote(physicalRoot)
        val qPat = shQuote(query)
        val flags = buildString {
            append("-rnI")
            if (!caseSensitive) append('i')
            append(if (useRegex) 'E' else 'F')
        }
        val out = exec("grep $flags -- $qPat $qRoot 2>/dev/null | head -n $maxResults")
        if (out.stdout.isBlank()) return emptyList()
        val physPrefix = physicalRoot.trimEnd('/')
        val vPrefix = normalizeVfsPath(virtualRoot).trimEnd('/')
        return out.stdout.lineSequence().mapNotNull { line ->
            val firstColon = line.indexOf(':')
            if (firstColon <= 0) return@mapNotNull null
            val secondColon = line.indexOf(':', firstColon + 1)
            if (secondColon <= firstColon + 1) return@mapNotNull null
            val phys = line.substring(0, firstColon)
            val lineNum = line.substring(firstColon + 1, secondColon).toIntOrNull() ?: return@mapNotNull null
            val snippet = line.substring(secondColon + 1).trim().take(180)
            val rel = if (physPrefix.isEmpty()) phys else phys.removePrefix(physPrefix)
            val vPath = normalizeVfsPath(vPrefix + "/" + rel.trimStart('/'))
            SearchHit(scope = scope, path = vPath, name = vPath.substringAfterLast('/'), isDirectory = false, lineNumber = lineNum, previewLine = snippet)
        }.toList()
    }

    fun newStageFile(prefix: String = "rfs-"): File = File.createTempFile(prefix, ".tmp", stageRoot)

    private fun requireOk(cmd: String, fallbackError: String) {
        val out = exec(cmd)
        if (out.exitCode != 0) {
            val msg = out.stdout.trim()
            if (out.exitCode == 13 || msg.startsWith("PROTECTED_SYSTEM_PATH")) {
                throw IllegalStateException("系统保护分区当前处于只读保护状态，请先在顶部保护条解锁「允许写入系统区」后再操作")
            }
            if (out.exitCode == 14 || msg.startsWith("UNREMOVABLE_SYSTEM_PATH")) {
                throw IllegalStateException("不允许删除或移动系统核心根目录")
            }
            throw IllegalStateException(msg.ifBlank { fallbackError })
        }
    }

    companion object {
        private fun shQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

        /** Pin the current directory before using relative names in privileged guest operations. */
        internal fun enterGuestDirectory(directory: File, root: File, create: Boolean = false): String {
            val parts = root.toPath().relativize(directory.toPath())
            var expected = root
            return buildString {
                fun enter(path: String) {
                    appendLine("[ ! -L " + shQuote(path) + " ] || exit 23")
                    appendLine("cd -P -- " + shQuote(path) + " || exit 23")
                    appendLine("[ \"\$(readlink -n /proc/self/cwd && printf .)\" = " + shQuote(expected.path + ".") +
                        " ] || { echo 'Linux 路径已变更'; exit 23; }")
                }
                enter(root.path)
                for (part in parts) {
                    val name = part.toString()
                    if (name.isEmpty()) continue
                    if (name == ".." || name == ".") throw SecurityException("路径越出 Linux 根目录")
                    expected = File(expected, name)
                    val child = "./$name"
                    if (create) appendLine("[ -d " + shQuote(child) + " ] || mkdir -- " + shQuote(child) + " || exit 23")
                    enter(child)
                }
            }
        }

        internal val backupBeforeCommitScript = """
            if [ -e "${'$'}__target" ]; then
              [ -f "${'$'}__target" ] && [ ! -L "${'$'}__target" ] || { echo "无法备份非普通文件"; exit 24; }
              __bak="${'$'}__target.bak"
              [ ! -L "${'$'}__bak" ] && [ ! -d "${'$'}__bak" ] || { echo "备份路径不安全"; exit 24; }
              cp -Pp -- "${'$'}__target" "${'$'}__work/backup" && [ ! -L "${'$'}__work/backup" ] &&
                { mv -fT -- "${'$'}__work/backup" "${'$'}__bak" 2>/dev/null || { [ ! -d "${'$'}__bak" ] && mv -f -- "${'$'}__work/backup" "${'$'}__bak"; }; } || { echo "创建备份失败"; exit 24; }
            fi
        """.trimIndent()

        private const val DEFAULT_CMD_TIMEOUT_MS = 45_000L
        private const val MAX_OUTPUT_CHARS = 4 * 1024 * 1024
        private val PROTECTED_PREFIXES = setOf("/system", "/vendor", "/product", "/odm", "/system_ext", "/apex", "/proc", "/sys", "/dev")
    }
}
