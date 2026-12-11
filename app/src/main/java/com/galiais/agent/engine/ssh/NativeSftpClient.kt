package com.galiais.agent.engine.ssh

import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import com.galiais.agent.engine.SshHostConfig
import com.galiais.agent.engine.SshRemoteEntry
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.SftpProgressMonitor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal class SftpIdleTimer(private val mutex: Mutex) {
    @Volatile private var timer: Job? = null
    private var lastUsedNs = 0L

    fun cancel() { timer?.cancel() }

    // Called while holding the request mutex, after the final operation or retry finishes.
    fun arm(scope: CoroutineScope, timeoutMs: Long, close: () -> Unit) {
        cancel()
        lastUsedNs = System.nanoTime()
        timer = scope.launch {
            delay(timeoutMs)
            mutex.withLock {
                if (System.nanoTime() - lastUsedNs >= timeoutMs * 1_000_000L) close()
            }
        }
    }
}

internal const val TEXT_LIMIT = 4 * 1024 * 1024

internal class LimitedOutput(private val sink: OutputStream, private val limit: Int = TEXT_LIMIT) : OutputStream() {
    private var received = 0
    override fun write(b: Int) {
        if (received >= limit) throw IOException("远端文本超过读取上限")
        sink.write(b)
        received++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len > limit - received) throw IOException("远端文本超过读取上限")
        sink.write(b, off, len)
        received += len
    }
}

internal fun remoteRevision(receive: (OutputStream) -> Unit): String {
    val digest = MessageDigest.getInstance("SHA-256")
    receive(LimitedOutput(object : OutputStream() {
        override fun write(b: Int) = digest.update(b.toByte())
        override fun write(b: ByteArray, off: Int, len: Int) = digest.update(b, off, len)
    }))
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal class SftpRevisionConflict(message: String) : IOException(message)

internal fun verifyRevision(expected: String, actual: String?) {
    if (actual == null) throw SftpRevisionConflict("修订冲突：目标已被远端删除")
    if (actual != expected) throw SftpRevisionConflict("修订冲突：远端文件已修改，请重新读取")
}

data class SftpEncoding(val charset: Charset, val bom: ByteArray = byteArrayOf()) {
    fun encode(text: String): ByteArray {
        val data = charset.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(text))
        return bom + ByteArray(data.remaining()).also { data.get(it) }
    }
}

data class SftpEditorDocument(val content: String, val revision: String, val encoding: SftpEncoding?,
                              val undecidedBytes: ByteArray? = null)

internal fun decodeRemoteText(bytes: ByteArray, revision: String, choice: Charset? = null): SftpEditorDocument {
    val marked = listOf("UTF-32LE" to byteArrayOf(-1,-2,0,0), "UTF-32BE" to byteArrayOf(0,0,-2,-1),
        "UTF-8" to byteArrayOf(-17,-69,-65), "UTF-16LE" to byteArrayOf(-1,-2), "UTF-16BE" to byteArrayOf(-2,-1))
        .firstOrNull { (_, mark) -> bytes.size >= mark.size && mark.indices.all { bytes[it] == mark[it] } }
    val bom = marked?.second ?: byteArrayOf()
    val charset = choice ?: marked?.first?.let { Charset.forName(it) } ?: Charsets.UTF_8
    val format = SftpEncoding(charset, bom)
    try {
        val decoded = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, bom.size, bytes.size - bom.size)).toString()
        if ((marked != null || choice != null || '\u0000' !in decoded) && format.encode(decoded).contentEquals(bytes))
            return SftpEditorDocument(decoded, revision, format)
    } catch (_: java.nio.charset.CharacterCodingException) { /* Offer a reversible preview below. */ }
    require(choice == null) { "所选编码不能无损往返原文件" }
    return SftpEditorDocument(bytes.toString(Charsets.ISO_8859_1), revision, null, bytes)
}

/**
 * 原生连接复用 SFTP 客户端（基于 JSch `ChannelSftp`）：
 * - 每台主机维护 1 条持久化复用连接（5 分钟空闲自动回收、断线自动无感重连、关闭后严防僵尸重连）；
 * - 支持原子写入+乐观锁冲突检测、递归建目录、软链接透视、可取消流式传输与实时进度回调。
 */
class NativeSftpClient(
    private val sshEngine: NativeSshEngine,
    private val idleTimeoutMs: Long = 300_000,
) {
    private class PooledChannel(
        val mutex: Mutex = Mutex(),
        val closed: AtomicBoolean = AtomicBoolean(false),
        @Volatile var handle: NativeSshSessionHandle? = null,
        @Volatile var sftp: ChannelSftp? = null,
        val idle: SftpIdleTimer = SftpIdleTimer(mutex),
    )

    private val idleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pool = ConcurrentHashMap<String, PooledChannel>()
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

    private suspend fun <T> withChannel(
        host: SshHostConfig,
        allHosts: List<SshHostConfig>,
        retryOnDisconnect: Boolean = true,
        block: (ChannelSftp) -> T,
    ): T = withContext(Dispatchers.IO) {
        val entry = pool.computeIfAbsent(host.id) { PooledChannel() }
        entry.mutex.withLock {
            if (entry.closed.get()) throw CancellationException("SFTP 连接已关闭")
            entry.idle.cancel()
            fun disconnect() {
                runCatching { entry.sftp?.disconnect() }
                runCatching { entry.handle?.close() }
                entry.sftp = null
                entry.handle = null
            }
            suspend fun channel(): ChannelSftp {
                if (entry.closed.get()) throw CancellationException("SFTP 连接已关闭")
                entry.sftp?.takeIf { it.isConnected && entry.handle?.session?.isConnected == true }?.let { return it }
                disconnect()
                val handle = sshEngine.openSession(host, allHosts, interactive = true, timeoutMs = 15_000)
                entry.handle = handle
                try {
                    val ch = handle.session.openChannel("sftp") as ChannelSftp
                    entry.sftp = ch
                    ch.connect(12_000)
                    if (entry.closed.get()) throw CancellationException("SFTP 连接已关闭")
                    return ch
                } catch (e: Exception) {
                    disconnect()
                    throw e
                }
            }
            try {
                val current = channel()
                try { block(current) } catch (e: Exception) {
                    if (!retryOnDisconnect || e is CancellationException || current.isConnected &&
                        entry.handle?.session?.isConnected == true) throw e
                    disconnect()
                    block(channel())
                }
            } finally {
                if (!entry.closed.get()) entry.idle.arm(idleScope, idleTimeoutMs, ::disconnect)
            }
        }
    }

    fun closeHost(hostId: String) {
        pool.remove(hostId)?.let { entry ->
            entry.closed.set(true)
            entry.idle.cancel()
            runCatching { entry.sftp?.disconnect() }
            runCatching { entry.handle?.close() }
        }
    }

    fun closeAll() {
        pool.keys.toList().forEach(::closeHost)
    }

    // JSch 会展开 ls、stat 和删除操作中的通配符；条目名称必须按字面值传入。
    private fun literalPath(path: String): String = buildString(path.length) {
        for (ch in path) {
            if (ch == '\\' || ch == '*' || ch == '?') append('\\')
            append(ch)
        }
    }

    suspend fun list(host: SshHostConfig, allHosts: List<SshHostConfig>, remotePath: String = "."): Pair<String, List<SshRemoteEntry>> =
        withChannel(host, allHosts) { sftp ->
            val target = remotePath.trim().ifEmpty { "." }
            val resolved = runCatching { sftp.realpath(target) }.getOrDefault(if (target == ".") sftp.pwd() else target)
            val raw = sftp.ls(literalPath(resolved))
            val list = raw.mapNotNull { item ->
                val name = item.filename ?: return@mapNotNull null
                if (name == "." || name == "..") return@mapNotNull null
                val fullPath = if (resolved == "/") "/$name" else "${resolved.trimEnd('/')}/$name"
                val attrs = item.attrs
                val isLink = attrs.isLink
                val isDir = if (isLink) runCatching { sftp.stat(literalPath(fullPath)).isDir }.getOrDefault(false) else attrs.isDir
                val permStr = attrs.permissionsString.orEmpty()
                val mod = synchronized(dateFmt) { dateFmt.format(Date(attrs.mTime.toLong() * 1000L)) }
                SshRemoteEntry(
                    name = name,
                    path = fullPath,
                    directory = isDir,
                    size = attrs.size,
                    permissions = permStr,
                    modified = mod,
                )
            }.sortedWith(compareByDescending<SshRemoteEntry> { it.directory }.thenBy { it.name.lowercase() })
            resolved to list
        }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    suspend fun readText(host: SshHostConfig, allHosts: List<SshHostConfig>, remotePath: String): SftpEditorDocument =
        withChannel(host, allHosts) { sftp ->
            val path = literalPath(remotePath)
            require(sftp.stat(path).size <= TEXT_LIMIT) { "远端文本文件超过 4 MiB" }
            val output = ByteArrayOutputStream()
            sftp.get(path, LimitedOutput(output))
            val bytes = output.toByteArray()
            decodeRemoteText(bytes, sha256Hex(bytes))
        }

    suspend fun writeText(
        host: SshHostConfig,
        allHosts: List<SshHostConfig>,
        remotePath: String,
        content: String,
        expectedRevision: String,
        encoding: SftpEncoding,
    ): String = withChannel(host, allHosts, retryOnDisconnect = false) { sftp ->
        val path = literalPath(remotePath)
        val bytes = encoding.encode(content)
        require(bytes.size <= TEXT_LIMIT) { "远端文本文件超过 4 MiB" }
        var origMode: Int? = null
        fun checkTarget() {
            val revision = try {
                val stat = sftp.stat(path)
                origMode = stat.permissions and 0xFFF
                if (expectedRevision.isBlank()) return
                remoteRevision { sftp.get(path, it) }
            } catch (e: com.jcraft.jsch.SftpException) {
                if (e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) throw e
                null
            }
            if (expectedRevision.isNotBlank()) verifyRevision(expectedRevision, revision)
        }
        val tmpPath = literalPath(remotePath.substringBeforeLast('/', ".") + "/.solbraid-edit-" + UUID.randomUUID() + ".part")
        checkTarget()
        var stagedOk = false
        try {
            sftp.put(ByteArrayInputStream(bytes), tmpPath, ChannelSftp.OVERWRITE)
            origMode?.let { mode -> runCatching { sftp.chmod(mode, tmpPath) } }
            check(sftp.stat(tmpPath).size == bytes.size.toLong()) { "上传字节数不完整" }
            checkTarget()
            try { sftp.rename(tmpPath, path) } catch (e: com.jcraft.jsch.SftpException) {
                throw IOException("无法原子替换远端文件（SFTP 状态 ${e.id}）", e)
            }
            stagedOk = true
        } finally {
            if (!stagedOk) runCatching { sftp.rm(tmpPath) }
        }
        sha256Hex(bytes)
    }

    suspend fun mkdir(host: SshHostConfig, allHosts: List<SshHostConfig>, remotePath: String) =
        withChannel(host, allHosts) { sftp -> sftp.mkdir(remotePath) }

    suspend fun mkdirs(host: SshHostConfig, allHosts: List<SshHostConfig>, remotePath: String) =
        withChannel(host, allHosts) { sftp ->
            val clean = remotePath.trimEnd('/')
            if (clean.isEmpty() || clean == "/") return@withChannel
            val absolute = clean.startsWith('/')
            val parts = clean.split('/').filter { it.isNotEmpty() }
            var cur = if (absolute) "" else "."
            for (part in parts) {
                cur = if (cur.isEmpty()) "/$part" else "$cur/$part"
                val path = literalPath(cur)
                try {
                    check(sftp.stat(path).isDir) { "远端路径不是目录：$cur" }
                } catch (missing: com.jcraft.jsch.SftpException) {
                    if (missing.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) throw missing
                    try {
                        sftp.mkdir(cur)
                    } catch (failure: com.jcraft.jsch.SftpException) {
                        if (!runCatching { sftp.stat(path).isDir }.getOrDefault(false)) throw failure
                    }
                }
            }
        }

    suspend fun rename(host: SshHostConfig, allHosts: List<SshHostConfig>, remotePath: String, newName: String) =
        withChannel(host, allHosts) { sftp ->
            val clean = newName.trim()
            require(clean.isNotEmpty() && !clean.contains('/') && clean != "." && clean != "..") { "新名称无效" }
            val parent = remotePath.trimEnd('/').substringBeforeLast('/', "")
            val dest = if (parent.isEmpty()) "/$clean" else "$parent/$clean"
            sftp.rename(remotePath, dest)
        }

    suspend fun chmod(host: SshHostConfig, allHosts: List<SshHostConfig>, remotePath: String, octalMode: String) =
        withChannel(host, allHosts) { sftp ->
            val mode = octalMode.trim().toIntOrNull(8) ?: error("八进制权限格式无效（例如 644 / 755）")
            sftp.chmod(mode, remotePath)
        }

    suspend fun deleteRecursive(host: SshHostConfig, allHosts: List<SshHostConfig>, remotePath: String, directory: Boolean) =
        withChannel(host, allHosts) { sftp ->
            val target = remotePath.trimEnd('/')
            require(target.isNotBlank() && target.split('/').none { it == ".." } && target.substringAfterLast('/') != ".") { "请选择要删除的文件或目录" }
            fun rmRec(path: String, isDir: Boolean) {
                val literal = literalPath(path)
                if (!isDir || sftp.lstat(literal).isLink) {
                    sftp.rm(literal)
                    return
                }
                val entries = sftp.ls(literal)
                for (e in entries) {
                    val name = e.filename ?: continue
                    if (name == "." || name == "..") continue
                    require('/' !in name) { "远端返回了无效的文件名" }
                    val childPath = "${path.trimEnd('/')}/$name"
                    rmRec(childPath, e.attrs.isDir && !e.attrs.isLink)
                }
                sftp.rmdir(literal)
            }
            rmRec(target, directory)
        }

    suspend fun uploadFile(
        host: SshHostConfig,
        allHosts: List<SshHostConfig>,
        localFile: File,
        remoteDir: String,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        onProgress: (percent: Int) -> Unit = {},
    ): String = withChannel(host, allHosts, retryOnDisconnect = false) { sftp ->
        require(localFile.isFile && localFile.canRead()) { "本地文件不可读：${localFile.path}" }
        val expectedSize = localFile.length()
        val total = expectedSize.coerceAtLeast(1L)
        val dest = "${remoteDir.trimEnd('/')}/${localFile.name}"
        var transferred = 0L
        var lastPct = -1
        val monitor = object : SftpProgressMonitor {
            override fun init(op: Int, src: String?, dst: String?, max: Long) { onProgress(0) }
            override fun count(count: Long): Boolean {
                if (cancelled.get()) return false
                transferred += count
                val pct = ((transferred * 100L) / total).toInt().coerceIn(0, 100)
                if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                return !cancelled.get()
            }
            override fun end() { if (!cancelled.get()) onProgress(100) }
        }
        val part = literalPath(remoteDir.trimEnd('/') + "/.solbraid-ul-" + UUID.randomUUID() + ".part")
        val target = literalPath(dest)
        val mode = try {
            val attrs = sftp.lstat(target)
            check(attrs.isReg) { "上传目标必须是普通文件" }
            attrs.permissions and 0x1FF
        } catch (e: com.jcraft.jsch.SftpException) {
            if (e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) throw e
            null
        }
        try {
            if (cancelled.get()) throw CancellationException("用户已取消上传")
            localFile.inputStream().use { sftp.put(it, part, monitor, ChannelSftp.OVERWRITE) }
            if (cancelled.get()) throw CancellationException("用户已取消上传")
            check(sftp.stat(part).size == expectedSize && transferred == expectedSize) { "上传字节数不完整" }
            mode?.let { sftp.chmod(it, part) }
            if (cancelled.get()) throw CancellationException("用户已取消上传")
            sftp.rename(part, target)
        } catch (e: Exception) {
            runCatching { sftp.rm(part) }
            if (cancelled.get()) throw CancellationException("用户已取消上传")
            throw e
        }
        dest
    }

    suspend fun downloadFile(
        host: SshHostConfig,
        allHosts: List<SshHostConfig>,
        remotePath: String,
        localFile: File,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        onProgress: (percent: Int) -> Unit = {},
    ): File = withChannel(host, allHosts) { sftp ->
        val source = literalPath(remotePath)
        val expectedSize = sftp.stat(source).size
        val total = expectedSize.coerceAtLeast(1L)
        var transferred = 0L
        var lastPct = -1
        val monitor = object : SftpProgressMonitor {
            override fun init(op: Int, src: String?, dst: String?, max: Long) { onProgress(0) }
            override fun count(count: Long): Boolean {
                if (cancelled.get()) return false
                transferred += count
                val pct = ((transferred * 100L) / total).toInt().coerceIn(0, 100)
                if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                return !cancelled.get()
            }
            override fun end() { if (!cancelled.get()) onProgress(100) }
        }
        commitDownload(localFile, expectedSize, cancelled) { part ->
            part.outputStream().use { output ->
                sftp.get(source, output, monitor)
                output.fd.sync()
            }
        }
    }
}

internal fun commitDownload(
    destination: File,
    expectedSize: Long,
    cancelled: AtomicBoolean,
    download: (File) -> Unit,
): File {
    val parent = requireNotNull(destination.absoluteFile.parentFile)
    check(parent.isDirectory || parent.mkdirs()) { "无法创建下载目录" }
    val part = File.createTempFile(".solbraid-dl-", ".part", parent)
    try {
        if (cancelled.get()) throw CancellationException("用户已取消下载")
        download(part)
        if (cancelled.get()) throw CancellationException("用户已取消下载")
        check(part.length() == expectedSize) { "下载字节数不完整" }
        java.nio.file.Files.move(
            part.toPath(), destination.toPath(),
            java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        )
        return destination
    } catch (e: Exception) {
        if (cancelled.get()) throw CancellationException("用户已取消下载")
        throw e
    } finally {
        part.delete()
    }
}
