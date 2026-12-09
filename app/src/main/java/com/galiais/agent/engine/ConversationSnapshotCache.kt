package com.galiais.agent.engine

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/**
 * 超长会话秒开快照与分块落库引擎（融合 Claude `snapshot_headers/snapshot_messages` 指纹差量
 * 与 ChatGPT `DBMessageChunk` 定长分块 BLOB 思想）：
 * - 按稳定 64-bit FNV-1a 指纹校验，内容未变化时零磁盘写入；
 * - 将尾窗快照切分为定长 256 KB 分块文件顺序读写，彻底规避单条超大消息/工具日志阻塞主线程或触发缓冲区膨胀；
 * - 切入大历史会话时 <10ms 首帧预水合，后台异步无感同步权威时间线，实现零白屏秒开。
 */
internal data class ConversationSnapshot(
    val fingerprint: Long,
    val completeBlocks: Int,
    val updatedAtMs: Long,
    val model: String?,
    val items: List<TimelineItem>,
    val turnDurations: Map<String, Long> = emptyMap(),
    val historyCursor: String? = null,
)

internal class ConversationSnapshotCache(
    private val rootDir: File,
    private val chunkSizeBytes: Int = DEFAULT_CHUNK_BYTES,
    private val maxItemsPerSnapshot: Int = DEFAULT_MAX_ITEMS,
    private val maxCachedConversations: Int = DEFAULT_MAX_CONVERSATIONS,
) {
    private val savedFingerprints = ConcurrentHashMap<String, Long>()

    private fun fnv1a64(bytes: ByteArray, initialHash: Long = -0x340d631b7bdddcdbL): Long {
        var h = initialHash
        for (b in bytes) {
            h = h xor (b.toLong() and 0xffL)
            h *= 0x100000001b3L
        }
        return h
    }

    fun computeFingerprint(items: List<TimelineItem>, model: String? = null): Long {
        var h = -0x340d631b7bdddcdbL // FNV-1a 64-bit offset basis
        fun mix(v: Long) {
            h = h xor v
            h *= 0x100000001b3L
        }
        fun mixStr(s: String?) {
            if (s == null) {
                mix(-1L)
                return
            }
            mix(s.length.toLong())
            for (i in 0 until s.length) {
                mix(s[i].code.toLong())
            }
        }
        mixStr(model)
        val slice = alignSnapshotSlice(items, maxItemsPerSnapshot)
        mix(slice.size.toLong())
        for (item in slice) {
            mixStr(item.id)
            when (item) {
                is TimelineItem.UserMessage -> {
                    mix(1L); mixStr(item.text); mix(item.imageCount.toLong()); mixStr(item.turnId)
                }
                is TimelineItem.AgentMessage -> {
                    mix(2L); mixStr(item.text); mix(if (item.streaming) 1L else 0L); mixStr(item.phase)
                }
                is TimelineItem.Reasoning -> {
                    mix(3L); mixStr(item.summaryText); mix(if (item.streaming) 1L else 0L)
                }
                is TimelineItem.Plan -> {
                    mix(4L); mixStr(item.title); mixStr(item.text); mix(item.status.ordinal.toLong())
                }
                is TimelineItem.CommandRun -> {
                    mix(5L); mixStr(item.command); mixStr(item.output); mix(item.status.ordinal.toLong()); mix((item.exitCode ?: -999).toLong())
                }
                is TimelineItem.FileEdit -> {
                    mix(6L); mix(item.changes.size.toLong()); mix(item.status.ordinal.toLong())
                    item.changes.forEach { d -> mixStr(d.path); mixStr(d.kind); mixStr(d.diff) }
                }
                is TimelineItem.ToolCall -> {
                    mix(7L); mixStr(item.name); mixStr(item.input); mixStr(item.result); mix(item.status.ordinal.toLong())
                }
                is TimelineItem.Delegation -> {
                    mix(8L); mixStr(item.task); mixStr(item.result); mix(item.status.ordinal.toLong())
                }
                is TimelineItem.InteractionReceipt -> {
                    mix(9L); mixStr(item.kind); mixStr(item.title); mix(item.entries.size.toLong())
                    item.entries.forEach { (k, v) -> mixStr(k); mixStr(v) }
                }
                is TimelineItem.Notice -> {
                    mix(10L); mixStr(item.text); mix(if (item.error) 1L else 0L)
                }
            }
        }
        return h
    }

    /** 保存指纹快照并切分定长分块；按用户提问轮次边界对齐切窗，确保末轮结构与权威加载完全一致，杜绝水合换页闪跳。 */
    fun save(key: ConversationKey, state: ConversationState): Boolean {
        if (state.items.isEmpty() || state.running) return false
        val slice = alignSnapshotSlice(state.items, maxItemsPerSnapshot)
        val sliceUserIds = slice.asSequence().filterIsInstance<TimelineItem.UserMessage>().mapTo(HashSet()) { it.id }
        val filteredDurations = state.turnDurations.filterKeys { it in sliceUserIds }
        val payloadBytes = serializeItems(slice).toString().toByteArray(Charsets.UTF_8)
        val metaJson = JSONObject()
            .put("model", state.model ?: JSONObject.NULL)
            .put("cursor", state.historyCursor ?: JSONObject.NULL)
            .put("durations", JSONObject().apply { filteredDurations.forEach { (k, v) -> put(k, v) } })
            .toString()
        val fp = fnv1a64(payloadBytes, fnv1a64(metaJson.toByteArray(Charsets.UTF_8)))
        if (savedFingerprints[key.route] == fp) return false

        val dir = slotDir(key)
        val headerFile = File(dir, HEADER_FILE)
        if (headerFile.isFile) {
            val diskFp = runCatching { JSONObject(headerFile.readText(Charsets.UTF_8)).optLong("fingerprint", Long.MIN_VALUE) }
                .getOrDefault(Long.MIN_VALUE)
            if (diskFp == fp) {
                savedFingerprints[key.route] = fp
                return false
            }
        }

        val chunkCount = ((payloadBytes.size + chunkSizeBytes - 1) / chunkSizeBytes).coerceAtLeast(1)
        if (!dir.exists()) dir.mkdirs()

        for (idx in 0 until chunkCount) {
            val start = idx * chunkSizeBytes
            val end = (start + chunkSizeBytes).coerceAtMost(payloadBytes.size)
            val tmp = File(dir, "chunk-$idx.tmp")
            val dst = File(dir, "chunk-$idx.bin")
            tmp.outputStream().use { out -> out.write(payloadBytes, start, end - start) }
            if (!tmp.renameTo(dst)) {
                dst.writeBytes(payloadBytes.copyOfRange(start, end))
                tmp.delete()
            }
        }
        // 清理多余旧分块
        var stale = chunkCount
        while (true) {
            val f = File(dir, "chunk-$stale.bin")
            if (!f.exists()) break
            f.delete()
            stale++
        }

        val now = System.currentTimeMillis()
        val durationsObj = JSONObject().apply { filteredDurations.forEach { (k, v) -> put(k, v) } }
        val headerJson = JSONObject()
            .put("version", SCHEMA_VERSION)
            .put("route", key.route)
            .put("fingerprint", fp)
            .put("completeBlocks", slice.size)
            .put("chunkCount", chunkCount)
            .put("updatedAtMs", now)
            .put("model", state.model ?: JSONObject.NULL)
            .put("historyCursor", state.historyCursor ?: JSONObject.NULL)
            .put("turnDurations", durationsObj)
            .toString()
        val tmpHeader = File(dir, "$HEADER_FILE.tmp")
        tmpHeader.writeText(headerJson, Charsets.UTF_8)
        if (!tmpHeader.renameTo(headerFile)) {
            headerFile.writeText(headerJson, Charsets.UTF_8)
            tmpHeader.delete()
        }
        savedFingerprints[key.route] = fp
        pruneOldestSnapshotsIfNeeded()
        return true
    }

    /** 顺序重组定长分块并校验版本，失败或损坏返回 null 以便优雅降级至常规加载。 */
    fun load(key: ConversationKey): ConversationSnapshot? {
        val dir = slotDir(key)
        val headerFile = File(dir, HEADER_FILE)
        if (!headerFile.isFile) return null
        return runCatching {
            val header = JSONObject(headerFile.readText(Charsets.UTF_8))
            if (header.optInt("version", -1) != SCHEMA_VERSION) return null
            if (header.optString("route") != key.route) return null
            val chunkCount = header.optInt("chunkCount", 0)
            if (chunkCount <= 0 || chunkCount > MAX_CHUNKS) return null
            val baos = ByteArrayOutputStream()
            for (idx in 0 until chunkCount) {
                val f = File(dir, "chunk-$idx.bin")
                if (!f.isFile) return null
                baos.write(f.readBytes())
            }
            val arr = JSONArray(baos.toString(Charsets.UTF_8.name()))
            val items = deserializeItems(arr)
            if (items.isEmpty()) return null
            val fp = header.optLong("fingerprint", computeFingerprint(items))
            savedFingerprints[key.route] = fp
            headerFile.setLastModified(System.currentTimeMillis())
            val restoredDurations = buildMap<String, Long> {
                val durObj = header.optJSONObject("turnDurations")
                if (durObj != null) {
                    val keys = durObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = durObj.optLong(k, -1L)
                        if (v >= 0L) put(k, v)
                    }
                }
            }
            ConversationSnapshot(
                fingerprint = fp,
                completeBlocks = header.optInt("completeBlocks", items.size),
                updatedAtMs = header.optLong("updatedAtMs", 0L),
                model = header.optString("model").takeIf { it.isNotBlank() && it != "null" },
                items = items,
                turnDurations = restoredDurations,
                historyCursor = header.optString("historyCursor").takeIf { it.isNotBlank() && it != "null" },
            )
        }.getOrNull()
    }

    fun delete(key: ConversationKey) {
        savedFingerprints.remove(key.route)
        runCatching { slotDir(key).deleteRecursively() }
    }

    /** 彻底清理某个 Agent / 克隆体名下的全部快照缓存（零残留）。 */
    fun purgeEngine(engineId: String) {
        val prefix = "$engineId/"
        savedFingerprints.keys.filter { it.startsWith(prefix) }.forEach { savedFingerprints.remove(it) }
        val dirs = rootDir.listFiles { f -> f.isDirectory } ?: return
        for (d in dirs) {
            val route = runCatching {
                val h = File(d, HEADER_FILE)
                if (h.isFile) JSONObject(h.readText(Charsets.UTF_8)).optString("route", "") else ""
            }.getOrDefault("")
            if (route.startsWith(prefix)) runCatching { d.deleteRecursively() }
        }
    }

    private fun slotDir(key: ConversationKey): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.route.toByteArray(Charsets.UTF_8))
        val hex = buildString(24) {
            for (i in 0 until 12) append("%02x".format(digest[i]))
        }
        return File(rootDir, hex)
    }

    private fun pruneOldestSnapshotsIfNeeded() {
        val dirs = rootDir.listFiles { f -> f.isDirectory } ?: return
        if (dirs.size <= maxCachedConversations) return
        dirs.sortedBy { File(it, HEADER_FILE).lastModified() }
            .take(dirs.size - maxCachedConversations)
            .forEach { runCatching { it.deleteRecursively() } }
    }

    private fun serializeItems(items: List<TimelineItem>): JSONArray {
        val arr = JSONArray()
        for (item in items) {
            val o = JSONObject().put("id", item.id)
            when (item) {
                is TimelineItem.UserMessage -> o
                    .put("t", "user")
                    .put("text", item.text.take(MAX_TEXT_FIELD))
                    .put("imgCount", item.imageCount)
                    .put("turnId", item.turnId ?: JSONObject.NULL)
                    .put("dur", item.durationMs ?: JSONObject.NULL)
                is TimelineItem.AgentMessage -> o
                    .put("t", "agent")
                    .put("text", item.text.take(MAX_TEXT_FIELD))
                    .put("phase", item.phase ?: JSONObject.NULL)
                    .put("delivery", item.delivery ?: JSONObject.NULL)
                is TimelineItem.Reasoning -> o
                    .put("t", "reasoning")
                    .put("text", item.summaryText.take(MAX_TOOL_FIELD))
                    .put("sAt", item.startedAtMs ?: JSONObject.NULL)
                    .put("cAt", item.completedAtMs ?: JSONObject.NULL)
                is TimelineItem.Plan -> o
                    .put("t", "plan")
                    .put("title", item.title)
                    .put("text", item.text.take(MAX_TEXT_FIELD))
                    .put("fp", item.filePath ?: JSONObject.NULL)
                    .put("st", item.status.name)
                    .put("summary", item.summary ?: JSONObject.NULL)
                    .put("at", item.artifactType)
                is TimelineItem.CommandRun -> o
                    .put("t", "cmd")
                    .put("cmd", item.command.take(4096))
                    .put("cwd", item.cwd ?: JSONObject.NULL)
                    .put("out", item.output.take(MAX_TOOL_FIELD))
                    .put("ec", item.exitCode ?: JSONObject.NULL)
                    .put("st", item.status.name)
                    .put("as", item.actionSummary ?: JSONObject.NULL)
                    .put("dur", item.durationMs ?: JSONObject.NULL)
                is TimelineItem.FileEdit -> {
                    val diffs = JSONArray()
                    item.changes.take(32).forEach { d ->
                        diffs.put(JSONObject().put("p", d.path).put("k", d.kind).put("d", d.diff.take(MAX_TOOL_FIELD)))
                    }
                    o.put("t", "edit").put("ch", diffs).put("st", item.status.name)
                }
                is TimelineItem.ToolCall -> o
                    .put("t", "tool")
                    .put("name", item.name)
                    .put("in", item.input.take(MAX_TOOL_FIELD))
                    .put("res", item.result?.take(MAX_TOOL_FIELD) ?: JSONObject.NULL)
                    .put("st", item.status.name)
                    .put("kind", item.kind ?: JSONObject.NULL)
                is TimelineItem.Delegation -> o
                    .put("t", "del")
                    .put("tgt", item.target.id)
                    .put("task", item.task.take(4096))
                    .put("res", item.result?.take(MAX_TOOL_FIELD) ?: JSONObject.NULL)
                    .put("st", item.status.name)
                    .put("desc", item.description ?: JSONObject.NULL)
                    .put("model", item.model ?: JSONObject.NULL)
                    .put("effort", item.effort ?: JSONObject.NULL)
                    .put("dur", item.durationMs ?: JSONObject.NULL)
                is TimelineItem.InteractionReceipt -> {
                    val entries = JSONArray()
                    item.entries.forEach { (k, v) -> entries.put(JSONArray().put(k).put(v)) }
                    o.put("t", "receipt").put("kind", item.kind).put("title", item.title)
                        .put("entries", entries).put("st", item.status.name)
                }
                is TimelineItem.Notice -> o
                    .put("t", "notice")
                    .put("text", item.text.take(4096))
                    .put("err", item.error)
            }
            arr.put(o)
        }
        return arr
    }

    private fun deserializeItems(arr: JSONArray): List<TimelineItem> {
        val out = ArrayList<TimelineItem>(arr.length())
        fun optStr(o: JSONObject, k: String): String? =
            if (o.isNull(k)) null else o.optString(k).takeIf { it.isNotEmpty() }
        fun optLong(o: JSONObject, k: String): Long? =
            if (o.isNull(k) || !o.has(k)) null else o.optLong(k)
        fun optStatus(o: JSONObject, k: String): ItemStatus =
            runCatching { ItemStatus.valueOf(o.optString(k, ItemStatus.COMPLETED.name)) }.getOrDefault(ItemStatus.COMPLETED)

        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: continue
            val item: TimelineItem = when (o.optString("t")) {
                "user" -> TimelineItem.UserMessage(
                    id = id,
                    text = o.optString("text"),
                    imageCount = o.optInt("imgCount", 0),
                    turnId = optStr(o, "turnId"),
                    durationMs = optLong(o, "dur"),
                )
                "agent" -> TimelineItem.AgentMessage(
                    id = id,
                    text = o.optString("text"),
                    streaming = false,
                    phase = optStr(o, "phase"),
                    delivery = optStr(o, "delivery"),
                )
                "reasoning" -> TimelineItem.Reasoning(
                    id = id,
                    text = o.optString("text"),
                    streaming = false,
                    startedAtMs = optLong(o, "sAt"),
                    completedAtMs = optLong(o, "cAt"),
                )
                "plan" -> TimelineItem.Plan(
                    id = id,
                    title = o.optString("title", "执行计划"),
                    text = o.optString("text"),
                    streaming = false,
                    filePath = optStr(o, "fp"),
                    status = optStatus(o, "st"),
                    summary = optStr(o, "summary"),
                    artifactType = o.optString("at", "plan"),
                )
                "cmd" -> TimelineItem.CommandRun(
                    id = id,
                    command = o.optString("cmd"),
                    cwd = optStr(o, "cwd"),
                    output = o.optString("out"),
                    exitCode = if (o.isNull("ec") || !o.has("ec")) null else o.optInt("ec"),
                    status = optStatus(o, "st"),
                    actionSummary = optStr(o, "as"),
                    durationMs = optLong(o, "dur"),
                )
                "edit" -> {
                    val ch = o.optJSONArray("ch") ?: JSONArray()
                    val list = ArrayList<FileDiff>(ch.length())
                    for (j in 0 until ch.length()) {
                        val d = ch.optJSONObject(j) ?: continue
                        list += FileDiff(d.optString("p"), d.optString("k"), d.optString("d"))
                    }
                    TimelineItem.FileEdit(id = id, changes = list, status = optStatus(o, "st"))
                }
                "tool" -> TimelineItem.ToolCall(
                    id = id,
                    name = o.optString("name"),
                    input = o.optString("in"),
                    result = optStr(o, "res"),
                    status = optStatus(o, "st"),
                    kind = optStr(o, "kind"),
                )
                "del" -> TimelineItem.Delegation(
                    id = id,
                    target = EngineKind.of(o.optString("tgt")),
                    task = o.optString("task"),
                    child = null,
                    result = optStr(o, "res"),
                    status = optStatus(o, "st"),
                    description = optStr(o, "desc"),
                    model = optStr(o, "model"),
                    effort = optStr(o, "effort"),
                    durationMs = optLong(o, "dur"),
                )
                "receipt" -> {
                    val raw = o.optJSONArray("entries") ?: JSONArray()
                    val pairs = ArrayList<Pair<String, String>>(raw.length())
                    for (j in 0 until raw.length()) {
                        val p = raw.optJSONArray(j) ?: continue
                        if (p.length() >= 2) pairs += p.optString(0) to p.optString(1)
                    }
                    TimelineItem.InteractionReceipt(
                        id = id,
                        kind = o.optString("kind"),
                        title = o.optString("title"),
                        entries = pairs,
                        status = optStatus(o, "st"),
                    )
                }
                "notice" -> TimelineItem.Notice(id = id, text = o.optString("text"), error = o.optBoolean("err", false))
                else -> continue
            }
            out += item
        }
        return out
    }

    companion object {
        private const val SCHEMA_VERSION = 2
        private const val HEADER_FILE = "header.json"
        private const val DEFAULT_CHUNK_BYTES = 256 * 1024
        private const val MAX_CHUNKS = 64
        private const val DEFAULT_MAX_ITEMS = 512
        private const val MAX_SINGLE_TURN_ITEMS = 640
        private const val DEFAULT_MAX_CONVERSATIONS = 48
        private const val MAX_TEXT_FIELD = 64 * 1024
        private const val MAX_TOOL_FIELD = 16 * 1024

        /**
         * 将快照窗口起点对齐到最近的 `UserMessage` 轮次边界，避免腰斩轮次导致预水合阶段生成临时无头 TurnBlock ID，
         * 在权威历史加载完成时因 key 突变引发整块重建与跳动。
         */
        internal fun alignSnapshotSlice(items: List<TimelineItem>, maxItems: Int = DEFAULT_MAX_ITEMS): List<TimelineItem> {
            if (items.size <= maxItems) return items
            val rawStart = (items.size - maxItems).coerceAtLeast(0)
            if (items[rawStart] is TimelineItem.UserMessage) return items.subList(rawStart, items.size)
            // 优先向后找窗口内第一个完整用户轮次起点，保证总条目严格 <= maxItems 且所有轮次都完整
            for (i in (rawStart + 1) until items.size) {
                if (items[i] is TimelineItem.UserMessage) {
                    return items.subList(i, items.size)
                }
            }
            // 若末轮本身极长（单轮超过 maxItems），在安全上限内向前追溯到该末轮的 UserMessage
            val minBackStart = (items.size - maxOf(maxItems, MAX_SINGLE_TURN_ITEMS)).coerceAtLeast(0)
            for (i in (rawStart - 1) downTo minBackStart) {
                if (items[i] is TimelineItem.UserMessage) {
                    return items.subList(i, items.size)
                }
            }
            return items.subList(rawStart, items.size)
        }
    }
}
