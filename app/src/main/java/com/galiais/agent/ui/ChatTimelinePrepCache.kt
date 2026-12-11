package com.galiais.agent.ui

import android.content.Context
import android.os.Trace
import androidx.core.content.res.ResourcesCompat
import com.galiais.agent.R
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.HISTORY_PAGE_TURNS
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.splitMessageSegments
import com.galiais.agent.engine.MessageSegment
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Node

/** 零成本 Perfetto / Systrace 打点包装（纯 JVM 单测环境无 android.os.Trace 时安全降级）。 */
internal inline fun <T> traceChatEntry(sectionName: String, block: () -> T): T {
    val started = runCatching { Trace.beginSection(sectionName); true }.getOrDefault(false)
    return try {
        block()
    } finally {
        if (started) runCatching { Trace.endSection() }
    }
}

internal data class MigratedChatHandoff(
    val traceChoices: Map<String, Boolean> = emptyMap(),
)

/**
 * 聊天页时间线挂载门控纯函数：
 * - 已挂载过绝不反向卸载；
 * - 路由迁移（Claude 分支替换）或内存中已是完整热会话（`loaded == true` 且首帧 O(1) 命中分组缓存）立即在首帧挂载；
 * - 冷启动/未加载完会话在 260ms 推入转场期间暂缓挂载 `LazyColumn`，让分组、AST、语法高亮与网络拉取在后台并行完成，
 *   待转场落稳（或安全兜底超时）后一次性挂载，彻底消除安装重启后进会话转场期掉帧。
 */
internal fun shouldMountChatTimeline(
    alreadyMounted: Boolean,
    hasReadyTimeline: Boolean,
    wasWarmLoadedOnEntry: Boolean,
    isMigratedRoute: Boolean,
    navTransitionSettled: Boolean,
    transitionFallbackElapsed: Boolean,
): Boolean {
    if (alreadyMounted) return true
    if (!hasReadyTimeline) return false
    if (isMigratedRoute || wasWarmLoadedOnEntry) return true
    return navTransitionSettled || transitionFallbackElapsed
}

internal data class ChatTailLayout(val count: Int, val tailGapPx: Int?, val fits: Boolean) {
    val aligned get() = count > 0 && tailGapPx != null && (fits || kotlin.math.abs(tailGapPx) <= 2)
}

/** The recovery budget starts at first layout, however long mounting/measurement took. */
internal suspend fun awaitChatTail(
    layouts: Flow<ChatTailLayout>,
    position: (Int) -> Unit,
    recover: suspend () -> Unit,
) {
    val first = layouts.first { it.count > 0 }
    if (first.aligned) return
    val aligned = withTimeoutOrNull(1_200L) {
        layouts.first { layout ->
            if (layout.count > 0 && !layout.aligned) position(layout.count - 1)
            layout.aligned
        }
    }
    if (aligned == null) recover()
}

internal fun remapTraceChoicesForMigration(
    traceChoices: Map<String, Boolean>,
    oldToNewUserId: Map<String, String>,
): Map<String, Boolean> {
    if (traceChoices.isEmpty()) return emptyMap()
    if (oldToNewUserId.isEmpty()) return traceChoices
    val out = LinkedHashMap<String, Boolean>(traceChoices.size)
    for ((k, v) in traceChoices) {
        out[oldToNewUserId[k] ?: k] = v
    }
    return out
}

internal data class PreparedTurnSnapshot(
    val sourceItems: List<TimelineItem>,
    val turnDurations: Map<String, Long>,
    val running: Boolean,
    val turnBlocks: List<TurnBlock>,
)

/**
 * 进程级有界会话时间线预热与分组缓存：
 * 1. 脱离单个 ChatScreen 生命周期，热重进同一会话可 O(1) 直接命中不可变 TurnBlock 列表；
 * 2. 点击会话列表项时立即在后台启动分组与尾屏 2 轮 Markdown AST / 语法高亮预热，并与 ChatScreen 共享同一在途任务去重；
 * 3. 同时按条目数与总字符预算控制同步上限，杜绝“少量条目但单条超长回复/大 Diff”绕过后台保护阻塞首帧。
 */
internal object ChatTimelinePrepCache {
    private const val MAX_CONVERSATIONS = 8
    private const val SYNC_MAX_ITEMS = 16
    private const val SYNC_MAX_TEXT_CHARS = 2_400
    private const val PREWARM_TAIL_TURNS = 2
    private const val PREWARM_MAX_CHUNKS = 6
    private const val PREWARM_MAX_TOTAL_CHARS = 28_000
    private const val PREWARM_MAX_CODE_BLOCKS = 6
    private const val PREWARM_MAX_CODE_CHARS = 12_000
    private const val PREWARM_MAX_AST_WALK_NODES = 64
    private val NON_SYNTAX_CODE_LANGS = setOf("diff", "patch", "csv", "tsv", "mermaid", "svg", "html")

    private val prepScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private class Entry(
        val incremental: TurnBlockIncrementalCache = TurnBlockIncrementalCache(),
        @Volatile var latest: PreparedTurnSnapshot? = null,
        var inFlightKey: PrepSignature? = null,
        var inFlightJob: Deferred<List<TurnBlock>>? = null,
        var generation: Long = 0L,
    )

    private data class PrepSignature(
        val items: List<TimelineItem>,
        val turnDurations: Map<String, Long>,
        val running: Boolean,
    ) {
        fun matches(other: PreparedTurnSnapshot): Boolean =
            (other.sourceItems === items || other.sourceItems == items) &&
                other.running == running &&
                (other.turnDurations === turnDurations || other.turnDurations == turnDurations)
    }

    private val lock = Any()
    private val pool = LinkedHashMap<ConversationKey, Entry>(MAX_CONVERSATIONS + 2, 0.75f, true)
    private val migratedHandoffs = LinkedHashMap<ConversationKey, MigratedChatHandoff>(6, 0.75f, true)
    private val coldEnginesWarmed = AtomicBoolean(false)

    /** 进程冷启动首帧后在后台一次性预热 CommonMark 解析器、代码高亮词法表与 JetBrains Mono 字体资源，避免首次进入聊天页主线程冷初始化掉帧。 */
    fun warmColdUiEngines(context: Context) {
        if (!coldEnginesWarmed.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        prepScope.launch {
            runCatching {
                parseMarkdownDoc("**warmup** `code`\n\n```kotlin\nval x = 1\n```", renderMath = true)
            }
            runCatching {
                SyntaxHighlight.highlight("val x = 1\nfun run() = x", "kotlin", CodePalettes.githubDark, cacheResult = false)
            }
            withContext(Dispatchers.IO) {
                runCatching { ResourcesCompat.getFont(appContext, R.font.jetbrains_mono_regular) }
                runCatching { ResourcesCompat.getFont(appContext, R.font.jetbrains_mono_medium) }
            }
        }
    }

    /** 记录 Claude 分支迁移后的零闪烁接管状态（展开轨迹状态 + 首帧立即揭示许可）。 */
    fun recordMigratedHandoff(
        newKey: ConversationKey,
        traceChoices: Map<String, Boolean>,
        oldToNewUserId: Map<String, String> = emptyMap(),
    ) = synchronized(lock) {
        val remapped = remapTraceChoicesForMigration(traceChoices, oldToNewUserId)
        migratedHandoffs[newKey] = MigratedChatHandoff(traceChoices = remapped)
        while (migratedHandoffs.size > 6) {
            val eldest = migratedHandoffs.keys.iterator().next()
            migratedHandoffs.remove(eldest)
        }
    }

    fun consumeMigratedHandoff(key: ConversationKey): MigratedChatHandoff? = synchronized(lock) {
        migratedHandoffs.remove(key)
    }

    private fun entryOf(key: ConversationKey, create: () -> Entry = { Entry() }): Entry = synchronized(lock) {
        pool.getOrPut(key, create).also {
            while (pool.size > MAX_CONVERSATIONS) {
                val eldest = pool.entries.iterator().next()
                if (eldest.key == key) break
                eldest.value.inFlightJob?.cancel()
                pool.remove(eldest.key)
            }
        }
    }

    /** 计算当前可见窗口起始索引（与 ChatScreen 默认 12 轮分窗逻辑一致）。 */
    fun computeFirstVisibleIndex(
        items: List<TimelineItem>,
        visibleTurnLimit: Int = HISTORY_PAGE_TURNS,
        showMessageSearch: Boolean = false,
    ): Int {
        if (items.isEmpty() || showMessageSearch) return 0
        var remaining = visibleTurnLimit
        return items.indexOfLast { it is TimelineItem.UserMessage && --remaining == 0 }.coerceAtLeast(0)
    }

    /** 仅当条目数极少、总文本轻量且不含大 Diff 时允许主线程同步分组；其余一律走后台。 */
    fun shouldComputeSync(slice: List<TimelineItem>): Boolean {
        if (slice.isEmpty()) return true
        if (slice.size > SYNC_MAX_ITEMS) return false
        var chars = 0
        for (item in slice) {
            when (item) {
                is TimelineItem.UserMessage -> chars += item.text.length
                is TimelineItem.AgentMessage -> chars += item.text.length
                is TimelineItem.Reasoning -> chars += item.summaryText.length
                is TimelineItem.Plan -> chars += item.text.length
                is TimelineItem.CommandRun -> chars += item.command.length + minOf(item.output.length, 512)
                is TimelineItem.FileEdit -> {
                    for (c in item.changes) {
                        chars += c.diff.length
                        if (chars > SYNC_MAX_TEXT_CHARS) return false
                    }
                }
                is TimelineItem.ToolCall -> chars += item.input.length + minOf(item.result?.length ?: 0, 512)
                is TimelineItem.Notice -> chars += item.text.length
                else -> chars += 64
            }
            if (chars > SYNC_MAX_TEXT_CHARS) return false
        }
        return true
    }

    /** O(1) 读取已准备好的不可变轮次列表，热重进首帧零阻塞。 */
    fun peek(
        key: ConversationKey,
        slice: List<TimelineItem>,
        turnDurations: Map<String, Long>,
        running: Boolean,
    ): List<TurnBlock>? {
        if (slice.isEmpty()) return emptyList()
        val snap = synchronized(lock) { pool[key]?.latest } ?: return null
        return if (PrepSignature(slice, turnDurations, running).matches(snap)) snap.turnBlocks else null
    }

    /** 若该会话当前已有后台分组任务正在持有增量缓存锁，避免 UI 线程走同步路径产生等锁阻塞。 */
    fun hasActiveInFlight(key: ConversationKey): Boolean = synchronized(lock) {
        pool[key]?.inFlightJob?.isActive == true
    }

    /** 对极轻量会话执行同步分组并写入进程缓存（与异步代次保持互斥一致）。 */
    fun computeSyncAndCache(
        key: ConversationKey,
        slice: List<TimelineItem>,
        turnDurations: Map<String, Long>,
        running: Boolean,
    ): List<TurnBlock> {
        peek(key, slice, turnDurations, running)?.let { return it }
        return traceChatEntry("ChatEntry.groupSync") {
            val entry = entryOf(key)
            val blocks = entry.incremental.group(slice, turnDurations, running)
            synchronized(lock) {
                entry.generation++
                entry.latest = PreparedTurnSnapshot(slice, turnDurations, running, blocks)
            }
            blocks
        }
    }

    /** 后台分组并去重共享同一在途任务；点击列表项预热与 ChatScreen 挂载可直接复用结果。 */
    suspend fun prepare(
        key: ConversationKey,
        slice: List<TimelineItem>,
        turnDurations: Map<String, Long>,
        running: Boolean,
        renderMath: Boolean,
        codePalette: CodePalette?,
    ): List<TurnBlock> {
        if (slice.isEmpty()) return emptyList()
        peek(key, slice, turnDurations, running)?.let { hit ->
            scheduleTailPrewarm(hit, renderMath, codePalette)
            return hit
        }
        val sig = PrepSignature(slice, turnDurations, running)
        val deferred = synchronized(lock) {
            val entry = entryOf(key)
            entry.latest?.takeIf { sig.matches(it) }?.let { return it.turnBlocks }
            val existing = entry.inFlightJob
            if (existing != null && existing.isActive && entry.inFlightKey == sig) {
                existing
            } else {
                existing?.cancel()
                val wasCold = entry.latest == null
                val gen = ++entry.generation
                val job = prepScope.async {
                    val ctx = currentCoroutineContext()
                    val blocks = traceChatEntry("ChatEntry.groupAsync") {
                        entry.incremental.group(slice, turnDurations, running, checkCancelled = { ctx.ensureActive() })
                    }
                    synchronized(lock) {
                        if (entry.generation == gen) {
                            entry.latest = PreparedTurnSnapshot(slice, turnDurations, running, blocks)
                        }
                    }
                    if (!running || wasCold) {
                        prewarmTailTurnBlocks(blocks, renderMath, codePalette)
                    }
                    blocks
                }
                entry.inFlightKey = sig
                entry.inFlightJob = job
                job
            }
        }
        return deferred.await()
    }

    /** 点击会话列表项瞬间触发的非阻塞预热（分组 + 尾屏 2 轮 Markdown AST 与代码高亮）。 */
    fun prewarmFromState(
        key: ConversationKey,
        state: ConversationState?,
        renderMath: Boolean,
        codePalette: CodePalette?,
    ) {
        val items = state?.items ?: return
        if (items.isEmpty()) return
        val firstVisible = computeFirstVisibleIndex(items)
        val slice = if (firstVisible == 0) items else items.subList(firstVisible, items.size)
        val durations = state.turnDurations
        val running = state.running
        val hit = peek(key, slice, durations, running)
        if (hit != null) {
            scheduleTailPrewarm(hit, renderMath, codePalette)
            return
        }
        val sig = PrepSignature(slice, durations, running)
        synchronized(lock) {
            val entry = entryOf(key)
            val existing = entry.inFlightJob
            if (existing != null && existing.isActive && entry.inFlightKey == sig) return
            existing?.cancel()
            val gen = ++entry.generation
            val job = prepScope.async {
                val ctx = currentCoroutineContext()
                val blocks = traceChatEntry("ChatEntry.prewarmGroup") {
                    entry.incremental.group(slice, durations, running, checkCancelled = { ctx.ensureActive() })
                }
                synchronized(lock) {
                    if (entry.generation == gen) {
                        entry.latest = PreparedTurnSnapshot(slice, durations, running, blocks)
                    }
                }
                prewarmTailTurnBlocks(blocks, renderMath, codePalette)
                blocks
            }
            entry.inFlightKey = sig
            entry.inFlightJob = job
        }
    }

    /** 清理指定会话的分组缓存（用于回退/删除，避免残留旧轮次块）。 */
    fun invalidate(key: ConversationKey) = synchronized(lock) {
        pool.remove(key)?.inFlightJob?.cancel()
    }

    /** 将回退后迁移至新会话 ID 的可见切片即时写入缓存，确保路由替换首帧 O(1) 命中不闪白。 */
    fun migrate(
        oldKey: ConversationKey,
        newKey: ConversationKey,
        items: List<TimelineItem>,
        turnDurations: Map<String, Long>,
        running: Boolean = false,
    ) {
        publishMigration(oldKey, newKey, prepareMigration(items, turnDurations, running))
    }

    class PreparedMigration(val snapshot: PreparedTurnSnapshot, val incremental: TurnBlockIncrementalCache)

    fun prepareMigration(
        items: List<TimelineItem>, turnDurations: Map<String, Long>, running: Boolean,
    ): PreparedMigration? {
        if (items.isEmpty()) return null
        val firstVisible = computeFirstVisibleIndex(items)
        val slice = if (firstVisible == 0) items else items.subList(firstVisible, items.size)
        val incremental = TurnBlockIncrementalCache()
        val blocks = incremental.group(slice, turnDurations, running)
        return PreparedMigration(PreparedTurnSnapshot(slice, turnDurations, running, blocks), incremental)
    }

    fun publishMigration(
        oldKey: ConversationKey, newKey: ConversationKey, prepared: PreparedMigration?,
        traceChoices: Map<String, Boolean>? = null, oldToNewUserId: Map<String, String> = emptyMap(),
    ) {
        synchronized(lock) {
            invalidate(oldKey)
            invalidate(newKey)
            if (prepared != null) entryOf(newKey) { Entry(prepared.incremental, prepared.snapshot) }
            if (traceChoices != null) recordMigratedHandoff(newKey, traceChoices, oldToNewUserId)
        }
    }

    fun clearForTests() = synchronized(lock) {
        pool.values.forEach { it.inFlightJob?.cancel() }
        pool.clear()
        migratedHandoffs.clear()
    }

    private fun scheduleTailPrewarm(
        blocks: List<TurnBlock>,
        renderMath: Boolean,
        codePalette: CodePalette?,
    ) {
        if (blocks.isEmpty()) return
        prepScope.launch {
            prewarmTailTurnBlocks(blocks, renderMath, codePalette)
        }
    }

    /** 仅预热预计落入首屏的尾部 2 轮 Markdown AST 与代码语法高亮，严格限制字节与块数避免冷开争抢 CPU。 */
    internal suspend fun prewarmTailTurnBlocks(
        blocks: List<TurnBlock>,
        renderMath: Boolean,
        codePalette: CodePalette?,
    ) = withContext(Dispatchers.Default) {
        if (blocks.isEmpty()) return@withContext
        traceChatEntry("ChatEntry.prewarmTailMarkdown") {
            val tailTurns = blocks.takeLast(PREWARM_TAIL_TURNS)
            var chunksWarmed = 0
            var charsWarmed = 0
            var codeBlocksWarmed = 0

            fun warmMarkdownText(text: String) {
                if (text.isBlank() || chunksWarmed >= PREWARM_MAX_CHUNKS || charsWarmed >= PREWARM_MAX_TOTAL_CHARS) return
                val segments = if (!text.contains("<antArtifact", ignoreCase = true) && !text.contains("<svg", ignoreCase = true)) {
                    listOf(MessageSegment.Text(text))
                } else {
                    splitMessageSegments("prewarm", text, streaming = false)
                }
                for (seg in segments) {
                    if (seg !is MessageSegment.Text) continue
                    val md = seg.markdown
                    if (md.isBlank() || md.length > 16_000) continue
                    if (charsWarmed + md.length > PREWARM_MAX_TOTAL_CHARS) continue
                    val parsed = peekParsedMarkdownCache(md, renderMath) ?: parseMarkdownCached(md, renderMath, streaming = false)
                    chunksWarmed++
                    charsWarmed += md.length
                    if (codePalette != null && codeBlocksWarmed < PREWARM_MAX_CODE_BLOCKS) {
                        val stack = ArrayDeque<Node>()
                        var top = parsed.document.firstChild
                        while (top != null) {
                            stack.addLast(top)
                            top = top.next
                        }
                        var visited = 0
                        while (stack.isNotEmpty() && codeBlocksWarmed < PREWARM_MAX_CODE_BLOCKS && visited < PREWARM_MAX_AST_WALK_NODES) {
                            val node = stack.removeFirst()
                            visited++
                            when (node) {
                                is FencedCodeBlock -> {
                                    val code = node.literal.removeSuffix("\n")
                                    val lang = node.info?.trim()?.substringBefore(' ')?.takeIf { it.isNotEmpty() }
                                    val lowerLang = lang?.lowercase()
                                    if (code.isNotEmpty() &&
                                        code.length <= PREWARM_MAX_CODE_CHARS &&
                                        lowerLang !in NON_SYNTAX_CODE_LANGS &&
                                        SyntaxHighlight.peekCached(code, lang, codePalette) == null
                                    ) {
                                        SyntaxHighlight.highlight(code, lang, codePalette, cacheResult = true)
                                        codeBlocksWarmed++
                                    }
                                }
                                is IndentedCodeBlock -> {
                                    val code = node.literal.removeSuffix("\n")
                                    if (code.isNotEmpty() &&
                                        code.length <= PREWARM_MAX_CODE_CHARS &&
                                        SyntaxHighlight.peekCached(code, null, codePalette) == null
                                    ) {
                                        SyntaxHighlight.highlight(code, null, codePalette, cacheResult = true)
                                        codeBlocksWarmed++
                                    }
                                }
                                else -> {
                                    var nested = node.firstChild
                                    while (nested != null) {
                                        stack.addLast(nested)
                                        nested = nested.next
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 逆序优先预热最底部一轮的末尾切片（首屏最先进入视野的部分）
            for (turn in tailTurns.asReversed()) {
                currentCoroutineContext().ensureActive()
                val msg = turn.finalMessage
                if (msg != null && !msg.streaming && msg.text.isNotBlank()) {
                    val chunks = turn.finalMessageChunks.ifEmpty { listOf(0 to msg.text) }
                    for ((_, chunk) in chunks.asReversed()) {
                        currentCoroutineContext().ensureActive()
                        warmMarkdownText(chunk)
                        if (chunksWarmed >= PREWARM_MAX_CHUNKS) break
                    }
                }
                val userText = turn.userMessage?.text
                if (!userText.isNullOrBlank() && userText.length >= 48) {
                    currentCoroutineContext().ensureActive()
                    warmMarkdownText(userText)
                }
            }
        }
    }
}

/**
 * 与 `ChatTimelineViewport` + `turnBlockItems` 严格一致的纯函数行数计算器：
 * 返回 `"conversation-end"` 哨兵项的精确 0-based 索引，确保 LazyColumn 首次挂载即直接定位到底部，
 * 彻底消除猜测索引或 index=0 导致的顶部富文本白白组合与二次跳底。
 */
internal fun countChatTimelineRows(
    turnBlocks: List<TurnBlock>,
    showAllLoadedCap: Boolean,
    isEmptyConversation: Boolean,
    showLivePlan: Boolean,
    expandByDefault: Boolean,
    traceChoices: Map<String, Boolean> = emptyMap(),
    searchMatch: ChatSearchMatch? = null,
    canEditResend: Boolean = true,
    canRegenerate: Boolean = true,
): Int {
    var count = 0
    if (showAllLoadedCap && !isEmptyConversation) count++
    if (isEmptyConversation) count++
    turnBlocks.forEachIndexed { localIdx, block ->
        val isLastTurn = localIdx == turnBlocks.lastIndex
        val editableUser = block.userMessage?.takeIf { !it.id.startsWith("steer-") }
        if (block.userMessage != null) count++
        if (block.traceItems.isNotEmpty() || block.inProgress) {
            count++
            val traceExpanded = (block.id == searchMatch?.turnId && block.traceItems.any { it.id == searchMatch.itemId }) ||
                (traceChoices[block.id] ?: block.traceExpandedByDefault(expandByDefault))
            if (traceExpanded) count += block.traceItems.size
        }
        val showExecPlan = !isLastTurn || !showLivePlan
        if (showExecPlan && block.userMessage?.executionPlan != null) count++
        count += block.receipts.size
        count += block.planItems.size
        count += block.visualToolCalls.size
        count += block.questionMessages.size
        block.finalMessage?.let { msg ->
            count += block.finalMessageChunks.ifEmpty { listOf(0 to msg.text) }.size
        }
        count += block.trailingNotices.size
        if (block.editedFiles.isNotEmpty() && !block.inProgress) count++
        val answerText = block.finalMessage?.takeIf { !it.streaming && it.text.isNotBlank() }?.text
        val canEditUser = editableUser != null && canEditResend
        val canRegenUser = editableUser != null &&
            (editableUser.text.isNotBlank() || editableUser.imageCount > 0 || editableUser.images.isNotEmpty()) &&
            canRegenerate
        if (!block.inProgress && (answerText != null || canEditUser || canRegenUser)) count++
    }
    // conversation-end 哨兵位于所有内容项之后，即索引 = count，总项数 = count + 1
    return count
}
