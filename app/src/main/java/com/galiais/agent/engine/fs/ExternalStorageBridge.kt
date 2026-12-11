package com.galiais.agent.engine.fs

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android 外部存储双向互传桥：
 * - 支持一键保存到 `Download/Solbraid`（Android 10+ 走 MediaStore 免存储权限）与系统相册（图片/视频）；
 * - 支持 SAF 单文件另存为、多文件上传与整文件夹树递归上传；
 * - 支持 FileProvider 安全调起系统分享、`ACTION_VIEW`（用其他应用打开）以及 APK 安装器。
 */
object ExternalStorageBridge {
    fun openAllFilesPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }.onFailure {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }

    internal fun decodePercentSafe(raw: String): String =
        runCatching { java.net.URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrDefault(raw)

    /**
     * 从 SAF Tree/Document ID 或 URI 尾部提取可读的目录/文件名，作为 ContentResolver 查询失败时的安全回退。
     * 示例：`primary:Download/Projects` -> `Projects`；`primary:` -> `内部存储`。
     */
    internal fun extractFallbackDisplayName(
        rawUriString: String?,
        lastPathSegment: String?,
        treeDocId: String?,
        defaultName: String = "file",
    ): String {
        fun parseDocIdLike(candidate: String?): String? {
            val decoded = candidate?.trim()?.takeIf { it.isNotEmpty() }?.let(::decodePercentSafe)?.trim()?.trimEnd('/')
                ?: return null
            if (decoded.isEmpty()) return null
            val colonIdx = decoded.indexOf(':')
            if (colonIdx >= 0) {
                val volume = decoded.substring(0, colonIdx).trim()
                val relPath = decoded.substring(colonIdx + 1).trim('/')
                if (relPath.isNotEmpty()) {
                    val leaf = relPath.substringAfterLast('/').trim()
                    if (leaf.isNotEmpty()) return leaf
                }
                return when (volume.lowercase()) {
                    "primary" -> "内部存储"
                    "home" -> "文档"
                    "" -> null
                    else -> volume
                }
            }
            val leaf = decoded.substringAfterLast('/').trim()
            return leaf.takeIf { it.isNotEmpty() && it != "tree" && it != "document" }
        }

        parseDocIdLike(treeDocId)?.let { return it }
        parseDocIdLike(lastPathSegment)?.let { return it }
        val rawTail = rawUriString
            ?.substringBefore('?')
            ?.substringBefore('#')
            ?.trimEnd('/')
            ?.substringAfterLast('/')
        parseDocIdLike(rawTail)?.let { return it }
        return defaultName
    }

    /** 按优先级返回尝试持久化 SAF URI 权限的标志位组合（若 ROM/提供程序仅授予只读权限，自动回退为仅持久化 READ）。 */
    internal fun persistableGrantFlagCandidates(grantedFlags: Int): List<Int> {
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val write = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val rw = read or write
        val masked = grantedFlags and rw
        return buildList {
            if (masked != 0) {
                add(masked)
                if ((masked and read) != 0 && masked != read) add(read)
            } else {
                add(rw)
                add(read)
            }
        }.distinct()
    }

    /**
     * 安全持久化 SAF 目录授权：先按返回 Intent 授权掩码（或 READ|WRITE）尝试，若提供程序仅允许只读则自动降级持久化 READ，
     * 避免一次性请求 READ|WRITE 抛出 SecurityException 导致连读权限也未持久化。返回实际成功持久化的 flags（0 表示仅会话内有效）。
     */
    fun takePersistableTreePermission(context: Context, treeUri: Uri, grantedFlags: Int = 0): Int {
        for (flags in persistableGrantFlagCandidates(grantedFlags)) {
            if (runCatching { context.contentResolver.takePersistableUriPermission(treeUri, flags) }.isSuccess) {
                return flags
            }
        }
        return 0
    }

    /**
     * 安全查询文档或 SAF 目录树的显示名称：
     * - `OpenDocumentTree` 返回的是原始 Tree URI（`/tree/<docId>`），在 Android/HyperOS 的 DocumentsProvider 上直接 `query()`
     *   会触发 `UnsupportedOperationException: Unsupported Uri`；此处先转换为 `buildDocumentUriUsingTree` 再查询；
     * - 任何 Provider 异常（UnsupportedOperationException / SecurityException / IllegalArgumentException）均兜底回退，绝不崩溃。
     */
    fun queryDisplayName(context: Context, uri: Uri): String {
        val isTree = runCatching { DocumentsContract.isTreeUri(uri) }.getOrDefault(false)
        val treeDocId = if (isTree) runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() else null
        val isDocument = runCatching { DocumentsContract.isDocumentUri(context, uri) }.getOrDefault(false)
        val queryUri = if (isTree && !isDocument && !treeDocId.isNullOrBlank()) {
            runCatching { DocumentsContract.buildDocumentUriUsingTree(uri, treeDocId) }.getOrNull() ?: uri
        } else {
            uri
        }
        val queried = runCatching {
            context.contentResolver.query(queryUri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (c.moveToFirst()) {
                    val col = if (idx >= 0) idx else 0
                    if (!c.isNull(col)) c.getString(col) else null
                } else null
            }
        }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val fallbackDocId = if (isDocument) {
            runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
        } else {
            treeDocId
        }
        return queried ?: extractFallbackDisplayName(
            rawUriString = runCatching { uri.toString() }.getOrNull(),
            lastPathSegment = runCatching { uri.lastPathSegment }.getOrNull(),
            treeDocId = fallbackDocId,
            defaultName = if (isTree && !isDocument) "外部目录" else "file",
        )
    }

    fun queryFileSize(context: Context, uri: Uri): Long {
        val isTree = runCatching { DocumentsContract.isTreeUri(uri) }.getOrDefault(false)
        val isDocument = runCatching { DocumentsContract.isDocumentUri(context, uri) }.getOrDefault(false)
        val queryUri = if (isTree && !isDocument) {
            runCatching {
                DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
            }.getOrNull() ?: uri
        } else {
            uri
        }
        return runCatching {
            context.contentResolver.query(queryUri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.SIZE)
                if (c.moveToFirst()) {
                    val col = if (idx >= 0) idx else 0
                    if (!c.isNull(col)) c.getLong(col) else -1L
                } else -1L
            } ?: -1L
        }.getOrDefault(-1L)
    }

    /** 一键将任意本地可读文件保存到手机 `Download/Solbraid/`（Android 10+ 零额外权限）。 */
    fun saveToDownloads(
        context: Context,
        sourceFile: File,
        displayName: String,
        mimeType: String = TextCodec.guessMimeType(displayName),
        cancelled: AtomicBoolean = AtomicBoolean(false),
        onBytes: (Long) -> Unit = {},
    ): String {
        val safeName = sanitizeFilename(displayName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val ext = safeName.substringAfterLast('.', "").lowercase()
            // Android MediaStore 对 text/plain 会强制给 .kt/.py/.sh 等代码文件追加 .txt 后缀；仅对标准后缀传递具体 MIME，其余走 octet-stream 以完整保留原文件名
            val storeMime = if (mimeType == "text/plain" && ext != "txt") "application/octet-stream" else mimeType
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, storeMime)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Solbraid")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("无法在手机下载目录创建文件")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    sourceFile.inputStream().use { input -> copyStream(input, out, cancelled, onBytes) }
                } ?: error("无法打开下载目录输出流")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return "Download/Solbraid/$safeName"
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Solbraid").apply { mkdirs() }
            val dst = uniqueFile(dir, safeName)
            sourceFile.inputStream().use { input ->
                dst.outputStream().use { out -> copyStream(input, out, cancelled, onBytes) }
            }
            return dst.absolutePath
        }
    }

    /** 一键保存图片或视频到系统相册（Pictures/Solbraid 或 Movies/Solbraid）。 */
    fun saveToGallery(
        context: Context,
        sourceFile: File,
        displayName: String,
        isVideo: Boolean,
        mimeType: String = TextCodec.guessMimeType(displayName),
    ): String {
        val safeName = sanitizeFilename(displayName)
        val collection = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val relDir = if (isVideo) "${Environment.DIRECTORY_MOVIES}/Solbraid" else "${Environment.DIRECTORY_PICTURES}/Solbraid"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values) ?: error("无法写入系统相册")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { it.copyTo(out) }
            } ?: error("无法打开相册写入流")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            return "$relDir/$safeName"
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    /** 将本地文件流式导出到用户通过 SAF `CreateDocument` 选定的任意位置。 */
    fun exportToUri(
        context: Context,
        sourceFile: File,
        destUri: Uri,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        onBytes: (Long) -> Unit = {},
    ) {
        context.contentResolver.openOutputStream(destUri, "wt")?.use { out ->
            sourceFile.inputStream().use { input -> copyStream(input, out, cancelled, onBytes) }
        } ?: error("无法写入目标导出文件")
    }

    /** 使用系统分享面板分享文件。 */
    fun shareFile(context: Context, stagedFile: File, displayName: String, mimeType: String = TextCodec.guessMimeType(displayName)) {
        val shareFile = ensureInViewerCache(context, stagedFile, displayName)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", shareFile)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, displayName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "分享 $displayName").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** 调用系统「用其他应用打开」（对 `.apk` 自动调用系统安装器）。 */
    fun openWithExternalApp(context: Context, stagedFile: File, displayName: String, mimeType: String = TextCodec.guessMimeType(displayName)) {
        val viewFile = ensureInViewerCache(context, stagedFile, displayName)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", viewFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(intent, "打开方式 · $displayName").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** 递归列出 SAF 选定文件夹树中的所有相对路径与文档 URI，用于整文件夹上传。 */
    fun walkDocumentTree(context: Context, treeUri: Uri): List<Pair<String, Uri>> {
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrElse {
            throw IllegalStateException("所选路径不是有效的外部文件夹授权", it)
        }
        val results = mutableListOf<Pair<String, Uri>>()
        fun walk(parentDocId: String, relPrefix: String, depth: Int) {
            if (depth > 48) return
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            )
            val cursor = try {
                context.contentResolver.query(childrenUri, projection, null, null, null)
            } catch (e: SecurityException) {
                throw IllegalStateException("外部文件夹访问权限不足，请重新选择", e)
            } catch (e: UnsupportedOperationException) {
                throw IllegalStateException("当前文件提供程序不支持读取该文件夹内容", e)
            } catch (e: IllegalArgumentException) {
                throw IllegalStateException("外部文件夹地址无效，请重新选择", e)
            }
            cursor?.use { c ->
                val idxId = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val idxName = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val idxMime = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (c.moveToNext()) {
                    val docId = if (idxId >= 0 && !c.isNull(idxId)) c.getString(idxId).orEmpty() else continue
                    if (docId.isEmpty()) continue
                    val rawName = if (idxName >= 0 && !c.isNull(idxName)) c.getString(idxName).orEmpty() else continue
                    val safe = sanitizeFilename(rawName)
                    val mime = if (idxMime >= 0 && !c.isNull(idxMime)) c.getString(idxMime).orEmpty() else ""
                    val rel = if (relPrefix.isEmpty()) safe else "$relPrefix/$safe"
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        walk(docId, rel, depth + 1)
                    } else {
                        results += rel to DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    }
                }
            }
        }
        walk(rootDocId, "", 0)
        return results
    }

    private fun ensureInViewerCache(context: Context, src: File, displayName: String): File {
        return createShareSnapshot(File(context.cacheDir, "file-viewer/share-snapshots"), src, displayName)
    }

    @Synchronized
    internal fun createShareSnapshot(cache: File, src: File, displayName: String): File {
        check(cache.isDirectory || cache.mkdirs()) { "无法创建分享缓存目录" }
        val directory = java.nio.file.Files.createTempDirectory(cache.toPath(), "share-").toFile()
        val snapshot = File(directory, sanitizeFilename(displayName).takeUnless { it == "." } ?: "file")
        try {
            src.inputStream().use { input -> snapshot.outputStream().use { input.copyTo(it) } }
            check(snapshot.setReadOnly()) { "无法保护分享快照" }
        } catch (e: Exception) {
            snapshot.delete()
            directory.delete()
            throw e
        }
        val cutoff = System.currentTimeMillis() - 24L * 3600_000L
        cache.listFiles().orEmpty().filter {
            it != directory && it.name.startsWith("share-") && it.lastModified() < cutoff
        }.forEach { old ->
            old.listFiles().orEmpty().forEach { it.delete() }
            old.delete()
        }
        return snapshot
    }

    fun sanitizeFilename(raw: String): String =
        raw.substringAfterLast('/').substringAfterLast('\\').replace("..", "_").replace('\u0000', '_').trim().ifEmpty { "file" }

    fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!java.nio.file.Files.exists(candidate.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return candidate
        val stem = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "").let { if (it == name || it.isEmpty()) "" else ".$it" }
        var idx = 1
        while (java.nio.file.Files.exists(candidate.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            candidate = File(dir, "$stem ($idx)$ext")
            idx++
        }
        return candidate
    }

    fun copyStream(input: InputStream, output: java.io.OutputStream, cancelled: AtomicBoolean, onBytes: (Long) -> Unit) {
        val buf = ByteArray(131_072)
        var total = 0L
        while (true) {
            if (cancelled.get()) throw InterruptedException("传输已取消")
            val n = input.read(buf)
            if (n <= 0) break
            output.write(buf, 0, n)
            total += n
            onBytes(total)
        }
        output.flush()
    }
}
