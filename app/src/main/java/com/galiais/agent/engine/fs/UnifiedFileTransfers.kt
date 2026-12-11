package com.galiais.agent.engine.fs

import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [UnifiedFileRepository] 的扩展能力模块：
 * 跨存储域流式复制/移动、批量重命名、外部多文件/整文件夹上传、下载/相册/另存为导出、
 * 流式压缩解压、双模搜索（文件名 + 全文 Grep）、磁盘空间分析与 Git 状态角标。
 */

private val FileScope.isLinuxDomain: Boolean
    get() = this == FileScope.LINUX_ROOT || this == FileScope.LINUX_WORKSPACE

internal suspend fun UnifiedFileRepository.copySingleRef(
    src: FileRef,
    dst: FileRef,
    cancelled: AtomicBoolean,
    ancestors: Set<String> = emptySet(),
    onBytes: (Long) -> Unit,
) {
    if (cancelled.get()) throw InterruptedException("已取消")
    assertWriteAllowed(dst.scope, dst.normalizedPath)
    val srcNode = stat(src)
    val sourceId = transferIdentity(src)
    check(sourceId != transferIdentity(dst)) { "不能覆盖源文件本身" }
    check(sourceId !in ancestors) { "目录包含循环链接：${srcNode.name}" }
    if (srcNode.isDirectory) {
        assertTransferDestination(src, dst)
        val children = list(src.scope, src.normalizedPath, includeHidden = true)
        if (!isSafPath(dst.scope, dst.normalizedPath)) mkdir(dst.scope, dst.normalizedPath)
        if (!src.scope.isLinuxDomain && !dst.scope.isLinuxDomain &&
            !isSafPath(src.scope, src.path) && !isSafPath(dst.scope, dst.path) &&
            (usesRootBackend(src.scope) || usesRootBackend(dst.scope))) {
            rootDaemon.copyDirectoryContents(physicalPathFor(src.scope, src.path), physicalPathFor(dst.scope, dst.path))
            return
        }
        var total = 0L
        for (child in children) {
            if (cancelled.get()) throw InterruptedException("已取消")
            val childDst = prepareTransferTarget(dst.scope, dst.normalizedPath, child.name, child.isDirectory, ConflictPolicy.OVERWRITE, child.octalMode)!!
            val base = total
            copySingleRef(FileRef(child.scope, child.path), childDst, cancelled, ancestors + sourceId) { bytes ->
                total = base + bytes
                onBytes(total)
            }
        }
    } else {
        check(!srcNode.isSpecialFile) { "不能复制特殊设备文件：${srcNode.name}" }
        val staged = stageReadableFile(src)
        val tmp = rootDaemon.newStageFile("copy-")
        try {
            staged.inputStream().use { input ->
                tmp.outputStream().use { output -> ExternalStorageBridge.copyStream(input, output, cancelled, onBytes) }
            }
            if (cancelled.get()) throw InterruptedException("已取消")
            writeLocalFileTo(dst, tmp, createModeOctal = srcNode.octalMode)
        } finally {
            tmp.delete()
        }
    }
}

private fun UnifiedFileRepository.transferIdentity(ref: FileRef): String {
    if (isSafPath(ref.scope, ref.normalizedPath)) {
        val (_, uri, docId) = parseSafRef(ref.normalizedPath)
        if (uri.authority == "com.android.externalstorage.documents" && docId.startsWith("primary:")) {
            return File(Environment.getExternalStorageDirectory(), docId.substringAfter(':')).canonicalPath
        }
        return "document:${uri.authority}:$docId"
    }
    val physical = File(physicalPathFor(ref.scope, ref.normalizedPath))
    if (ref.scope.isLinuxDomain) return physical.absolutePath
    if (usesRootBackend(ref.scope) || (!physical.exists() && hasRoot)) {
        val quoted = "'" + physical.absolutePath.replace("'", "'\"'\"'") + "'"
        val resolved = rootDaemon.exec("readlink -f -- $quoted")
        check(resolved.exitCode == 0 && resolved.stdout.trim().startsWith('/')) { "无法确认目标实际路径：${ref.path}" }
        return resolved.stdout.trim()
    }
    return physical.canonicalPath
}

private suspend fun UnifiedFileRepository.assertTransferDestination(src: FileRef, destination: FileRef) {
    val sourceId = transferIdentity(src)
    val targetId = transferIdentity(destination)
    check(targetId != sourceId) { "不能将目录复制或移动到自身" }
    if (!sourceId.startsWith("document:") && !targetId.startsWith("document:")) {
        check(!targetId.startsWith(sourceId.trimEnd('/') + "/")) { "不能将目录复制或移动到其子目录" }
    } else if (isSafPath(src.scope, src.normalizedPath) && isSafPath(destination.scope, destination.normalizedPath)) {
        val (_, sourceTree, sourceDoc) = parseSafRef(src.normalizedPath)
        val (_, targetTree, targetDoc) = parseSafRef(destination.normalizedPath)
        if (sourceTree.authority == targetTree.authority) {
            val sourceUri = DocumentsContract.buildDocumentUriUsingTree(sourceTree, sourceDoc)
            val targetUri = DocumentsContract.buildDocumentUriUsingTree(targetTree, targetDoc)
            val providerResult = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try { DocumentsContract.isChildDocument(app.contentResolver, sourceUri, targetUri) }
                catch (_: UnsupportedOperationException) { null }
            } else null
            val isChild = providerResult ?: run {
                val pending = ArrayDeque<FileRef>().apply { add(src) }
                val visited = mutableSetOf<String>()
                var found = false
                while (pending.isNotEmpty() && !found) {
                    val next = pending.removeLast()
                    if (!visited.add(transferIdentity(next))) continue
                    for (node in list(next.scope, next.path, includeHidden = true)) {
                        val child = FileRef(node.scope, node.path)
                        if (transferIdentity(child) == targetId) { found = true; break }
                        if (node.isDirectory) pending.add(child)
                    }
                }
                found
            }
            check(!isChild) { "不能将目录复制或移动到其子目录" }
        }
    }
}

internal suspend fun UnifiedFileRepository.prepareTransferTarget(
    scope: FileScope, dir: String, name: String, directory: Boolean, policy: ConflictPolicy,
    modeOctal: String = "644",
): FileRef? {
    var candidate = name
    var existing = findExistingInDirectory(scope, dir, candidate)
    if (existing != null) {
        when (policy) {
            ConflictPolicy.SKIP -> return null
            ConflictPolicy.OVERWRITE -> {
                check(stat(existing).isDirectory == directory) { "同名文件与文件夹冲突：$name" }
                return existing
            }
            ConflictPolicy.RENAME, ConflictPolicy.ASK -> {
                val stem = name.substringBeforeLast('.', name)
                val ext = name.removePrefix(stem)
                var i = 1
                do {
                    candidate = "$stem (${i++})$ext"
                    existing = findExistingInDirectory(scope, dir, candidate)
                } while (existing != null)
            }
        }
    }
    return if (directory) createDirectoryIn(scope, dir, candidate)
    else createFileInDirectory(scope, dir, candidate, octalMode = modeOctal)
}

/** 执行剪贴板粘贴（无缝支持任意两个存储域间的跨区复制/移动）。 */
suspend fun UnifiedFileRepository.pasteClipboard(
    targetScope: FileScope,
    targetDir: String,
    conflictPolicy: ConflictPolicy = ConflictPolicy.RENAME,
): Int = withContext(Dispatchers.IO) {
    val clip = clipboard.value ?: return@withContext 0
    val verb = if (clip.mode == ClipboardMode.CUT) "移动" else "复制"
    var processed = 0
    runTrackedTransfer(title = "$verb ${clip.items.size} 项到 ${targetDir.substringAfterLast('/').ifEmpty { "/" }}", totalItems = clip.items.size) { cancelled, report ->
        var totalBytes = 0L
        for ((idx, srcRef) in clip.items.withIndex()) {
            if (cancelled.get()) throw InterruptedException("已取消$verb")
            val node = stat(srcRef)
            if (clip.mode == ClipboardMode.CUT) {
                assertWriteAllowed(srcRef.scope, srcRef.normalizedPath)
                check(!rootDaemon.isUnremovablePath(srcRef.scope, srcRef.normalizedPath)) { "不能移动系统或工作区根目录" }
            }
            if (node.isDirectory) assertTransferDestination(srcRef, FileRef(targetScope, targetDir))
            val existing = findExistingInDirectory(targetScope, targetDir, node.name)
            val sameTarget = existing != null && transferIdentity(srcRef) == transferIdentity(existing)
            if (sameTarget && clip.mode == ClipboardMode.CUT) continue
            val dstRef = prepareTransferTarget(targetScope, targetDir, node.name, node.isDirectory,
                if (sameTarget) ConflictPolicy.RENAME else conflictPolicy, node.octalMode) ?: continue
            report(node.name, idx, totalBytes)
            if (clip.mode == ClipboardMode.CUT && !srcRef.scope.isLinuxDomain && !dstRef.scope.isLinuxDomain &&
                !isSafPath(srcRef.scope, srcRef.path) && !isSafPath(dstRef.scope, dstRef.path) &&
                !usesRootBackend(srcRef.scope) && !usesRootBackend(dstRef.scope)) {
                val source = File(physicalPathFor(srcRef.scope, srcRef.path))
                val target = File(physicalPathFor(dstRef.scope, dstRef.path))
                if (source.renameTo(target)) {
                    processed++
                    report(node.name, idx + 1, totalBytes)
                    continue
                }
            }
            val baseBytes = totalBytes
            var itemCopied = 0L
            copySingleRef(srcRef, dstRef, cancelled) { copied ->
                itemCopied = copied
                report(srcRef.name, idx, baseBytes + copied)
            }
            totalBytes = baseBytes + itemCopied
            if (clip.mode == ClipboardMode.CUT) {
                delete(srcRef, moveToTrash = false)
            }
            processed++
            report(srcRef.name, idx + 1, totalBytes)
        }
    }
    if (clip.mode == ClipboardMode.CUT) clearClipboard()
    processed
}

private suspend fun UnifiedFileRepository.resolveUniquePath(scope: FileScope, dir: String, name: String): String {
    val stem = name.substringBeforeLast('.', name)
    val ext = name.substringAfterLast('.', "").let { if (it == name || it.isEmpty()) "" else ".$it" }
    var idx = 1
    var candidate = joinVfsPath(dir, name)
    while (runCatching { stat(FileRef(scope, candidate)); true }.getOrDefault(false)) {
        candidate = joinVfsPath(dir, "$stem ($idx)$ext")
        idx++
    }
    return candidate
}

/** 批量上传外部多选文件到当前目录（无 4MB 上限；遇到 ZIP 可选直接保存原包或解压导入）。 */
suspend fun UnifiedFileRepository.importExternalUris(
    uris: List<Uri>,
    targetScope: FileScope,
    targetDir: String,
    extractZip: Boolean = false,
    conflictPolicy: ConflictPolicy = ConflictPolicy.RENAME,
): String = withContext(Dispatchers.IO) {
    require(uris.isNotEmpty()) { "未选择文件" }
    var totalFiles = 0
    runTrackedTransfer(title = "上传 ${uris.size} 个外部文件", totalItems = uris.size) { cancelled, report ->
        var bytesDone = 0L
        for ((idx, uri) in uris.withIndex()) {
            if (cancelled.get()) throw InterruptedException("已取消上传")
            val rawName = ExternalStorageBridge.sanitizeFilename(ExternalStorageBridge.queryDisplayName(app, uri))
            report(rawName, idx, bytesDone)
            if (extractZip && rawName.lowercase().endsWith(".zip")) {
                val extractDir = File(app.cacheDir, "zip-in-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
                try {
                    val count = app.contentResolver.openInputStream(uri)?.use { input ->
                        ArchiveEngine.extractZipStream(input, extractDir, cancelled = cancelled) { name, _, b ->
                            report(name, idx, bytesDone + b)
                        }
                    } ?: error("无法读取 ZIP 文件：$rawName")
                    commitLocalTreeToScope(extractDir, targetScope, targetDir, conflictPolicy, cancelled) { name, b ->
                        bytesDone += b
                        report(name, idx, bytesDone)
                    }
                    totalFiles += count
                } finally {
                    extractDir.deleteRecursively()
                }
            } else {
                val dstRef = if (isSafPath(targetScope, targetDir)) {
                    prepareTransferTarget(targetScope, targetDir, rawName, directory = false, policy = conflictPolicy)
                        ?: continue
                } else {
                    var dstPath = joinVfsPath(targetDir, rawName)
                    val exists = runCatching { stat(FileRef(targetScope, dstPath)); true }.getOrDefault(false)
                    if (exists) {
                        when (conflictPolicy) {
                            ConflictPolicy.SKIP -> continue
                            ConflictPolicy.RENAME, ConflictPolicy.ASK -> dstPath = resolveUniquePath(targetScope, targetDir, rawName)
                            ConflictPolicy.OVERWRITE -> Unit
                        }
                    }
                    FileRef(targetScope, dstPath)
                }
                val tmp = rootDaemon.newStageFile("up-")
                try {
                    app.contentResolver.openInputStream(uri)?.use { input ->
                        tmp.outputStream().use { out ->
                            ExternalStorageBridge.copyStream(input, out, cancelled) { b -> report(rawName, idx, bytesDone + b) }
                        }
                    } ?: error("无法读取外部文件：$rawName")
                    bytesDone += tmp.length()
                    writeLocalFileTo(dstRef, tmp)
                    totalFiles++
                } finally {
                    tmp.delete()
                }
            }
            report(rawName, idx + 1, bytesDone)
        }
    }
    "已上传 $totalFiles 个文件到 ${targetDir.substringAfterLast('/').ifEmpty { "/" }}"
}

/** 整文件夹递归上传（通过 Android SAF DocumentTree）。 */
suspend fun UnifiedFileRepository.importExternalFolderTree(
    treeUri: Uri,
    targetScope: FileScope,
    targetDir: String,
    conflictPolicy: ConflictPolicy = ConflictPolicy.RENAME,
): String = withContext(Dispatchers.IO) {
    val items = ExternalStorageBridge.walkDocumentTree(app, treeUri)
    check(items.isNotEmpty()) { "所选文件夹为空" }
    val rootFolderName = ExternalStorageBridge.sanitizeFilename(ExternalStorageBridge.queryDisplayName(app, treeUri))
    val rootTarget = prepareTransferTarget(targetScope, targetDir, rootFolderName, true, conflictPolicy)
        ?: return@withContext "已跳过同名文件夹「$rootFolderName」"
    var written = 0
    runTrackedTransfer(title = "上传文件夹「$rootFolderName」", totalItems = items.size) { cancelled, report ->
        var bytesDone = 0L
        for ((idx, pair) in items.withIndex()) {
            if (cancelled.get()) throw InterruptedException("已取消上传文件夹")
            val (relPath, docUri) = pair
            val segments = splitValidatedRelativePath(relPath)
            val parent = if (segments.size == 1) rootTarget else
                createDirectoryIn(targetScope, rootTarget.path, segments.dropLast(1).joinToString("/"))
            val target = prepareTransferTarget(targetScope, parent.path, segments.last(), false, conflictPolicy) ?: continue
            val tmp = rootDaemon.newStageFile("dirup-")
            try {
                app.contentResolver.openInputStream(docUri)?.use { input ->
                    tmp.outputStream().use { out ->
                        ExternalStorageBridge.copyStream(input, out, cancelled) { b -> report(relPath, idx, bytesDone + b) }
                    }
                } ?: error("无法读取外部文件：$relPath")
                bytesDone += tmp.length()
                writeLocalFileTo(target, tmp)
                written++
            } finally {
                tmp.delete()
            }
            report(relPath, idx + 1, bytesDone)
        }
    }
    "已上传文件夹「$rootFolderName」（共 $written 个文件）"
}

private suspend fun UnifiedFileRepository.commitLocalTreeToScope(
    localDir: File,
    targetScope: FileScope,
    targetDir: String,
    conflictPolicy: ConflictPolicy,
    cancelled: AtomicBoolean,
    onFile: (String, Long) -> Unit,
) {
    val base = localDir.canonicalFile
    val visitedInodes = HashSet<Pair<Long, Long>>()
    val visitedPaths = HashSet<String>()
    fun walk(dir: File, relPrefix: String, depth: Int): List<Pair<String, File>> {
        if (depth > 96) return emptyList()
        val (dirIsLink, dirInode) = LocalFsHelper.lstatIdentity(dir)
        if (dirIsLink) return emptyList()
        if (dirInode != null && !visitedInodes.add(dirInode)) return emptyList()
        if (dirInode == null) {
            val canon = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
            if (!visitedPaths.add(canon)) return emptyList()
        }
        val out = mutableListOf<Pair<String, File>>()
        for (c in dir.listFiles().orEmpty()) {
            val (cIsLink, _) = LocalFsHelper.lstatIdentity(c)
            if (cIsLink) continue
            val rel = if (relPrefix.isEmpty()) c.name else "$relPrefix/${c.name}"
            if (c.isDirectory) out += walk(c, rel, depth + 1) else if (c.isFile) out += rel to c
        }
        return out
    }
    val safTarget = isSafPath(targetScope, targetDir)
    for ((rel, file) in walk(base, "", 0)) {
        if (cancelled.get()) throw InterruptedException("已取消")
        if (safTarget) {
            val segments = splitValidatedRelativePath(rel)
            val parentRef = if (segments.size == 1) FileRef(targetScope, targetDir)
            else createDirectoryIn(targetScope, targetDir, segments.dropLast(1).joinToString("/"))
            val dstRef = prepareTransferTarget(targetScope, parentRef.path, segments.last(), directory = false, policy = conflictPolicy)
                ?: continue
            writeLocalFileTo(dstRef, file)
            onFile(rel, file.length())
            continue
        }
        val fullTarget = normalizeVfsPath("$targetDir/$rel")
        val parent = fullTarget.substringBeforeLast('/').ifEmpty { "/" }
        mkdir(targetScope, parent)
        val finalTarget = if (conflictPolicy != ConflictPolicy.OVERWRITE && runCatching { stat(FileRef(targetScope, fullTarget)); true }.getOrDefault(false)) {
            if (conflictPolicy == ConflictPolicy.SKIP) continue
            resolveUniquePath(targetScope, parent, file.name)
        } else fullTarget
        writeLocalFileTo(FileRef(targetScope, finalTarget), file)
        onFile(rel, file.length())
    }
}

/** 导出单文件到手机「Download/Solbraid」目录。 */
suspend fun UnifiedFileRepository.saveFileToDownloads(ref: FileRef): String = withContext(Dispatchers.IO) {
    runTrackedTransfer(title = "保存到下载：${ref.name}") { cancelled, report ->
        val staged = stageReadableFile(ref)
        ExternalStorageBridge.saveToDownloads(app, staged, ref.name, cancelled = cancelled) { b -> report(ref.name, 0, b) }
    }
}

/** 导出单文件到 SAF 选定的任意外部位置。 */
suspend fun UnifiedFileRepository.exportSingleFileToUri(ref: FileRef, destUri: Uri) = withContext(Dispatchers.IO) {
    runTrackedTransfer(title = "另存为：${ref.name}") { cancelled, report ->
        val staged = stageReadableFile(ref)
        ExternalStorageBridge.exportToUri(app, staged, destUri, cancelled = cancelled) { b -> report(ref.name, 0, b) }
    }
}

private suspend fun UnifiedFileRepository.stageSafDirectoryToLocal(ref: FileRef, dstDir: File, depth: Int = 0) {
    if (depth > 32) return
    dstDir.mkdirs()
    val children = list(ref.scope, ref.normalizedPath, includeHidden = true)
    for (child in children) {
        val safeName = ExternalStorageBridge.sanitizeFilename(child.name)
        val childDst = File(dstDir, safeName)
        if (child.isDirectory) {
            stageSafDirectoryToLocal(child.ref, childDst, depth + 1)
        } else {
            val staged = stageReadableFile(child.ref)
            staged.inputStream().use { input -> childDst.outputStream().use { out -> input.copyTo(out) } }
        }
    }
}

private suspend fun UnifiedFileRepository.stageRefsForArchive(refs: List<FileRef>, stagedDir: File): List<Pair<String, File>> =
    refs.map { ref ->
        val norm = ref.normalizedPath
        if (isSafPath(ref.scope, norm)) {
            val node = runCatching { stat(ref) }.getOrNull()
            val entryName = ExternalStorageBridge.sanitizeFilename(node?.name ?: ref.name)
            if (node?.isDirectory == true) {
                val sub = File(stagedDir, entryName).apply { mkdirs() }
                stageSafDirectoryToLocal(ref, sub)
                entryName to sub
            } else {
                entryName to stageReadableFile(ref)
            }
        } else {
            val phys = File(physicalPathFor(ref.scope, norm))
            if (!usesRootBackend(ref.scope) && phys.exists() && phys.canRead()) {
                ref.name to phys
            } else if (runCatching { stat(ref).isDirectory }.getOrDefault(false)) {
                val sub = File(stagedDir, ExternalStorageBridge.sanitizeFilename(ref.name)).apply { mkdirs() }
                rootDaemon.stageDirectoryToReadable(phys.absolutePath, sub)
                ref.name to sub
            } else {
                ref.name to stageReadableFile(ref)
            }
        }
    }

/** 流式打包选定文件/目录为 ZIP 并写入目标 URI（或原地保存）。 */
suspend fun UnifiedFileRepository.compressToZipUri(refs: List<FileRef>, destUri: Uri, excludeBuildDirs: Boolean = false): Int =
    withContext(Dispatchers.IO) {
        val stagedDir = File(app.cacheDir, "zip-out-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        try {
            val sources = stageRefsForArchive(refs, stagedDir)
            runTrackedTransfer(title = "打包导出 ZIP", totalItems = refs.size) { cancelled, report ->
                app.contentResolver.openOutputStream(destUri, "wt")?.use { out ->
                    ArchiveEngine.createZipStream(sources, out, excludeBuildDirs, cancelled) { item, done, bytes ->
                        report(item, done, bytes)
                    }
                } ?: error("无法打开 ZIP 导出目标")
            }
        } finally {
            stagedDir.deleteRecursively()
        }
    }

/** 在当前目录原地创建 ZIP 压缩包。 */
suspend fun UnifiedFileRepository.compressInPlace(refs: List<FileRef>, targetScope: FileScope, targetDir: String, archiveName: String): FileRef =
    withContext(Dispatchers.IO) {
        val cleanName = if (archiveName.lowercase().endsWith(".zip")) archiveName else "$archiveName.zip"
        val tmpZip = rootDaemon.newStageFile("pack-")
        val stagedDir = File(app.cacheDir, "zip-in-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        try {
            val sources = stageRefsForArchive(refs, stagedDir)
            runTrackedTransfer(title = "压缩为 $cleanName", totalItems = refs.size) { cancelled, report ->
                tmpZip.outputStream().use { out ->
                    ArchiveEngine.createZipStream(sources, out, excludeBuildDirs = false, cancelled = cancelled) { item, done, bytes ->
                        report(item, done, bytes)
                    }
                }
            }
            val dstRef = if (isSafPath(targetScope, targetDir)) {
                prepareTransferTarget(targetScope, targetDir, cleanName, directory = false, policy = ConflictPolicy.RENAME)
                    ?: error("无法在外部 SAF 目录创建压缩包：$cleanName")
            } else {
                FileRef(targetScope, joinVfsPath(targetDir, cleanName))
            }
            writeLocalFileTo(dstRef, tmpZip)
            dstRef
        } finally {
            tmpZip.delete()
            stagedDir.deleteRecursively()
        }
    }

// The extraction process has exited before this private tree is removed.
private fun deleteExtractionTree(file: File) {
    val path = file.toPath()
    if (java.nio.file.Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
        file.setReadable(true, true)
        file.setWritable(true, true)
        file.setExecutable(true, true)
        for (child in file.listFiles() ?: error("无法清理解压暂存目录：" + file.path)) deleteExtractionTree(child)
    }
    java.nio.file.Files.deleteIfExists(path)
}

internal object TarQuota {
    const val single = 512L * 1024 * 1024
    const val total = 2L * 1024 * 1024 * 1024
    const val reserve = 64L * 1024 * 1024
    // GNU/toybox: mode owner/group size. bsdtar: mode links owner group size.
    private val listing = Regex("""^([-d]\S*)\s+(?:\S+/\S+|\d+\s+\S+\s+\S+)\s+(\d+)\s+.+$""")

    fun add(bytes: Long, size: Long): Long {
        check(size in 0..single && bytes <= total - size) { "TAR 展开字节超过单文件或总量配额" }
        return bytes + size
    }

    fun listedSize(line: String): Long {
        val match = listing.matchEntire(line) ?: error("不支持的 TAR 条目或列表格式：${line.take(120)}")
        return match.groupValues[2].toLong()
    }

    fun checkOutput(dir: File) {
        check(dir.usableSpace >= reserve) { "TAR 解压卷剩余空间不足" }
        var bytes = 0L
        java.nio.file.Files.walkFileTree(dir.toPath(), object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
            override fun visitFile(path: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                check(attrs.isRegularFile) { "TAR 输出包含非常规文件" }
                bytes = add(bytes, attrs.size())
                return java.nio.file.FileVisitResult.CONTINUE
            }
        })
    }
}

/** 解压压缩包到指定目录（支持 `.zip` 原生流式解压及 `.tar.*` 安全预检解压）。 */
suspend fun UnifiedFileRepository.extractArchive(ref: FileRef, targetScope: FileScope, targetDir: String): Int =
    withContext(Dispatchers.IO) {
        val ext = ref.name.lowercase()
        val staged = stageReadableFile(ref)
        val tmpOut = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "extract-").toFile()
        var tarSnapshot: File? = null
        try {
            runTrackedTransfer(title = "解压 ${ref.name}") { cancelled, report ->
                val count = if (ext.endsWith(".zip") || ext.endsWith(".jar") || ext.endsWith(".apk") || ext.endsWith(".aar")) {
                    staged.inputStream().use { input ->
                        ArchiveEngine.extractZipStream(input, tmpOut, cancelled = cancelled) { name, done, bytes ->
                            report(name, done, bytes)
                        }
                    }
                } else {
                    // 安全预检 tar 列表：拦截路径穿越（../、绝对路径）、符号链接/硬链接/设备文件及超量条目，并在异常或取消时强杀子进程
                    val archive = File.createTempFile("extract-input-", ".tar", app.cacheDir)
                    tarSnapshot = archive
                    staged.inputStream().use { input ->
                        check(staged.length() <= archive.usableSpace - TarQuota.reserve) { "TAR 暂存空间不足" }
                        archive.outputStream().use { out ->
                            ExternalStorageBridge.copyStream(input, out, cancelled) {
                                check(archive.usableSpace >= TarQuota.reserve) { "TAR 暂存空间不足" }
                            }
                        }
                    }
                    val listProc = ProcessBuilder("tar", "-tf", archive.absolutePath).redirectErrorStream(true).start()
                    try {
                        var entryCount = 0
                        listProc.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                            for (rawLine in lines) {
                                if (cancelled.get()) {
                                    listProc.destroyForcibly()
                                    throw InterruptedException("已取消解压")
                                }
                                val line = rawLine.trimEnd('\r')
                                if (line.isBlank()) continue
                                entryCount++
                                check(entryCount <= 50_000) { "归档条目数超过安全上限（50,000），已中止解压" }
                                val cleaned = line.removePrefix("./")
                                if (cleaned.isEmpty() || cleaned == ".") continue
                                check(ArchiveEngine.normalizeEntryPath(cleaned) != null) {
                                    "检测到归档路径穿越条目，已拦截：${line.take(120)}"
                                }
                            }
                        }
                        check(listProc.waitFor() == 0) { "无法校验归档内容，文件可能已损坏或格式不支持" }
                    } finally {
                        runCatching { listProc.destroyForcibly() }
                    }

                    val verboseProc = ProcessBuilder("tar", "--numeric-owner", "-tvf", archive.absolutePath).redirectErrorStream(true).start()
                    try {
                        var listedBytes = 0L
                        verboseProc.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                            for (rawLine in lines) {
                                if (cancelled.get()) {
                                    verboseProc.destroyForcibly()
                                    throw InterruptedException("已取消解压")
                                }
                                listedBytes = TarQuota.add(listedBytes, TarQuota.listedSize(rawLine))
                                check(listedBytes <= tmpOut.usableSpace - TarQuota.reserve) { "TAR 展开所需空间不足" }
                            }
                        }
                        check(verboseProc.waitFor() == 0) { "归档条目安全预检失败" }
                    } finally {
                        runCatching { verboseProc.destroyForcibly() }
                    }

                    val pb = ProcessBuilder("tar", "-xf", archive.absolutePath, "-C", tmpOut.absolutePath).redirectErrorStream(true).start()
                    val outputBuf = StringBuilder()
                    val drainThread = Thread({
                        runCatching {
                            val buf = ByteArray(1024)
                            pb.inputStream.use { input ->
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    if (outputBuf.length < 4096) {
                                        val remaining = 4096 - outputBuf.length
                                        outputBuf.append(String(buf, 0, minOf(n, remaining), Charsets.UTF_8))
                                    }
                                }
                            }
                        }
                    }, "solbraid-tar-drain").apply { isDaemon = true; start() }
                    try {
                        do {
                            if (cancelled.get()) {
                                pb.destroyForcibly()
                                throw InterruptedException("已取消解压")
                            }
                            TarQuota.checkOutput(tmpOut)
                        } while (!pb.waitFor(100, java.util.concurrent.TimeUnit.MILLISECONDS))
                        TarQuota.checkOutput(tmpOut)
                        drainThread.join(1500)
                        check(pb.exitValue() == 0) { "解压失败：${outputBuf.toString().take(400)}" }
                    } finally {
                        pb.destroyForcibly()
                        pb.waitFor()
                    }
                    tmpOut.walkTopDown().count { !LocalFsHelper.lstatIdentity(it).first && it.isFile }
                }
                var committedBytes = 0L
                commitLocalTreeToScope(tmpOut, targetScope, targetDir, ConflictPolicy.RENAME, cancelled) { name, b ->
                    committedBytes += b
                    report(name, count, committedBytes)
                }
                count
            }
        } finally {
            tarSnapshot?.delete()
            deleteExtractionTree(tmpOut)
        }
    }

/** 批量重命名（支持前后缀、查找替换/正则、序号递增）。 */
suspend fun UnifiedFileRepository.batchRename(
    refs: List<FileRef>,
    findText: String,
    replaceText: String,
    prefix: String,
    suffix: String,
    useRegex: Boolean,
    addNumbering: Boolean,
): Int = withContext(Dispatchers.IO) {
    val regex = if (useRegex && findText.isNotEmpty()) Regex(findText) else null
    var renamed = 0
    refs.forEachIndexed { idx, ref ->
        val old = if (isSafPath(ref.scope, ref.normalizedPath)) {
            runCatching { stat(ref).name }.getOrDefault(ref.name)
        } else {
            ref.name
        }
        val stem = old.substringBeforeLast('.', old)
        val ext = old.substringAfterLast('.', "").let { if (it == old || it.isEmpty()) "" else ".$it" }
        var nextStem = when {
            regex != null -> stem.replace(regex, replaceText)
            findText.isNotEmpty() -> stem.replace(findText, replaceText)
            else -> stem
        }
        nextStem = "$prefix$nextStem$suffix" + if (addNumbering) "_%03d".format(idx + 1) else ""
        val nextName = (nextStem.trim() + ext).ifBlank { old }
        if (nextName != old) {
            rename(ref, nextName)
            renamed++
        }
    }
    renamed
}

/** 双模搜索：文件名模糊/通配搜索 + 正文全文搜索（含正则与区分大小写）。 */
suspend fun UnifiedFileRepository.search(
    scope: FileScope,
    rootPath: String,
    query: String,
    contentSearch: Boolean,
    useRegex: Boolean = false,
    caseSensitive: Boolean = false,
    maxResults: Int = 120,
): List<SearchHit> = withContext(Dispatchers.IO) {
    val q = query.trim()
    if (q.isEmpty()) return@withContext emptyList()
    val normRoot = normalizeVfsPath(rootPath)
    if (isSafPath(scope, normRoot)) {
        val pattern = if (useRegex) {
            val opts = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
            runCatching { Regex(q, opts) }.getOrNull() ?: return@withContext emptyList()
        } else null
        val (tree, treeUri, rootDocId) = parseSafRef(normRoot)
        val hits = ArrayList<SearchHit>()
        val skipDirs = setOf(".git", "node_modules", ".gradle", "build", "__pycache__", ".venv")
        val visited = HashSet<String>()
        fun walkSaf(docId: String, depth: Int) {
            if (depth > 16 || hits.size >= maxResults || !visited.add(docId)) return
            val children = runCatching {
                LocalFsHelper.listSafChildren(app, treeUri, docId, "saf://${tree.id}")
            }.getOrDefault(emptyList())
            for (node in children) {
                if (hits.size >= maxResults) return
                val childDocId = Uri.decode(node.path.removePrefix("saf://${tree.id}/"))
                if (node.isDirectory) {
                    if (node.name in skipDirs) continue
                    if (!contentSearch) {
                        val matched = pattern?.containsMatchIn(node.name) ?: node.name.contains(q, ignoreCase = !caseSensitive)
                        if (matched) hits += SearchHit(scope, node.path, node.name, isDirectory = true)
                    }
                    walkSaf(childDocId, depth + 1)
                } else {
                    if (!contentSearch) {
                        val matched = pattern?.containsMatchIn(node.name) ?: node.name.contains(q, ignoreCase = !caseSensitive)
                        if (matched) hits += SearchHit(scope, node.path, node.name, isDirectory = false, size = node.size)
                    } else {
                        if (node.size > 512L * 1024) continue
                        runCatching {
                            val bytes = LocalFsHelper.openSafInput(app, treeUri, childDocId).use { inp ->
                                val out = java.io.ByteArrayOutputStream()
                                val buf = ByteArray(16_384)
                                var total = 0
                                while (total < 512 * 1024) {
                                    val n = inp.read(buf, 0, minOf(buf.size, 512 * 1024 - total))
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                    total += n
                                }
                                out.toByteArray()
                            }
                            if (TextCodec.looksBinary(bytes.copyOf(minOf(bytes.size, 512)))) return@runCatching
                            bytes.toString(Charsets.UTF_8).lineSequence().forEachIndexed { idx, line ->
                                if (hits.size >= maxResults) return@forEachIndexed
                                val matched = pattern?.containsMatchIn(line) ?: line.contains(q, ignoreCase = !caseSensitive)
                                if (matched) {
                                    hits += SearchHit(scope, node.path, node.name, false, idx + 1, line.trim().take(160), node.size)
                                }
                            }
                        }
                    }
                }
            }
        }
        walkSaf(rootDocId, 0)
        return@withContext hits
    }
    val physRoot = physicalPathFor(scope, normRoot)
    if (usesRootBackend(scope) || !File(physRoot).canRead()) {
        return@withContext if (contentSearch) {
            rootDaemon.grepContent(physRoot, normRoot, scope, q, useRegex, caseSensitive, maxResults)
        } else {
            rootDaemon.searchByName(physRoot, normRoot, scope, q, maxResults)
        }
    }
    val rootFile = File(physRoot)
    if (!rootFile.exists() || !rootFile.canRead()) return@withContext emptyList()
    val pattern = if (useRegex) {
        val opts = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
        runCatching { Regex(q, opts) }.getOrNull() ?: return@withContext emptyList()
    } else null
    val hits = ArrayList<SearchHit>()
    val skipDirs = setOf(".git", "node_modules", ".gradle", "build", "__pycache__", ".venv")
    val baseCanon = rootFile.canonicalPath.trimEnd('/')
    val visitedInodes = HashSet<Pair<Long, Long>>()
    val visitedPaths = HashSet<String>()

    fun walk(dir: File, depth: Int) {
        if (depth > 16 || hits.size >= maxResults) return
        val (dirLink, dirInode) = LocalFsHelper.lstatIdentity(dir)
        if (depth > 0 && dirLink) return
        if (dirInode != null && !visitedInodes.add(dirInode)) return
        if (dirInode == null) {
            val canon = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
            if (!visitedPaths.add(canon)) return
        }
        val children = dir.listFiles() ?: return
        for (f in children) {
            if (hits.size >= maxResults) return
            val (fIsLink, _) = LocalFsHelper.lstatIdentity(f)
            if (fIsLink) continue
            val rel = f.canonicalPath.removePrefix(baseCanon).trimStart('/')
            val vPath = if (normRoot == "/") "/$rel" else "$normRoot/$rel"
            if (f.isDirectory) {
                if (f.name in skipDirs) continue
                if (!contentSearch) {
                    val matched = pattern?.containsMatchIn(f.name) ?: f.name.contains(q, ignoreCase = !caseSensitive)
                    if (matched) hits += SearchHit(scope, vPath, f.name, isDirectory = true)
                }
                walk(f, depth + 1)
            } else if (f.isFile) {
                if (!contentSearch) {
                    val matched = pattern?.containsMatchIn(f.name) ?: f.name.contains(q, ignoreCase = !caseSensitive)
                    if (matched) hits += SearchHit(scope, vPath, f.name, isDirectory = false, size = f.length())
                } else {
                    if (f.length() > 2L * 1024 * 1024) continue
                    val head = runCatching { f.inputStream().use { inp -> ByteArray(512).let { b -> b.copyOf(inp.read(b).coerceAtLeast(0)) } } }.getOrNull() ?: continue
                    if (TextCodec.looksBinary(head)) continue
                    runCatching {
                        f.bufferedReader(Charsets.UTF_8).useLines { lines ->
                            var lineNo = 0
                            for (line in lines) {
                                lineNo++
                                if (hits.size >= maxResults) break
                                val matched = pattern?.containsMatchIn(line) ?: line.contains(q, ignoreCase = !caseSensitive)
                                if (matched) {
                                    hits += SearchHit(scope, vPath, f.name, false, lineNo, line.trim().take(160), f.length())
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    walk(rootFile, 0)
    hits
}

/** 分析当前目录各子项的磁盘空间占用排行（自动跳过符号链接以防循环遍历）。 */
suspend fun UnifiedFileRepository.analyzeDiskUsage(scope: FileScope, path: String): List<DiskUsageEntry> = withContext(Dispatchers.IO) {
    val norm = normalizeVfsPath(path)
    if (isSafPath(scope, norm)) {
        val (tree, treeUri, rootDocId) = parseSafRef(norm)
        val topChildren = LocalFsHelper.listSafChildren(app, treeUri, rootDocId, "saf://${tree.id}")
        return@withContext topChildren.map { child ->
            if (!child.isDirectory) {
                DiskUsageEntry(child.name, child.path, false, child.size.coerceAtLeast(0L), 1)
            } else {
                var bytes = 0L
                var count = 0
                val visited = HashSet<String>()
                fun walkSafSize(docId: String, depth: Int) {
                    if (depth > 16 || !visited.add(docId)) return
                    val items = runCatching {
                        LocalFsHelper.listSafChildren(app, treeUri, docId, "saf://${tree.id}")
                    }.getOrDefault(emptyList())
                    for (item in items) {
                        if (item.isDirectory) {
                            walkSafSize(Uri.decode(item.path.removePrefix("saf://${tree.id}/")), depth + 1)
                        } else {
                            bytes += item.size.coerceAtLeast(0L)
                            count++
                        }
                    }
                }
                walkSafSize(Uri.decode(child.path.removePrefix("saf://${tree.id}/")), 0)
                DiskUsageEntry(child.name, child.path, true, bytes, count)
            }
        }.sortedByDescending { it.bytes }
    }
    val phys = physicalPathFor(scope, norm)
    if (usesRootBackend(scope) || !File(phys).canRead()) {
        return@withContext rootDaemon.analyzeDiskUsage(phys, norm)
    }
    val dir = File(phys)
    dir.listFiles().orEmpty().map { child ->
        var bytes = 0L
        var count = 0
        val (childLink, _) = LocalFsHelper.lstatIdentity(child)
        if (!childLink && child.isDirectory) {
            val visitedInodes = HashSet<Pair<Long, Long>>()
            val visitedPaths = HashSet<String>()
            fun walkSize(d: File, depth: Int) {
                if (depth > 32) return
                val (dLink, dInode) = LocalFsHelper.lstatIdentity(d)
                if (dLink) return
                if (dInode != null && !visitedInodes.add(dInode)) return
                if (dInode == null) {
                    val canon = runCatching { d.canonicalPath }.getOrDefault(d.absolutePath)
                    if (!visitedPaths.add(canon)) return
                }
                for (f in d.listFiles().orEmpty()) {
                    val (fLink, _) = LocalFsHelper.lstatIdentity(f)
                    if (fLink) continue
                    if (f.isDirectory) walkSize(f, depth + 1)
                    else if (f.isFile) { bytes += f.length(); count++ }
                }
            }
            walkSize(child, 0)
        } else if (!childLink && child.isFile) {
            bytes = child.length(); count = 1
        }
        val vPath = if (norm == "/") "/${child.name}" else "$norm/${child.name}"
        DiskUsageEntry(child.name, vPath, !childLink && child.isDirectory, bytes, count)
    }.sortedByDescending { it.bytes }
}

private data class SafWalkItem(
    val relPath: String,
    val docId: String,
    val size: Long,
    val lastModifiedMs: Long,
)

/**
 * 将已挂载的外部 SAF 目录增量拉取同步到 Linux 工作区（`~/workspace/mounts/<目录名>`），
 * 使 AI Agent（Codex / Claude / Antigravity）与 Linux 终端可直接读写、运行脚本与执行 Git；
 * 未改动文件按大小+整秒修改时间自动跳过，永不删除外部源目录文件。
 */
suspend fun UnifiedFileRepository.syncSafTreeToWorkspace(treeId: String): SafSyncSummary = withContext(Dispatchers.IO) {
    val (tree, treeUri, rootDocId) = parseSafRef("saf://$treeId")
    val mirrorPath = resolveSafMirrorPath(tree, mountedSafTrees.value, settings.state.value.defaultCwd)
    mkdir(FileScope.LINUX_WORKSPACE, mirrorPath)

    val safFiles = mutableListOf<SafWalkItem>()
    val safDirs = mutableListOf<String>()
    val visited = HashSet<String>()
    fun walkSaf(parentDocId: String, relPrefix: String, depth: Int) {
        if (depth > 48 || !visited.add(parentDocId)) return
        val children = LocalFsHelper.listSafChildren(app, treeUri, parentDocId, "saf://${tree.id}")
        for (node in children) {
            val safe = ExternalStorageBridge.sanitizeFilename(node.name)
            val rel = if (relPrefix.isEmpty()) safe else "$relPrefix/$safe"
            val childDocId = Uri.decode(node.path.removePrefix("saf://${tree.id}/"))
            if (node.isDirectory) {
                safDirs += rel
                walkSaf(childDocId, rel, depth + 1)
            } else {
                safFiles += SafWalkItem(rel, childDocId, node.size, node.lastModifiedMs)
            }
        }
    }
    walkSaf(rootDocId, "", 0)

    var copied = 0
    var skipped = 0
    var totalBytes = 0L
    runTrackedTransfer(
        title = "同步「${tree.displayName}」到工作区",
        totalItems = safFiles.size.coerceAtLeast(1),
    ) { cancelled, report ->
        for (relDir in safDirs) {
            if (cancelled.get()) throw InterruptedException("已取消同步")
            mkdir(FileScope.LINUX_WORKSPACE, normalizeVfsPath("$mirrorPath/$relDir"))
        }
        for ((idx, item) in safFiles.withIndex()) {
            if (cancelled.get()) throw InterruptedException("已取消同步")
            val dstVPath = normalizeVfsPath("$mirrorPath/${item.relPath}")
            val dstPhys = File(physicalPathFor(FileScope.LINUX_WORKSPACE, dstVPath))
            if (dstPhys.isFile && shouldSkipSyncFile(item.size, item.lastModifiedMs, dstPhys.length(), dstPhys.lastModified())) {
                skipped++
                report(item.relPath, idx + 1, totalBytes)
                continue
            }
            val parentVPath = dstVPath.substringBeforeLast('/').ifEmpty { mirrorPath }
            mkdir(FileScope.LINUX_WORKSPACE, parentVPath)
            val tmp = rootDaemon.newStageFile("saf-pull-")
            try {
                val baseBytes = totalBytes
                LocalFsHelper.openSafInput(app, treeUri, item.docId).use { input ->
                    tmp.outputStream().use { out ->
                        ExternalStorageBridge.copyStream(input, out, cancelled) { b ->
                            report(item.relPath, idx, baseBytes + b)
                        }
                    }
                }
                val fileLen = tmp.length()
                writeLocalFileTo(FileRef(FileScope.LINUX_WORKSPACE, dstVPath), tmp)
                if (item.lastModifiedMs > 0L) {
                    runCatching { dstPhys.setLastModified(item.lastModifiedMs) }
                }
                totalBytes += fileLen
                copied++
            } finally {
                tmp.delete()
            }
            report(item.relPath, idx + 1, totalBytes)
        }
    }
    val updated = updateSafTreeMetadata(tree.id, mirrorPath, System.currentTimeMillis())
        ?: tree.copy(workspaceMirrorPath = mirrorPath, lastSyncedAtMs = System.currentTimeMillis())
    SafSyncSummary(updated, mirrorPath, copied, skipped, totalBytes)
}

/**
 * 将 Linux 工作区镜像目录中的新增/修改文件增量写回已挂载的外部 SAF 目录（非破坏性，不删除外部原有其他文件）。
 * 配合 [syncSafTreeToWorkspace] 形成「手机目录 ↔ Linux/AI 工作区」完整读写闭环。
 */
suspend fun UnifiedFileRepository.pushWorkspaceToSafTree(treeId: String): SafSyncSummary = withContext(Dispatchers.IO) {
    val (tree, treeUri, rootDocId) = parseSafRef("saf://$treeId")
    val mirrorPath = tree.workspaceMirrorPath?.takeIf { it.isNotBlank() }
        ?: resolveSafMirrorPath(tree, mountedSafTrees.value, settings.state.value.defaultCwd)
    val mirrorRef = FileRef(FileScope.LINUX_WORKSPACE, mirrorPath)
    check(stat(mirrorRef).isDirectory) { "工作区尚未存在镜像目录，请先执行「同步到工作区」" }

    val localFiles = mutableListOf<Pair<String, FileNode>>()
    suspend fun walkLocal(dir: FileRef, relPrefix: String, depth: Int) {
        if (depth > 48) return
        for (child in list(dir.scope, dir.path, includeHidden = true)) {
            if (child.isSymlink || child.isSpecialFile || child.name.contains(".solbraid.")) continue
            val rel = if (relPrefix.isEmpty()) child.name else "$relPrefix/${child.name}"
            if (child.isDirectory) walkLocal(child.ref, rel, depth + 1)
            else localFiles += rel to child
        }
    }
    walkLocal(mirrorRef, "", 0)

    val dirChildrenCache = HashMap<String, MutableMap<String, FileNode>>()
    fun childrenOf(parentDocId: String): MutableMap<String, FileNode> {
        return dirChildrenCache.getOrPut(parentDocId) {
            LocalFsHelper.listSafChildren(app, treeUri, parentDocId, "saf://${tree.id}")
                .associateByTo(LinkedHashMap()) { it.name }
        }
    }

    var copied = 0
    var skipped = 0
    var totalBytes = 0L
    runTrackedTransfer(
        title = "写回改动到「${tree.displayName}」",
        totalItems = localFiles.size.coerceAtLeast(1),
    ) { cancelled, report ->
        for ((idx, pair) in localFiles.withIndex()) {
            if (cancelled.get()) throw InterruptedException("已取消写回")
            val (relPath, source) = pair
            val segments = splitValidatedRelativePath(relPath)
            var curDocId = rootDocId
            for (seg in segments.dropLast(1)) {
                val map = childrenOf(curDocId)
                val existingDir = map[seg]
                curDocId = when {
                    existingDir != null && existingDir.isDirectory ->
                        Uri.decode(existingDir.path.removePrefix("saf://${tree.id}/"))
                    existingDir != null ->
                        throw IllegalStateException("路径冲突：「$seg」在外部目录中已是普通文件")
                    else -> {
                        val createdId = LocalFsHelper.createSafDocument(
                            app, treeUri, curDocId, DocumentsContract.Document.MIME_TYPE_DIR, seg,
                        )
                        map[seg] = FileNode(
                            scope = FileScope.ANDROID_STORAGE,
                            path = "saf://${tree.id}/${Uri.encode(createdId)}",
                            name = seg,
                            isDirectory = true,
                        )
                        createdId
                    }
                }
            }
            val leafName = segments.last()
            val leafMap = childrenOf(curDocId)
            val existingLeaf = leafMap[leafName]
            if (existingLeaf != null && existingLeaf.isDirectory) {
                throw IllegalStateException("路径冲突：「$relPath」在外部目录中已是文件夹")
            }
            val localSize = source.size
            val localMtime = source.lastModifiedMs
            if (existingLeaf != null && shouldSkipSyncFile(localSize, localMtime, existingLeaf.size, existingLeaf.lastModifiedMs)) {
                skipped++
                report(relPath, idx + 1, totalBytes)
                continue
            }
            val targetDocId = if (existingLeaf != null) {
                Uri.decode(existingLeaf.path.removePrefix("saf://${tree.id}/"))
            } else {
                LocalFsHelper.createSafDocument(
                    app, treeUri, curDocId, TextCodec.guessMimeType(leafName), leafName,
                )
            }
            val target = FileRef(FileScope.ANDROID_STORAGE, "saf://${tree.id}/${Uri.encode(targetDocId)}")
            val staged = stageReadableFile(source.ref)
            if (cancelled.get()) throw InterruptedException("已取消写回")
            writeLocalFileTo(target, staged)
            val nowMs = System.currentTimeMillis()
            leafMap[leafName] = FileNode(
                scope = FileScope.ANDROID_STORAGE,
                path = "saf://${tree.id}/${Uri.encode(targetDocId)}",
                name = leafName,
                isDirectory = false,
                size = localSize,
                lastModifiedMs = nowMs,
            )
            totalBytes += localSize
            copied++
            report(relPath, idx + 1, totalBytes)
        }
    }
    val updated = updateSafTreeMetadata(tree.id, mirrorPath, System.currentTimeMillis())
        ?: tree.copy(workspaceMirrorPath = mirrorPath, lastSyncedAtMs = System.currentTimeMillis())
    SafSyncSummary(updated, mirrorPath, copied, skipped, totalBytes)
}
