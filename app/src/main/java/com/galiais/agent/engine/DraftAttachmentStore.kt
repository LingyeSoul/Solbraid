package com.galiais.agent.engine

import androidx.compose.runtime.Immutable

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

@Immutable
data class PendingClaudeDocument(val name: String, val mimeType: String, val data: String, val isPdf: Boolean)

data class DraftAttachments(
    val images: List<ImageAttachment> = emptyList(),
    val document: PendingClaudeDocument? = null,
)

@Immutable
data class DraftAttachmentSnapshot(val revision: Long, val attachments: DraftAttachments)

/** Disk payloads contain no route names; the ledger survives screen/store recreation. */
class DraftAttachmentStore(private val baseDir: File) {
    private val ledgerKey = baseDir.canonicalPath

    private fun ledger(route: String): RouteDraftLedger = ledgers.getOrPut(ledgerKey to route) { RouteDraftLedger() }

    fun revisions(route: String): StateFlow<Long> = synchronized(lock) { ledger(route).revision.asStateFlow() }

    /** 仅在内存账本已命中且持久化策略一致时无磁盘 IO 同步返回，避免重进会话首帧后二次重组。 */
    fun peekCached(route: String, persistenceEnabled: Boolean): DraftAttachmentSnapshot? = synchronized(lock) {
        val state = ledgers[ledgerKey to route] ?: return@synchronized null
        val cached = state.editable ?: return@synchronized null
        if (state.persist != persistenceEnabled) return@synchronized null
        DraftAttachmentSnapshot(state.revision.value, cached)
    }

    fun snapshot(route: String): DraftAttachmentSnapshot = synchronized(lock) {
        val state = ledger(route)
        DraftAttachmentSnapshot(state.revision.value, editable(route, state))
    }

    private fun editable(route: String, state: RouteDraftLedger): DraftAttachments =
        state.editable ?: (if (!state.retired) recoverPending(route, state) else DraftAttachments())
            .also { state.editable = it }

    /** Explicit disk reads remain bounded, including across store instances. */
    fun load(route: String): DraftAttachments = synchronized(lock) {
        val state = ledger(route)
        if (!state.persist || state.retired) editable(route, state) else recoverPending(route, state)
    }

    fun setPersistenceEnabled(route: String, enabled: Boolean): DraftAttachmentSnapshot = synchronized(lock) {
        val state = ledger(route)
        if (state.persist != enabled) {
            if (enabled && !state.retired) writeDraft(route, editable(route, state))
            state.persist = enabled
            if (!enabled) {
                val manifest = File(directory(route), "manifest.json")
                val protected = manifest.isFile && JSONObject(readBytesBounded(manifest, MAX_MANIFEST_BYTES)
                    .toString(Charsets.UTF_8)).optBoolean("recoveryOnly")
                if (!protected) clearEditable(directory(route))
                if (state.editable == null) state.editable = recoverPending(route, state)
            } else state.protectedDraft = DraftAttachments()
            state.revision.value = revisionCounter.incrementAndGet()
        }
        snapshot(route)
    }

    /** A delayed write from an old screen cannot replace a newer editable revision. */
    fun save(
        route: String,
        images: List<ImageAttachment>,
        document: PendingClaudeDocument?,
        expectedRevision: Long? = null,
    ): DraftAttachmentSnapshot = synchronized(lock) {
        val state = ledger(route)
        if (state.retired || (expectedRevision != null && expectedRevision != state.revision.value)) return@synchronized snapshot(route)
        val draft = DraftAttachments(images.toList(), document)
        validateDraft(draft)
        commit(route, state, draft)
    }

    fun beginSend(
        route: String,
        operationId: String,
        images: List<ImageAttachment>,
        document: PendingClaudeDocument?,
        clientMessageId: String = operationId,
    ): DraftAttachmentSnapshot = synchronized(lock) {
        val state = ledger(route)
        check(!state.retired && operationId !in state.inFlight) { "附件发送操作已失效" }
        val current = editable(route, state)
        val sentIds = images.mapTo(hashSetOf()) { it.id }
        val remaining = DraftAttachments(current.images.filterNot { it.id in sentIds }, current.document.takeUnless { it == document })
        if (images.isNotEmpty() || document != null) {
            writeDraft(route, DraftAttachments(images, document), pendingDirectory(route, operationId), operationId, clientMessageId)
        }
        val saved = commit(route, state, remaining)
        state.inFlight[operationId] = saved.revision
        saved
    }

    /** Completion owns only its operation. New editable attachments win during recovery. */
    fun completeSend(
        route: String,
        operationId: String,
        failedImages: List<ImageAttachment> = emptyList(),
        failedDoc: PendingClaudeDocument? = null,
    ): DraftAttachmentSnapshot = synchronized(lock) {
        val state = ledger(route)
        if (operationId !in state.inFlight) return@synchronized snapshot(route)
        val result = if (failedImages.isNotEmpty() || failedDoc != null) {
            val failed = DraftAttachments(failedImages, failedDoc)
            val merged = mergeDrafts(editable(route, state), failed)
            if (!state.persist) state.protectedDraft = mergeDrafts(state.protectedDraft, failed)
            commit(route, state, merged)
        } else {
            // Acknowledgement only releases this operation.
            snapshot(route)
        }
        val restored = result.attachments
        if (failedImages.all { old -> restored.images.any { it.id == old.id } } &&
            (failedDoc == null || failedDoc == restored.document)) {
            deletePending(route, operationId)
        }
        state.inFlight.remove(operationId)
        result
    }

    fun confirmHistory(route: String, clientMessageId: String) = synchronized(lock) {
        val state = ledgers[ledgerKey to route]
        for (dir in File(directory(route), "inflight").listFiles().orEmpty()) {
            val manifest = File(dir, "manifest.json")
            if (!manifest.isFile) continue
            val entry = JSONObject(readBytesBounded(manifest, MAX_MANIFEST_BYTES).toString(Charsets.UTF_8))
            if (entry.optString("clientMessageId") != clientMessageId) continue
            val op = entry.getString("operationId")
            deletePending(route, op)
            state?.inFlight?.remove(op)
        }
    }

    /** Transfer ownership before navigation; retire the old route against delayed screen writes. */
    fun migrateRoute(fromRoute: String, toRoute: String): DraftAttachmentSnapshot = synchronized(lock) {
        if (fromRoute == toRoute) return@synchronized snapshot(toRoute)
        val from = ledger(fromRoute)
        val to = ledger(toRoute)
        if (from.retired) return@synchronized snapshot(toRoute)
        check(!to.retired) { "目标附件草稿已迁移" }
        val migrated = commit(toRoute, to, mergeDrafts(editable(toRoute, to), editable(fromRoute, from)))
        val pending = File(directory(fromRoute), "inflight")
        for (record in pending.listFiles().orEmpty()) {
            val destination = File(File(directory(toRoute), "inflight"), record.name)
            destination.parentFile!!.mkdirs()
            check(record.renameTo(destination)) { "无法迁移待发附件" }
        }
        to.inFlight.putAll(from.inFlight)
        from.inFlight.clear()
        directory(fromRoute).deleteRecursively()
        from.retired = true
        from.editable = DraftAttachments()
        from.revision.value = revisionCounter.incrementAndGet()
        migrated
    }

    fun clear(route: String, expectedRevision: Long? = null): DraftAttachmentSnapshot = synchronized(lock) {
        val state = ledger(route)
        if (expectedRevision != null && expectedRevision != state.revision.value) return@synchronized snapshot(route)
        commit(route, state, DraftAttachments())
    }

    private fun mergeDrafts(newer: DraftAttachments, older: DraftAttachments) = DraftAttachments(
        (newer.images + older.images).distinctBy { it.id }.take(MAX_IMAGES), newer.document ?: older.document,
    )

    private fun commit(route: String, state: RouteDraftLedger, draft: DraftAttachments): DraftAttachmentSnapshot {
        if (!state.retired) {
            if (state.persist) writeDraft(route, draft)
            else if (state.protectedDraft != DraftAttachments()) {
                val protected = state.protectedDraft
                val keep = DraftAttachments(draft.images.filter { img -> protected.images.any { it.id == img.id } },
                    draft.document?.takeIf { it == protected.document })
                writeDraft(route, keep, recoveryOnly = true)
                state.protectedDraft = keep
            }
        }
        state.editable = draft
        state.revision.value = revisionCounter.incrementAndGet()
        return DraftAttachmentSnapshot(state.revision.value, draft)
    }

    private fun pendingDirectory(route: String, operationId: String) =
        File(File(directory(route), "inflight"), sha256(operationId.toByteArray()))

    private fun deletePending(route: String, operationId: String) {
        val record = pendingDirectory(route, operationId)
        if (!record.isDirectory) return
        check(record.deleteRecursively()) { "无法清理待发附件" }
        record.parentFile?.delete()
        directory(route).delete()
    }

    private fun clearEditable(dir: File) {
        val manifest = File(dir, "manifest.json")
        if (manifest.exists()) check(manifest.delete())
        dir.listFiles()?.filter { it.isFile }?.forEach { check(it.delete()) }
        dir.delete()
    }

    private fun recoverPending(route: String, state: RouteDraftLedger): DraftAttachments {
        var current = readDraft(directory(route))
        for (record in File(directory(route), "inflight").listFiles().orEmpty()) {
            val file = File(record, "manifest.json")
            if (!file.isFile) continue
            val manifest = JSONObject(readBytesBounded(file, MAX_MANIFEST_BYTES).toString(Charsets.UTF_8))
            val op = manifest.getString("operationId")
            if (op in state.inFlight) continue
            val pending = readDraft(record)
            check(pending.images.size == manifest.getJSONArray("images").length() &&
                (!manifest.has("document") || pending.document != null)) { "待发附件损坏，请检查附件存储" }
            val merged = mergeDrafts(current, pending)
            if (merged != current) {
                writeDraft(route, merged, recoveryOnly = !state.persist)
                current = merged
            }
            if (pending.images.all { old -> merged.images.any { it.id == old.id } } &&
                (pending.document == null || pending.document == merged.document)) deletePending(route, op)
        }
        if (!state.persist) state.protectedDraft = current
        return current
    }

    private fun readDraft(directory: File): DraftAttachments {
        val manifest = runCatching {
            JSONObject(readBytesBounded(File(directory, "manifest.json"), MAX_MANIFEST_BYTES).toString(Charsets.UTF_8))
        }.getOrNull() ?: return DraftAttachments()
        if (manifest.optInt("version") != 1) return DraftAttachments()
        val entries = manifest.optJSONArray("images") ?: JSONArray()
        if (entries.length() > MAX_IMAGES) return DraftAttachments()
        var remainingBytes = MAX_ROUTE_BYTES
        fun payload(entry: JSONObject, limit: Int): ByteArray {
            val bytes = readPayload(directory, entry, minOf(limit, remainingBytes))
            remainingBytes -= bytes.size
            return bytes
        }
        val images = (0 until entries.length()).mapNotNull { index ->
            runCatching {
                val entry = entries.getJSONObject(index)
                val bytes = payload(entry, MAX_IMAGE_BYTES)
                // The existing disk format is binary. Bound its Base64 representation as well.
                require(encodedSize(bytes.size) <= MAX_IMAGE_BYTES)
                ImageAttachment(
                    id = entry.getString("id"), name = entry.getString("name"),
                    mimeType = entry.getString("mimeType"), base64 = Base64.getEncoder().encodeToString(bytes),
                    bytes = entry.getInt("bytes"),
                )
            }.getOrNull()
        }.distinctBy { it.id }
        val document = manifest.optJSONObject("document")?.let { entry ->
            runCatching {
                val isPdf = entry.getBoolean("isPdf")
                val bytes = payload(entry, if (isPdf) MAX_PDF_BYTES else MAX_TEXT_BYTES)
                if (isPdf) require(encodedSize(bytes.size) <= MAX_PDF_BYTES)
                PendingClaudeDocument(
                    name = entry.getString("name"), mimeType = entry.getString("mimeType"), isPdf = isPdf,
                    data = if (isPdf) Base64.getEncoder().encodeToString(bytes) else bytes.toString(Charsets.UTF_8),
                )
            }.getOrNull()
        }
        return DraftAttachments(images, document)
    }

    private fun validateDraft(draft: DraftAttachments) {
        require(draft.images.size <= MAX_IMAGES) { "单条消息最多附带 $MAX_IMAGES 张图片" }
        var size = 0L
        draft.images.forEach {
            require(it.base64.length <= MAX_IMAGE_BYTES) { "图片草稿过大" }
            size += it.base64.length
        }
        draft.document?.let {
            val limit = if (it.isPdf) MAX_PDF_BYTES else MAX_TEXT_BYTES
            require(it.data.length <= limit) { "文档草稿过大" }
            val bytes = if (it.isPdf) it.data.length else it.data.toByteArray(Charsets.UTF_8).size
            require(bytes <= limit) { "文档草稿过大" }
            size += bytes
        }
        require(size <= MAX_ROUTE_BYTES) { "附件草稿总大小超限" }
    }

    private fun writeDraft(route: String, draft: DraftAttachments, directory: File = directory(route), operationId: String? = null, clientMessageId: String? = null, recoveryOnly: Boolean = false) {
        validateDraft(draft)
        if (draft.images.isEmpty() && draft.document == null) {
            clearEditable(directory)
            return
        }
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建附件草稿目录")
        val written = mutableListOf<File>()
        try {
            fun writePayload(bytes: ByteArray, extension: String): JSONObject {
                val file = File(directory, "${UUID.randomUUID()}.$extension")
                atomicWrite(file, bytes)
                written += file
                return JSONObject().put("fileName", file.name).put("sha256", sha256(bytes))
            }
            val manifest = JSONObject().put("version", 1).put("engineId", route.substringBefore('/'))
                .put("recoveryOnly", recoveryOnly).put("operationId", operationId).put("clientMessageId", clientMessageId).put("images", JSONArray().apply {
                draft.images.forEach { image ->
                    put(writePayload(Base64.getMimeDecoder().decode(image.base64), "image")
                        .put("id", image.id).put("name", image.name).put("mimeType", image.mimeType).put("bytes", image.bytes))
                }
            })
            draft.document?.let { doc ->
                val bytes = if (doc.isPdf) Base64.getMimeDecoder().decode(doc.data) else doc.data.toByteArray(Charsets.UTF_8)
                manifest.put("document", writePayload(bytes, if (doc.isPdf) "pdf" else "txt")
                    .put("name", doc.name).put("mimeType", doc.mimeType).put("isPdf", doc.isPdf))
            }
            // New filenames keep the previous manifest valid until this final atomic rename.
            val manifestText = manifest.toString()
            require(manifestText.length <= MAX_MANIFEST_BYTES) { "附件草稿索引过大" }
            val manifestBytes = manifestText.toByteArray(Charsets.UTF_8)
            require(manifestBytes.size <= MAX_MANIFEST_BYTES) { "附件草稿索引过大" }
            atomicWrite(File(directory, "manifest.json"), manifestBytes)
        } catch (error: Exception) {
            written.forEach { it.delete() }
            throw error
        }
        val retained = written.mapTo(hashSetOf("manifest.json")) { it.name }
        directory.listFiles()?.filter { it.isFile && it.name !in retained }?.forEach { it.delete() }
    }

    fun purgeEngine(engineId: String, knownRoutes: Collection<String> = emptyList()) = synchronized(lock) {
        val keys = ledgers.keys.filter { it.first == ledgerKey && it.second.substringBefore('/') == engineId }
        (knownRoutes + keys.map { it.second }).forEach { check(directory(it).deleteRecursively()) }
        keys.forEach { ledgers.remove(it) }
        for (dir in baseDir.listFiles().orEmpty()) {
            val manifests = sequenceOf(File(dir, "manifest.json")) +
                File(dir, "inflight").listFiles().orEmpty().asSequence().map { File(it, "manifest.json") }
            if (manifests.any { it.isFile && JSONObject(it.readText()).optString("engineId") == engineId }) {
                check(dir.deleteRecursively())
            }
        }
    }

    private fun directory(route: String): File = File(baseDir, sha256(route.toByteArray(Charsets.UTF_8)))

    private fun readPayload(directory: File, entry: JSONObject, maxBytes: Int): ByteArray {
        val name = entry.getString("fileName")
        require(name.matches(Regex("[a-zA-Z0-9_-]+\\.(image|pdf|txt)")))
        val file = File(directory, name)
        require(file.canonicalFile.parentFile == directory.canonicalFile && file.isFile)
        val bytes = readBytesBounded(file, maxBytes)
        require(sha256(bytes) == entry.getString("sha256"))
        return bytes
    }

    private fun atomicWrite(file: File, bytes: ByteArray) {
        val temporary = File(file.parentFile, "${file.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            if (!temporary.renameTo(file)) throw IOException("无法保存附件草稿")
        } finally {
            temporary.delete()
        }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /** Check before allocating, and abort if a file grows past the ceiling during the read. */
    private fun readBytesBounded(file: File, maxBytes: Int): ByteArray {
        require(file.isFile && file.length() <= maxBytes.toLong()) { "附件草稿文件过大" }
        return file.inputStream().use { input ->
            val output = ByteArrayOutputStream(minOf(file.length().toInt(), 8192))
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val count = input.read(buffer, 0, minOf(buffer.size, maxBytes - total + 1))
                if (count < 0) break
                require(count <= maxBytes - total) { "附件草稿文件过大" }
                output.write(buffer, 0, count)
                total += count
            }
            output.toByteArray()
        }
    }

    private class RouteDraftLedger {
        val revision = MutableStateFlow(revisionCounter.incrementAndGet())
        var editable: DraftAttachments? = null
        var protectedDraft = DraftAttachments()
        val inFlight = mutableMapOf<String, Long>()
        var persist = true
        var retired = false
    }

    companion object {
        internal fun forApp(context: android.content.Context): DraftAttachmentStore = synchronized(lock) {
            val target = File(context.filesDir, "draft_attachments")
            val legacy = File(context.cacheDir, "draft_attachments")
            if (legacy.isDirectory && !target.exists()) check(legacy.renameTo(target)) { "无法迁移附件草稿" }
            DraftAttachmentStore(target)
        }

        private const val MAX_MANIFEST_BYTES = 256 * 1024
        const val MAX_IMAGES = 9
        private const val MAX_IMAGE_BYTES = 4_500_000
        private const val MAX_PDF_BYTES = 7_000_000
        private const val MAX_TEXT_BYTES = 512 * 1024
        private const val MAX_ROUTE_BYTES = 16 * 1024 * 1024
        private fun encodedSize(bytes: Int): Long = ((bytes.toLong() + 2) / 3) * 4
        private val revisionCounter = AtomicLong()
        private val lock = Any()
        private val ledgers = mutableMapOf<Pair<String, String>, RouteDraftLedger>()
    }
}
