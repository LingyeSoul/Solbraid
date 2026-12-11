package com.galiais.agent

import android.content.Context
import android.system.Os
import android.system.OsConstants
import com.galiais.agent.engine.LinuxEnvOps
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 受管理的平台子进程：Root 模式通过 su 托管，免 Root 模式直接由应用 UID 启动 PRoot。 */
interface ManagedProcess : AutoCloseable {
    val process: Process
    fun acknowledge(reader: BufferedReader)
    fun close(graceSeconds: Long)
    override fun close() = close(2)
}

fun launchPlatformProcess(
    context: Context,
    mode: String,
    script: File,
    arguments: List<String> = emptyList(),
    extraEnv: Map<String, String> = emptyMap(),
): ManagedProcess =
    if (mode == RUNTIME_MODE_PROOT) ManagedLocalProcess(context, script, arguments, extraEnv)
    else ManagedRootProcess(context, script, arguments, extraEnv)

/**
 * 构造安全的 Root 进程组核验与清理命令：
 * - 严禁直接将 `/proc/<pid>/environ` 重定向给 Android Toybox `tr`（目标进程退出时 procfs 读错可诱发 `tr` 100% CPU 死循环）；
 * - 优先通过 `timeout 2 dd bs=65536 count=1` 单次有界读取至匿名管道后再由 `tr | grep -qFx` 精确匹配；
 * - 若设备缺少 `/system/bin/dd`，则回退至有界 `timeout 2 grep -a -qF`（绝不让 `tr` 直接读取 `/proc/`）；
 * - `TERM -> 等待 -> KILL` 面向整组/已采集后代集合，不因主进程先退出而跳过 `SIGKILL` 升级。
 */
internal fun buildRootVerifyAndKillCommand(
    group: Long, launchKey: String, usePgrp: Boolean,
    snapshotOnly: Boolean = false, retained: String = "", leaderStart: Long? = null,
): String {
    val marker = quote("GALIAIS_LAUNCH_ID=$launchKey")
    val matchPidFn = "match_env() { _mp=\"\$1\"; test -r \"/proc/\$_mp/environ\" || return 1; " +
        "{ test -x /system/bin/dd && /system/bin/timeout -k 1 2 /system/bin/dd if=\"/proc/\$_mp/environ\" bs=65536 count=1 2>/dev/null | /system/bin/tr '\\000' '\\n' | /system/bin/grep -qFx $marker; } || " +
        "{ test ! -x /system/bin/dd && /system/bin/timeout -k 1 2 /system/bin/grep -a -qF $marker \"/proc/\$_mp/environ\" 2>/dev/null; }; }; "
    return if (usePgrp) {
        matchPidFn +
            "verified=0; " +
            "if test -d /proc/$group && match_env $group; then verified=1; " +
            "elif kill -0 -- -$group 2>/dev/null; then " +
            "for f in /proc/[0-9]*/stat; do test -r \"\$f\" || continue; p=\"\${f#/proc/}\"; p=\"\${p%/stat}\"; " +
            "IFS= read -r _st < \"\$f\" 2>/dev/null || continue; _rest=\"\${_st##*) }\"; set -f; set -- \$_rest; set +f; " +
            "if test \"\${3:-}\" = \"$group\" && match_env \"\$p\"; then verified=1; break; fi; done; " +
            "fi; " +
            "if test \"\$verified\" = 1; then " +
            "kill -TERM -- -$group 2>/dev/null || true; " +
            "_i=0; while test \"\$_i\" -lt 10 && kill -0 -- -$group 2>/dev/null; do sleep 0.1 2>/dev/null || sleep 1; _i=\$((_i + 1)); done; " +
            "if kill -0 -- -$group 2>/dev/null; then kill -KILL -- -$group 2>/dev/null || true; fi; " +
            "fi"
    } else {
        val leaderMatches = leaderStart?.let { "test \"\$(read_st $group)\" = $it" } ?: "match_env $group"
        val snapshot = """
            read_st() (
                IFS= read -r stat 2>/dev/null < "/proc/${'$'}1/stat" || exit 1
                set -f
                set -- ${'$'}{stat##*) }
                case "${'$'}1" in Z|X|x) exit 1 ;; esac
                printf '%s' "${'$'}{20:?}"
            )
            is_mux_daemon() {
                dd if="/proc/${'$'}1/cmdline" bs=65536 count=1 2>/dev/null | tr '\000' '\n' |
                (prev=''; while IFS= read -r arg; do
                    case "${'$'}prev:${'$'}arg" in */guest-mux.mjs:--daemon|guest-mux.mjs:--daemon) exit 0 ;; esac
                    prev=${'$'}arg
                done; exit 1)
            }
            _entries=${quote(retained)}
            if $leaderMatches; then
                _ts=${'$'}(read_st $group) || exit 1
                _entries="${'$'}_entries $group:${'$'}_ts"
                _targets=" $group:${'$'}_ts "
                while :; do
                    added=0
                    for f in /proc/[0-9]*/stat; do
                        IFS= read -r st 2>/dev/null < "${'$'}f" || continue
                        _tp=${'$'}{st%% *}
                        set -f
                        set -- ${'$'}{st##*) }
                        _ts=${'$'}{20:?}
                        case "${'$'}_targets" in *" ${'$'}_tp:${'$'}_ts "*) continue ;; esac
                        case "${'$'}_targets" in *" ${'$'}2:"*) ;; *) continue ;; esac
                        parent_st=${'$'}(read_st "${'$'}2") || continue
                        case "${'$'}_targets" in *" ${'$'}2:${'$'}parent_st "*) ;; *) continue ;; esac
                        is_mux_daemon "${'$'}_tp" && continue
                        [ "${'$'}(read_st "${'$'}_tp")" = "${'$'}_ts" ] || continue
                        _targets="${'$'}_targets${'$'}_tp:${'$'}_ts "
                        _entries="${'$'}_entries ${'$'}_tp:${'$'}_ts"
                        added=1
                    done
                    [ "${'$'}added" = 1 ] || break
                done
            fi
        """.trimIndent()
        val cleanup = if (snapshotOnly) "printf '%s' \"\$_entries\"" else """
            live() { [ "${'$'}(read_st "${'$'}{1%%:*}")" = "${'$'}{1#*:}" ]; }
            any_live() { for _e in ${'$'}_entries; do live "${'$'}_e" && return 0; done; return 1; }
            for _e in ${'$'}_entries; do live "${'$'}_e" && kill -TERM "${'$'}{_e%%:*}" 2>/dev/null || true; done
            _i=0
            while any_live && [ "${'$'}_i" -lt 10 ]; do sleep 0.1; _i=${'$'}((_i+1)); done
            for _e in ${'$'}_entries; do live "${'$'}_e" && kill -KILL "${'$'}{_e%%:*}" 2>/dev/null || true; done
            _i=0
            while any_live && [ "${'$'}_i" -lt 20 ]; do sleep 0.1; _i=${'$'}((_i+1)); done
            ! any_live
        """.trimIndent()
        matchPidFn + snapshot + "\n" + cleanup
    }
}

private fun isProcessGroupPresent(pgid: Int): Boolean {
    if (pgid <= 1) return false
    return try {
        Os.kill(-pgid, 0)
        true
    } catch (e: android.system.ErrnoException) {
        // EPERM 表示该进程组内仍有存活进程（例如 root 权限子进程）；ESRCH 表示组内已无任何进程
        e.errno != OsConstants.ESRCH
    } catch (_: Exception) {
        false
    }
}

private data class LocalPidIdentity(val pid: Int, val startTime: String)

private fun readLocalPidStartTime(pid: Int): String? {
    val stat = runCatching { File("/proc/$pid/stat").readText(Charsets.US_ASCII) }.getOrNull() ?: return null
    val closeParen = stat.lastIndexOf(')')
    if (closeParen <= 0 || closeParen + 2 >= stat.length) return null
    val fields = stat.substring(closeParen + 2).trim().split(' ')
    val state = fields.getOrNull(0) ?: return null
    if (state == "Z" || state == "X" || state == "x") return null
    return fields.getOrNull(19)
}

class ManagedRootProcess(
    context: Context,
    script: File,
    arguments: List<String> = emptyList(),
    extraEnv: Map<String, String> = emptyMap(),
) : ManagedProcess {
    private val key = UUID.randomUUID().toString()
    private val lease = File(context.filesDir, "root-session-$key.lease")
    private val ownership = CompletableFuture<Long>()
    private val closed = AtomicBoolean(false)
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private var retained = ""
    @Volatile private var leaderStart: Long? = null
    @Volatile private var executionAcknowledged = false
    override val process: Process

    init {
        lease.outputStream().use { output ->
            Os.fchmod(output.fd, OsConstants.S_IRUSR or OsConstants.S_IWUSR)
            output.write((key + "\n").toByteArray(Charsets.UTF_8))
        }
        val envPrefix = extraEnv.entries
            .filter { Regex("^[A-Za-z_][A-Za-z0-9_]*$").matches(it.key) }
            .joinToString(" ") { (k, v) -> "$k=${quote(v)}" }
            .let { if (it.isBlank()) "" else "export $it; " }
        val runtimeDir = File(context.filesDir, "vm-runtime")
        val launch = if (script.parentFile == runtimeDir && script.name in setOf("run-linux.sh", "chroot-keepalive.sh")) {
            RuntimeKeepAliveManager.trustedHostScriptCommand(context, script.name, arguments)
        } else {
            "exec /system/bin/sh ${quote(script.absolutePath)} " + arguments.joinToString(" ", transform = ::quote)
        }
        val body = RootShell.metadataCommand(key) + "; IFS= read -r ack; test \"${'$'}ack\" = ${quote(key)} || exit 125; " +
            "IFS= read -r lease < ${quote(lease.absolutePath)} && test \"${'$'}lease\" = ${quote(key)} || exit 125; " +
            envPrefix + launch
        val command = RootShell.cleanCommand(body, launchKey = key, ownGroup = true)
        try {
            process = RootShell.process(command).start()
        } catch (error: Exception) {
            lease.delete(); timer.shutdownNow(); throw error
        }
        timer.schedule({
            if (ownership.completeExceptionally(RootAccessException(RootAccessResult(RootAccessStatus.TIMED_OUT)))) {
                lease.delete()
                process.destroy()
            }
        }, 30, TimeUnit.SECONDS)
    }

    override fun acknowledge(reader: BufferedReader) {
        val metadata = RootShell.readHandshake(reader, key)
        val group = metadata.getLong("galiaisProcessGroup")
        leaderStart = metadata.getLong("processStartTime")
        check(group in 2..Int.MAX_VALUE.toLong()) { "Root 进程组无效" }
        check(ownership.complete(group)) { "Root 启动操作已失效" }
        timer.shutdownNow()
        RootShell.validate(metadata)
        executionAcknowledged = true
        process.outputStream.write((key + "\n").toByteArray(Charsets.UTF_8))
        process.outputStream.flush()
    }

    @Synchronized override fun close(graceSeconds: Long) {
        if (closed.get()) return
        timer.shutdownNow()
        var failure: Exception? = null
        try {
            val group = if (ownership.isDone && !ownership.isCompletedExceptionally) ownership.getNow(null) else null
            val usePgrp = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
            if (!usePgrp && group != null && process.isAlive) {
                val capture = buildRootVerifyAndKillCommand(group, key, false, snapshotOnly = true, retained = retained, leaderStart = leaderStart)
                val result = LinuxEnvOps.runRootOneShot(capture, 15)
                check(result.code == 0) { "读取 Root 进程树失败" }
                retained = result.stdout.trim()
            }
            if (lease.exists() && !lease.delete()) failure = IllegalStateException("无法清理 Root 启动标记")
            try { process.outputStream.close() } catch (error: java.io.IOException) { if (process.isAlive) failure = error }
            process.waitFor(graceSeconds, TimeUnit.SECONDS)

            if (group != null && (retained.isNotEmpty() || process.isAlive || (usePgrp && isProcessGroupPresent(group.toInt())))) {
                val verify = buildRootVerifyAndKillCommand(group = group, launchKey = key, usePgrp = usePgrp, retained = retained, leaderStart = leaderStart)
                val stop = RootShell.process(RootShell.cleanCommand(verify)).start()
                try {
                    if (!stop.waitFor(6, TimeUnit.SECONDS)) { stop.destroyForcibly(); failure = IllegalStateException("停止 Root 进程组超时") }
                    else if (stop.exitValue() != 0) failure = IllegalStateException("Root 后代进程尚未退出")
                } finally { stop.inputStream.close(); stop.errorStream.close(); stop.outputStream.close() }
            }
            if (!process.waitFor(5, TimeUnit.SECONDS)) { process.destroyForcibly(); failure = IllegalStateException("无法确认 Root 启动器已经退出") }
        } finally {
            process.inputStream.close(); process.errorStream.close()
        }
        failure?.let { throw it }
        closed.set(true)
    }
}

/** 免 Root 模式的受管理子进程：直接以应用自身 UID 运行 PRoot 脚本，兼容 API 28-29（无 setsid -w）与 API 30+。 */
class ManagedLocalProcess(
    context: Context,
    script: File,
    arguments: List<String> = emptyList(),
    extraEnv: Map<String, String> = emptyMap(),
) : ManagedProcess {
    private val key = UUID.randomUUID().toString()
    private val ownership = CompletableFuture<Long>()
    private val closed = AtomicBoolean(false)
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private var snapshot = emptyList<LocalPidIdentity>()
    private var leaderStart: String? = null
    private val hasOwnProcessGroup = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
    override val process: Process

    init {
        val metadata = "{\"galiaisLocalGroup\":%s,\"launchKey\":\"$key\"}\\n"
        val body = "printf ${quote(metadata)} \"${'$'}${'$'}\"; IFS= read -r ack; test \"${'$'}ack\" = ${quote(key)} || exit 125; " +
            "exec /system/bin/sh ${quote(script.absolutePath)} " + arguments.joinToString(" ", transform = ::quote)
        val builder = if (hasOwnProcessGroup) {
            ProcessBuilder("/system/bin/setsid", "-w", "/system/bin/sh", "-c", body)
        } else {
            ProcessBuilder("/system/bin/sh", "-c", body)
        }
        builder.environment().apply {
            put("GALIAIS_APP_FILES", context.filesDir.absolutePath)
            put("GALIAIS_APP_CACHE", context.cacheDir.absolutePath)
            put("TMPDIR", context.cacheDir.absolutePath)
            put("GALIAIS_HOST_PAGE_SIZE", android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE).toString())
            put("GALIAIS_NATIVE_LIB", RuntimeCheckpoint.activeNativeDirectory(context, RUNTIME_MODE_PROOT).absolutePath)
            put("GALIAIS_RUNTIME_MODE", RUNTIME_MODE_PROOT)
            put("GALIAIS_LAUNCH_ID", key)
            extraEnv.forEach { (k, v) ->
                if (Regex("^[A-Za-z_][A-Za-z0-9_]*$").matches(k)) put(k, v)
            }
        }
        try {
            process = builder.start()
        } catch (error: Exception) {
            timer.shutdownNow(); throw error
        }
        timer.schedule({
            if (ownership.completeExceptionally(java.util.concurrent.TimeoutException("PRoot 启动确认超时"))) {
                process.destroy()
            }
        }, 30, TimeUnit.SECONDS)
    }

    override fun acknowledge(reader: BufferedReader) {
        val line = StringBuilder()
        while (true) {
            val value = reader.read()
            check(value >= 0) { "PRoot 启动器在确认前退出" }
            if (value == 10) break
            check(line.length < 4096) { "PRoot 启动状态超过限制" }
            line.append(value.toChar())
        }
        val metadata = JSONObject(line.toString())
        check(metadata.getString("launchKey") == key) { "PRoot 启动器身份不匹配" }
        val group = metadata.getLong("galiaisLocalGroup")
        if (!hasOwnProcessGroup) leaderStart = checkNotNull(readLocalPidStartTime(group.toInt()))
        check(group in 2..Int.MAX_VALUE.toLong()) { "PRoot 进程组无效" }
        check(ownership.complete(group)) { "PRoot 启动操作已失效" }
        timer.shutdownNow()
        process.outputStream.write((key + "\n").toByteArray(Charsets.UTF_8))
        process.outputStream.flush()
    }

    private fun captureLocalProcessTree(rootPid: Int): List<LocalPidIdentity> {
        val procDir = File("/proc")
        val parentOf = HashMap<Int, Int>()
        val startOf = HashMap<Int, String>()
        checkNotNull(procDir.listFiles()) { "无法读取进程列表" }.forEach { entry ->
            val pid = entry.name.toIntOrNull() ?: return@forEach
            val stat = runCatching { File(entry, "stat").readText(Charsets.US_ASCII) }.getOrNull() ?: return@forEach
            val closeParen = stat.lastIndexOf(')')
            if (closeParen <= 0 || closeParen + 2 >= stat.length) return@forEach
            val fields = stat.substring(closeParen + 2).trim().split(' ')
            val state = fields.getOrNull(0) ?: return@forEach
            if (state == "Z" || state == "X" || state == "x") return@forEach
            val ppid = fields.getOrNull(1)?.toIntOrNull() ?: return@forEach
            parentOf[pid] = ppid
            fields.getOrNull(19)?.let { startOf[pid] = it }
        }
        if (startOf[rootPid] != leaderStart || leaderStart == null) return emptyList()
        val targets = mutableListOf<LocalPidIdentity>()
        val queue = ArrayDeque<Int>().apply { add(rootPid) }
        val seen = HashSet<Int>().apply { add(rootPid) }
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            val argv = runCatching { File("/proc/$cur/cmdline").readText().split('\u0000') }.getOrDefault(emptyList())
            if (argv.zipWithNext().any { (file, arg) -> file.substringAfterLast('/') == "guest-mux.mjs" && arg == "--daemon" }) continue
            val st = startOf[cur]
            if (st != null) targets += LocalPidIdentity(cur, st)
            for ((pid, ppid) in parentOf) {
                if (ppid == cur && seen.add(pid)) queue.add(pid)
            }
        }
        return targets.asReversed()
    }

    private fun isLocalIdentityAlive(id: LocalPidIdentity): Boolean {
        val cur = readLocalPidStartTime(id.pid) ?: return false
        return cur == id.startTime
    }

    @Synchronized override fun close(graceSeconds: Long) {
        if (closed.get()) return
        timer.shutdownNow()
        var failure: Exception? = null
        try {
            val group = if (ownership.isDone && !ownership.isCompletedExceptionally) ownership.getNow(null) else null
            if (group != null && !hasOwnProcessGroup && process.isAlive) {
                snapshot = (snapshot + captureLocalProcessTree(group.toInt())).distinct()
            }
            try { process.outputStream.close() } catch (error: java.io.IOException) { if (process.isAlive) failure = error }
            process.waitFor(graceSeconds, TimeUnit.SECONDS)

            if (group != null) {
                if (hasOwnProcessGroup) {
                    if (process.isAlive || isProcessGroupPresent(group.toInt())) {
                        try { Os.kill(-group.toInt(), OsConstants.SIGTERM) } catch (_: Exception) { }
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                        while ((process.isAlive || isProcessGroupPresent(group.toInt())) && System.nanoTime() < deadline) {
                            process.waitFor(100, TimeUnit.MILLISECONDS)
                        }
                        if (process.isAlive || isProcessGroupPresent(group.toInt())) {
                            try { Os.kill(-group.toInt(), OsConstants.SIGKILL) } catch (_: Exception) { }
                            process.destroyForcibly()
                        }
                    }
                } else {
                    snapshot.forEach { id ->
                        if (isLocalIdentityAlive(id)) runCatching { Os.kill(id.pid, OsConstants.SIGTERM) }
                    }
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                    while ((process.isAlive || snapshot.any(::isLocalIdentityAlive)) && System.nanoTime() < deadline) {
                        Thread.sleep(100)
                    }
                    snapshot.forEach { id ->
                        if (isLocalIdentityAlive(id)) runCatching { Os.kill(id.pid, OsConstants.SIGKILL) }
                    }
                    val killDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                    while (snapshot.any(::isLocalIdentityAlive) && System.nanoTime() < killDeadline) Thread.sleep(50)
                    check(snapshot.none(::isLocalIdentityAlive)) { "PRoot 后代进程尚未退出" }
                    if (process.isAlive) process.destroyForcibly()
                }
            }
            if (!process.waitFor(5, TimeUnit.SECONDS)) { process.destroyForcibly(); failure = IllegalStateException("无法确认 PRoot 进程已经退出") }
        } finally {
            process.inputStream.close(); process.errorStream.close()
        }
        failure?.let { throw it }
        closed.set(true)
    }
}
