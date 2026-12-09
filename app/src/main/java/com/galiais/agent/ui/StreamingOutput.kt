package com.galiais.agent.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.engine.STREAM_ANIM_BLUR_SLIDE
import com.galiais.agent.engine.STREAM_ANIM_INK_BLOOM
import com.galiais.agent.engine.STREAM_ANIM_INSTANT
import com.galiais.agent.engine.STREAM_ANIM_LUMINOUS_SWEEP
import com.galiais.agent.engine.STREAM_ANIM_SMOOTH_FADE
import com.galiais.agent.engine.STREAM_ANIM_TYPEWRITER
import com.galiais.agent.engine.STREAM_SPEED_BALANCED
import com.galiais.agent.engine.STREAM_SPEED_FAST
import com.galiais.agent.engine.STREAM_SPEED_GENTLE
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import java.util.regex.Pattern

/** 流式输出动画风格描述，供设置页选项卡片与实时预览复用。 */
@Immutable
data class StreamAnimationOption(
    val id: String,
    val title: String,
    val subtitle: String,
)

val STREAM_ANIMATION_OPTIONS: List<StreamAnimationOption> = listOf(
    StreamAnimationOption(
        id = STREAM_ANIM_SMOOTH_FADE,
        title = "逐词淡入",
        subtitle = "文字逐词显示，末尾显示光点。",
    ),
    StreamAnimationOption(
        id = STREAM_ANIM_TYPEWRITER,
        title = "打字机",
        subtitle = "文字逐字显示，遇标点稍作停顿。",
    ),
    StreamAnimationOption(
        id = STREAM_ANIM_LUMINOUS_SWEEP,
        title = "高亮",
        subtitle = "新文字短暂高亮后恢复正文颜色。",
    ),
    StreamAnimationOption(
        id = STREAM_ANIM_INK_BLOOM,
        title = "水墨晕染",
        subtitle = "新文字由浅变深。",
    ),
    StreamAnimationOption(
        id = STREAM_ANIM_BLUR_SLIDE,
        title = "上浮",
        subtitle = "新段落向上滑入。",
    ),
    StreamAnimationOption(
        id = STREAM_ANIM_INSTANT,
        title = "直接显示",
        subtitle = "收到文字后立即显示。",
    ),
)

/** 跨虚拟切片共享单条消息已揭示的最大全局字符偏移，确保长文切块或重组时绝不倒放重播。 */
internal object StreamRevealProgressRegistry {
    private const val MAX_ENTRIES = 128
    private val revealedOffsets = object : LinkedHashMap<String, Int>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?): Boolean = size > MAX_ENTRIES
    }

    @Synchronized
    fun maxRevealed(messageId: String): Int = revealedOffsets[messageId] ?: 0

    @Synchronized
    fun record(messageId: String, globalOffset: Int) {
        if (messageId.isBlank()) return
        val prev = revealedOffsets[messageId] ?: 0
        if (globalOffset > prev) revealedOffsets[messageId] = globalOffset
    }

    @Synchronized
    fun clear(messageId: String) {
        if (messageId.isNotBlank()) revealedOffsets.remove(messageId)
    }
}

private val EXTENDED_GRAPHEME_PATTERN: Pattern = Pattern.compile("\\X")

/**
 * 扩展字素聚类边界校正（借鉴 ChatGPT `CursorRevealText` 的 `\X` 算法）：
 * 绝不截断 UTF-16 代理对、ZWJ 复合 Emoji（如 `👨‍👩‍👧‍👦`）、肤色修饰符、国旗区域码、合成音标或 `\r\n` 换行对；
 * 对普通单字节 ASCII 与常见 CJK 走 O(1) 零分配快速路径。
 */
internal fun safeCharBoundary(text: String, targetIndex: Int): Int {
    val len = text.length
    if (targetIndex <= 0) return 0
    if (targetIndex >= len) return len
    val prev = text[targetIndex - 1]
    val next = text[targetIndex]
    if (prev == '\r' && next == '\n') return (targetIndex + 1).coerceAtMost(len)
    // 快速路径：两侧均为常规非组合/非代理/非 ZWJ 字符时直接返回，避免正则分配
    val prevSpecial = Character.isSurrogate(prev) || prev == '\u200D' || prev in '\uFE00'..'\uFE0F' || prev in '\u0300'..'\u036F'
    val nextSpecial = Character.isSurrogate(next) || next == '\u200D' || next in '\uFE00'..'\uFE0F' || next in '\u0300'..'\u036F' || next == '\u20E3'
    if (!prevSpecial && !nextSpecial) return targetIndex
    // 仅在目标点附近极小窗口内运行 `\X` 扩展字素聚类，保证 O(1) 常数开销
    val winStart = (targetIndex - 16).coerceAtLeast(0)
    val winEnd = (targetIndex + 24).coerceAtMost(len)
    val relTarget = targetIndex - winStart
    val matcher = EXTENDED_GRAPHEME_PATTERN.matcher(text.subSequence(winStart, winEnd))
    while (matcher.find()) {
        if (matcher.start() < relTarget && matcher.end() > relTarget) {
            return (winStart + matcher.end()).coerceAtMost(len)
        }
        if (matcher.start() >= relTarget) break
    }
    var idx = targetIndex
    if (idx < len && Character.isHighSurrogate(text[idx - 1]) && Character.isLowSurrogate(text[idx])) {
        idx++
    }
    return idx.coerceAtMost(len)
}

/**
 * Claude 式 16ms 自适应流式平滑节流配置（参数对齐反编译 `StreamSmoothingConfig`）：
 * 通过目标滞后缓冲 (`catchUpLagMs = 250ms`) + 速度指数缓动 (`rateEasingMs = 250ms`) + 小数位累积，
 * 彻底消除 120Hz 高刷下的双倍超速与网络 SSE 突发分包抖动。
 */
@Immutable
internal data class StreamSmoothingConfig(
    val tickIntervalMs: Float = 16f,
    val catchUpLagMs: Float = 250f,
    val minCharsPerSecond: Float = 80f,
    val maxCharsPerSecond: Float = 600f,
    val rateEasingMs: Float = 250f,
    val revealWithinMs: Float = 450f,
    val minMarkdownGroupSizeChars: Int = 800,
) {
    companion object {
        val BALANCED = StreamSmoothingConfig()
        val GENTLE = StreamSmoothingConfig(
            catchUpLagMs = 320f,
            minCharsPerSecond = 48f,
            maxCharsPerSecond = 340f,
            rateEasingMs = 280f,
            revealWithinMs = 450f,
        )
        val FAST = StreamSmoothingConfig(
            catchUpLagMs = 170f,
            minCharsPerSecond = 135f,
            maxCharsPerSecond = 920f,
            rateEasingMs = 180f,
            revealWithinMs = 260f,
        )

        fun forSpeed(speed: String): StreamSmoothingConfig = when (speed) {
            STREAM_SPEED_GENTLE -> GENTLE
            STREAM_SPEED_FAST -> FAST
            else -> BALANCED
        }
    }
}

/**
 * 带速度指数缓动与亚字符分数累积的流式平滑器：
 * - 在 120Hz 屏幕上精确保持 `80~600 chars/s` 目标速率，不再因每帧强行 `coerceAtLeast(1)` 导致被迫以 120 chars/s 飙车；
 * - 当弱网突发到达大段 token 时，速度在 `250ms` 内平滑加速追平，回落时同样丝滑减速。
 */
internal class AdaptiveStreamSmoother(
    initialConfig: StreamSmoothingConfig = StreamSmoothingConfig.BALANCED,
) {
    private var currentRateCps: Float = initialConfig.minCharsPerSecond
    private var charCarry: Float = 0f

    fun reset(config: StreamSmoothingConfig) {
        currentRateCps = config.minCharsPerSecond
        charCarry = 0f
    }

    fun nextStep(
        backlog: Int,
        dtMs: Float,
        config: StreamSmoothingConfig,
        style: String,
        nextChar: Char?,
    ): Int {
        if (backlog <= 0) {
            charCarry = 0f
            return 0
        }
        if (style == STREAM_ANIM_INSTANT) {
            charCarry = 0f
            return backlog
        }
        val clampedDt = dtMs.coerceIn(4f, 48f)
        val styleFactor = when (style) {
            STREAM_ANIM_TYPEWRITER -> 0.88f
            STREAM_ANIM_BLUR_SLIDE -> 1.12f
            STREAM_ANIM_INK_BLOOM -> 0.94f
            else -> 1f
        }
        val catchUpCps = (backlog.toFloat() * 1000f) / config.catchUpLagMs.coerceAtLeast(60f)
        val desiredCps = maxOf(config.minCharsPerSecond * styleFactor, catchUpCps)
            .coerceAtMost(config.maxCharsPerSecond * styleFactor)
        val alpha = (1.0 - exp((-clampedDt / config.rateEasingMs.coerceAtLeast(40f)).toDouble())).toFloat()
        currentRateCps += (desiredCps - currentRateCps) * alpha
        val punctuationScale = if (style == STREAM_ANIM_TYPEWRITER && backlog < 40 && nextChar != null) {
            when (nextChar) {
                '。', '！', '？', '.', '!', '?', '\n' -> 0.52f
                '，', '、', '；', '：', ',', ';', ':' -> 0.72f
                else -> 1f
            }
        } else 1f
        charCarry += currentRateCps * punctuationScale * (clampedDt / 1000f)
        val emit = floor(charCarry.toDouble()).toInt()
        if (emit <= 0) return 0
        charCarry -= emit
        return emit.coerceAtMost(backlog)
    }

    val currentRate: Float get() = currentRateCps
}

/**
 * 自适应 VSync 流速推进计算：
 * - 常规积压平滑匀速释放，消除网络 SSE 分包抖动；
 * - 超高速模型（大积压）自动按比例线性加速追赶，永不掉队；
 * - 流式结束时进入 sprint 冲刺收尾，~180ms 内平滑收尾不跳变。
 */
internal fun computePacerStep(
    backlog: Int,
    dtMs: Float,
    speed: String,
    style: String,
    finishing: Boolean,
    nextChar: Char?,
): Int {
    if (backlog <= 0) return 0
    if (style == STREAM_ANIM_INSTANT) return backlog
    val clampedDt = dtMs.coerceIn(4f, 48f)
    val baseCharsPerSec = when (speed) {
        STREAM_SPEED_GENTLE -> 46f
        STREAM_SPEED_FAST -> 135f
        else -> 82f
    }
    val styleFactor = when (style) {
        STREAM_ANIM_TYPEWRITER -> 0.88f
        STREAM_ANIM_BLUR_SLIDE -> 1.12f
        STREAM_ANIM_INK_BLOOM -> 0.94f
        else -> 1f
    }
    val catchUpSec = when {
        finishing -> 0.14f
        speed == STREAM_SPEED_FAST -> 0.14f
        speed == STREAM_SPEED_GENTLE -> 0.34f
        else -> 0.22f
    }
    val targetRate = maxOf(baseCharsPerSec * styleFactor, backlog / catchUpSec)
    val rawStep = targetRate * (clampedDt / 1000f)
    val punctuationScale = if (style == STREAM_ANIM_TYPEWRITER && !finishing && backlog < 40 && nextChar != null) {
        when (nextChar) {
            '。', '！', '？', '.', '!', '?', '\n' -> 0.52f
            '，', '、', '；', '：', ',', ';', ':' -> 0.72f
            else -> 1f
        }
    } else 1f
    val step = (rawStep * punctuationScale).roundToInt().coerceAtLeast(1)
    return step.coerceAtMost(backlog)
}

@Immutable
internal data class StreamingMarkdownSplit(
    val frozenBlocks: List<String>,
    val liveTail: String,
)

private val STREAM_DETAILS_OPEN_RE = Regex("""<details\b""", RegexOption.IGNORE_CASE)
private val STREAM_DETAILS_CLOSE_RE = Regex("""</details\s*>""", RegexOption.IGNORE_CASE)
private val STREAM_HTML_TABLE_OPEN_RE = Regex("""<table\b""", RegexOption.IGNORE_CASE)
private val STREAM_HTML_TABLE_CLOSE_RE = Regex("""</table\s*>""", RegexOption.IGNORE_CASE)
private val STREAM_ORDERED_LIST_RE = Regex("""^\s{0,3}\d{1,9}[.)](?:\s|$)""")
private val STREAM_UNORDERED_LIST_RE = Regex("""^\s{0,3}[-*+](?:\s|$)""")

private fun parseMarkdownFenceOpen(line: String): Pair<Char, Int>? {
    var lead = 0
    while (lead < line.length && lead < 4 && line[lead] == ' ') lead++
    if (lead >= 4 || lead >= line.length) return null
    val ch = line[lead]
    if (ch != '`' && ch != '~') return null
    var count = 0
    var i = lead
    while (i < line.length && line[i] == ch) { count++; i++ }
    if (count < 3) return null
    // CommonMark §4.5: backtick fence info strings cannot contain backticks
    if (ch == '`' && line.indexOf('`', i) >= 0) return null
    return ch to count
}

private fun isMarkdownFenceClose(line: String, fenceChar: Char, fenceLen: Int): Boolean {
    var lead = 0
    while (lead < line.length && lead < 4 && line[lead] == ' ') lead++
    if (lead >= 4 || lead >= line.length || line[lead] != fenceChar) return false
    var count = 0
    var i = lead
    while (i < line.length && line[i] == fenceChar) { count++; i++ }
    if (count < fenceLen) return false
    while (i < line.length) {
        val c = line[i]
        if (c != ' ' && c != '\t' && c != '\r') return false
        i++
    }
    return true
}

/**
 * 统一 CommonMark 安全分块器（供流式块冻结与长消息虚拟分块共用）：
 * - 严格追踪围栏字符与长度（支持 4+ 反引号包裹 3 反引号示例，且校验合法闭合行）；
 * - 保护缩进续行（列表多段续行/缩进代码）、表格、多段引用、有序列表序号连续性、数学块、`<details>`、`<table>` 与 `<antArtifact>`；
 * - 支持 `maxFreezeOffset` 门控：流式虚拟分块仅在已揭示偏移越过块尾后才允许冻结前置块，杜绝未揭示文字突现。
 */
internal fun splitMarkdownSafeChunksIndexed(
    text: String,
    targetChunkChars: Int,
    minTextLengthToSplit: Int = targetChunkChars,
    maxFreezeOffset: Int = Int.MAX_VALUE,
    includeTrailingTail: Boolean = true,
): List<Pair<Int, String>> {
    val len = text.length
    if (len < minTextLengthToSplit) {
        return if (includeTrailingTail) listOf(0 to text) else emptyList()
    }
    val chunks = ArrayList<Pair<Int, String>>()
    var blockStart = 0
    var pos = 0
    var fenceChar = '\u0000'
    var fenceLen = 0
    var inMath = false
    var inArtifact = false
    var detailsDepth = 0
    var htmlTableDepth = 0
    var inOrderedList = false
    var inBlockquote = false
    while (pos < len) {
        val nl = text.indexOf('\n', pos)
        val end = if (nl < 0) len else nl
        val line = text.substring(pos, end)
        val trimmed = line.trim()
        if (fenceLen == 0) {
            parseMarkdownFenceOpen(line)?.let { (ch, count) ->
                fenceChar = ch
                fenceLen = count
            }
        } else if (isMarkdownFenceClose(line, fenceChar, fenceLen)) {
            fenceChar = '\u0000'
            fenceLen = 0
        }
        val inFence = fenceLen > 0
        if (!inFence) {
            if (trimmed == "$$" || (trimmed.startsWith("$$") && !trimmed.drop(2).contains("$$"))) {
                inMath = !inMath
            } else if (trimmed.startsWith("\\[") && !trimmed.contains("\\]")) {
                inMath = true
            } else if (inMath && trimmed.contains("\\]")) {
                inMath = false
            }
            if (line.contains("<antArtifact", ignoreCase = true) && !line.contains("</antArtifact>", ignoreCase = true)) {
                inArtifact = true
            } else if (inArtifact && line.contains("</antArtifact>", ignoreCase = true)) {
                inArtifact = false
            }
            if (line.contains("<details", ignoreCase = true)) {
                detailsDepth += STREAM_DETAILS_OPEN_RE.findAll(line).count()
            }
            if (detailsDepth > 0 && line.contains("</details", ignoreCase = true)) {
                detailsDepth = (detailsDepth - STREAM_DETAILS_CLOSE_RE.findAll(line).count()).coerceAtLeast(0)
            }
            if (line.contains("<table", ignoreCase = true)) {
                htmlTableDepth += STREAM_HTML_TABLE_OPEN_RE.findAll(line).count()
            }
            if (htmlTableDepth > 0 && line.contains("</table", ignoreCase = true)) {
                htmlTableDepth = (htmlTableDepth - STREAM_HTML_TABLE_CLOSE_RE.findAll(line).count()).coerceAtLeast(0)
            }
            if (trimmed.isNotEmpty()) {
                val isIndented = line.startsWith(' ') || line.startsWith('\t')
                when {
                    STREAM_ORDERED_LIST_RE.containsMatchIn(line) -> {
                        inOrderedList = true
                        inBlockquote = false
                    }
                    STREAM_UNORDERED_LIST_RE.containsMatchIn(line) -> {
                        if (!isIndented) inOrderedList = false
                        inBlockquote = false
                    }
                    trimmed.startsWith(">") -> {
                        inBlockquote = true
                        inOrderedList = false
                    }
                    !isIndented -> {
                        inOrderedList = false
                        inBlockquote = false
                    }
                }
            }
        }
        val nextPos = if (nl < 0) len else nl + 1
        if (
            trimmed.isEmpty() &&
            !inFence && !inMath && !inArtifact &&
            detailsDepth == 0 && htmlTableDepth == 0 &&
            nextPos < len &&
            nextPos <= maxFreezeOffset &&
            (nextPos - blockStart) >= targetChunkChars
        ) {
            // 跳过连续空行后查看真正紧邻的下一非空原始行（严禁先 trim 丢失前导缩进）
            var peekPos = nextPos
            var peekRaw = ""
            while (peekPos < len) {
                val pNl = text.indexOf('\n', peekPos)
                val pEnd = if (pNl < 0) len else pNl
                val candidate = text.substring(peekPos, pEnd)
                if (candidate.trim().isNotEmpty()) {
                    peekRaw = candidate
                    break
                }
                peekPos = if (pNl < 0) len else pNl + 1
            }
            val peekTrim = peekRaw.trim()
            val nextContinuesContainer = peekRaw.isEmpty() ||
                peekRaw.startsWith(' ') ||
                peekRaw.startsWith('\t') ||
                peekTrim.startsWith("|") ||
                peekTrim.startsWith(":") ||
                peekTrim.startsWith("[^") ||
                (inBlockquote && peekTrim.startsWith(">")) ||
                (inOrderedList && STREAM_ORDERED_LIST_RE.containsMatchIn(peekRaw))
            if (!nextContinuesContainer) {
                val slice = text.substring(blockStart, nextPos).trimEnd()
                if (slice.isNotEmpty()) chunks += (blockStart to slice)
                blockStart = nextPos
                inOrderedList = false
                inBlockquote = false
            }
        }
        pos = nextPos
    }
    if (includeTrailingTail && blockStart < len) {
        val tail = text.substring(blockStart).trimEnd()
        if (tail.isNotEmpty()) chunks += (blockStart to tail)
    }
    return if (includeTrailingTail && chunks.isEmpty()) listOf(0 to text) else chunks
}

/**
 * 块级增量冻结切分：
 * 将流式 Markdown 按安全顶层空行边界拆分为多个不可变已完成块（frozenBlocks）+ 单一活跃尾块（liveTail）。
 * 每个已完成块在后续流式刷新中字符串恒定不变，100% 命中 Compose `key(idx)` 跳过与 CommonMark LRU 缓存。
 */
internal fun splitStreamingMarkdownBlocks(text: String, targetFrozenBlockChars: Int = 360): StreamingMarkdownSplit {
    if (text.length < 180) return StreamingMarkdownSplit(emptyList(), text)
    val all = splitMarkdownSafeChunksIndexed(
        text = text,
        targetChunkChars = targetFrozenBlockChars,
        minTextLengthToSplit = 180,
        maxFreezeOffset = Int.MAX_VALUE,
        includeTrailingTail = true,
    )
    if (all.size <= 1) return StreamingMarkdownSplit(emptyList(), text)
    val frozen = ArrayList<String>(all.size - 1)
    for (i in 0 until all.lastIndex) {
        frozen += all[i].second
    }
    val tailStart = all.last().first.coerceIn(0, text.length)
    val tail = if (tailStart < text.length) text.substring(tailStart) else ""
    return StreamingMarkdownSplit(frozen, tail)
}

internal const val STREAM_PENDING_FILE_LINK_URL = "solbraid-pending://file-link"
internal const val STREAM_PENDING_WEB_LINK_URL = "solbraid-pending://web-link"
internal const val STREAM_PENDING_IMAGE_URL = "solbraid-pending://image"

private enum class LinkDestStatus { COMPLETE, INCOMPLETE, INVALID }

private data class LinkDestScan(
    val status: LinkDestStatus,
    val closeParenIdx: Int = -1,
)

private val INCOMPLETE_ARTIFACT_OPEN_RE = Regex("""<antArtifact\b[^>]*$""", RegexOption.IGNORE_CASE)
private val INCOMPLETE_AUTOLINK_RE = Regex("""<(?:https?://|file:///|mailto:)[^\s<>]+$""", RegexOption.IGNORE_CASE)
private val INCOMPLETE_HTML_COMMENT_RE = Regex("""<!--(?:(?!-->)[\s\S])*$""")
private val INCOMPLETE_INLINE_HTML_TAG_RE = Regex(
    """<(?:br(?:\s+[^<>]*)?/?|/br|hr(?:\s+[^<>]*)?/?|/(?:b|strong|i|em|u|ins|s|del|strike|code|kbd|sup|sub|mark|small|span|font|a|li|ul|ol|p|div|summary|details|td|th|tr|table)|(?:span|font|a|img|input|details|summary)\s+[^<>]*)$""",
    RegexOption.IGNORE_CASE,
)

/** 扫描 URL 目的地之后的空白与可选标题（`"..."` / `'...'` / `(...)`）直至闭合 `)`。 */
private fun scanAfterLinkDestination(text: String, start: Int, end: Int): LinkDestScan {
    var i = start
    var inQuote: Char? = null
    var sawTitle = false
    var sawSpace = false
    while (i < end) {
        val ch = text[i]
        if (inQuote != null) {
            if (ch == '\\' && i + 1 < end) {
                i += 2
                continue
            }
            if (ch == '\n' && i + 1 < end && text[i + 1] == '\n') {
                return LinkDestScan(LinkDestStatus.INVALID)
            }
            if (ch == inQuote) {
                inQuote = null
                sawTitle = true
            }
            i++
            continue
        }
        when (ch) {
            ' ', '\t' -> {
                sawSpace = true
                i++
            }
            ')' -> return LinkDestScan(LinkDestStatus.COMPLETE, i)
            '"', '\'' -> {
                if (!sawTitle && sawSpace) {
                    inQuote = ch
                    i++
                } else {
                    return LinkDestScan(LinkDestStatus.INVALID)
                }
            }
            '(' -> {
                if (!sawTitle && sawSpace) {
                    inQuote = ')'
                    i++
                } else {
                    return LinkDestScan(LinkDestStatus.INVALID)
                }
            }
            else -> return LinkDestScan(LinkDestStatus.INVALID)
        }
    }
    return LinkDestScan(LinkDestStatus.INCOMPLETE)
}

/**
 * 扫描从 `destStart`（紧随 `](` 之后）开始的 Markdown 链接目的地，区分已完成、流式未闭合与非法纯文本括号。
 * 支持 `<...>` 尖括号目的地、URL 内平衡圆括号、可选标题及反斜杠转义，绝不误吞 `[注](this is plain prose)`。
 */
private fun scanLinkDestination(text: String, destStart: Int, limit: Int): LinkDestScan {
    val end = limit.coerceAtMost(text.length)
    var i = destStart
    while (i < end && (text[i] == ' ' || text[i] == '\t')) i++
    if (i >= end) return LinkDestScan(LinkDestStatus.INCOMPLETE)
    if (text[i] == '<') {
        i++
        var closedAngle = false
        while (i < end) {
            val ch = text[i]
            if (ch == '\\' && i + 1 < end) {
                i += 2
                continue
            }
            if (ch == '\n' || ch == '\r' || ch == '<') {
                return LinkDestScan(LinkDestStatus.INVALID)
            }
            if (ch == '>') {
                closedAngle = true
                i++
                break
            }
            i++
        }
        if (!closedAngle) return LinkDestScan(LinkDestStatus.INCOMPLETE)
        return scanAfterLinkDestination(text, i, end)
    }
    var parenDepth = 1
    while (i < end) {
        val ch = text[i]
        if (ch == '\\' && i + 1 < end) {
            i += 2
            continue
        }
        if (ch == '\n' || ch == '\r') {
            return LinkDestScan(LinkDestStatus.INVALID)
        }
        when (ch) {
            '(' -> {
                parenDepth++
                i++
            }
            ')' -> {
                parenDepth--
                if (parenDepth == 0) return LinkDestScan(LinkDestStatus.COMPLETE, i)
                i++
            }
            ' ', '\t' -> {
                if (parenDepth > 1) return LinkDestScan(LinkDestStatus.INVALID)
                return scanAfterLinkDestination(text, i, end)
            }
            else -> i++
        }
    }
    return LinkDestScan(LinkDestStatus.INCOMPLETE)
}

private fun countBacktickRun(text: String, start: Int, limit: Int): Int {
    var i = start
    while (i < limit && text[i] == '`') i++
    return i - start
}

private fun isPendingWebUrlPrefix(rawDest: String): Boolean {
    if (rawDest.isEmpty()) return false
    val lower = rawDest.lowercase()
    return lower.startsWith("http://") ||
        lower.startsWith("https://") ||
        lower.startsWith("mailto:") ||
        "https://".startsWith(lower) ||
        "http://".startsWith(lower)
}

/**
 * 修复活跃段落尾部尚未传完的 Markdown 链接 / 图片目的地（如 `[ChatScreen.kt](file:///home/agent/...`），
 * 在闭合 `)` 到达前就将其替换为零宽哨兵链接，彻底消除先展开成 3~4 行路径、闭合瞬间又骤缩成短标签引发的上下抖动。
 */
private fun repairTrailingPendingLink(paragraph: String): String {
    val len = paragraph.length
    if (len < 3) return paragraph
    var codeFenceTicks = 0
    val bracketStack = ArrayList<Boolean>(4) // true = image (![), false = link ([)
    var i = 0
    while (i < len) {
        val ch = paragraph[i]
        if (codeFenceTicks > 0) {
            if (ch == '`') {
                val run = countBacktickRun(paragraph, i, len)
                if (run == codeFenceTicks) {
                    codeFenceTicks = 0
                }
                i += run
            } else {
                i++
            }
            continue
        }
        if (ch == '\\' && i + 1 < len) {
            i += 2
            continue
        }
        if (ch == '`') {
            val run = countBacktickRun(paragraph, i, len)
            codeFenceTicks = run
            i += run
            continue
        }
        if (ch == '[') {
            val isImage = i > 0 && paragraph[i - 1] == '!' && !(i > 1 && paragraph[i - 2] == '\\')
            bracketStack.add(isImage)
            i++
            continue
        }
        if (ch == ']' && bracketStack.isNotEmpty()) {
            val isImage = bracketStack.removeAt(bracketStack.lastIndex)
            if (i + 1 < len && paragraph[i + 1] == '(') {
                val destStart = i + 2
                val scan = scanLinkDestination(paragraph, destStart, len)
                when (scan.status) {
                    LinkDestStatus.COMPLETE -> {
                        i = scan.closeParenIdx + 1
                        continue
                    }
                    LinkDestStatus.INVALID -> {
                        i++
                        continue
                    }
                    LinkDestStatus.INCOMPLETE -> {
                        val rawDest = paragraph.substring(destStart).trimStart().removePrefix("<")
                        val sentinel = when {
                            isImage -> STREAM_PENDING_IMAGE_URL
                            isPendingWebUrlPrefix(rawDest) -> STREAM_PENDING_WEB_LINK_URL
                            else -> STREAM_PENDING_FILE_LINK_URL
                        }
                        return paragraph.substring(0, destStart) + sentinel + ")"
                    }
                }
            }
            i++
            continue
        }
        i++
    }
    return paragraph
}

/**
 * 节奏器推进边界计算：
 * 当流式揭示指针落入 Markdown 链接/图片的不可见 `(...)` 目的地（非围栏代码块、非行内代码）时，
 * 若闭合 `)` 已在缓冲区则单帧跨过整段隐藏 URL，若尚未到达则立即吸收已缓冲目的地字符，避免屏幕卡顿与 backlog 虚高。
 */
internal fun advancePacedRevealIndex(target: String, cur: Int, step: Int): Int {
    val len = target.length
    if (len == 0) return 0
    val safeCur = cur.coerceIn(0, len)
    if (step <= 0 || safeCur >= len) return safeCur
    val candidate = safeCharBoundary(target, safeCur + step)

    var inFence = false
    var fenceMarker = ""
    var codeFenceTicks = 0
    val bracketStack = ArrayList<Boolean>(4)
    var i = 0
    var atLineStart = true

    while (i < candidate) {
        if (atLineStart) {
            var lineEnd = target.indexOf('\n', i)
            if (lineEnd < 0) lineEnd = len
            val trimmed = target.substring(i, lineEnd).trim()
            if (!inFence) {
                when {
                    trimmed.startsWith("```") -> {
                        inFence = true
                        fenceMarker = "```"
                        codeFenceTicks = 0
                        bracketStack.clear()
                        i = if (lineEnd < len) lineEnd + 1 else len
                        atLineStart = true
                        continue
                    }
                    trimmed.startsWith("~~~") -> {
                        inFence = true
                        fenceMarker = "~~~"
                        codeFenceTicks = 0
                        bracketStack.clear()
                        i = if (lineEnd < len) lineEnd + 1 else len
                        atLineStart = true
                        continue
                    }
                    trimmed.isEmpty() -> {
                        codeFenceTicks = 0
                        bracketStack.clear()
                        i = if (lineEnd < len) lineEnd + 1 else len
                        atLineStart = true
                        continue
                    }
                }
            } else {
                if (trimmed.startsWith(fenceMarker)) {
                    inFence = false
                    fenceMarker = ""
                }
                i = if (lineEnd < len) lineEnd + 1 else len
                atLineStart = true
                continue
            }
            atLineStart = false
        }

        val ch = target[i]
        if (ch == '\n') {
            atLineStart = true
            i++
            continue
        }
        if (codeFenceTicks > 0) {
            if (ch == '`') {
                val run = countBacktickRun(target, i, len)
                if (run == codeFenceTicks) codeFenceTicks = 0
                i += run
            } else {
                i++
            }
            continue
        }
        if (ch == '\\' && i + 1 < len) {
            i += 2
            continue
        }
        if (ch == '`') {
            val run = countBacktickRun(target, i, len)
            codeFenceTicks = run
            i += run
            continue
        }
        if (ch == '[') {
            val isImage = i > 0 && target[i - 1] == '!' && !(i > 1 && target[i - 2] == '\\')
            bracketStack.add(isImage)
            i++
            continue
        }
        if (ch == ']' && bracketStack.isNotEmpty()) {
            bracketStack.removeAt(bracketStack.lastIndex)
            if (i + 1 < len && target[i + 1] == '(') {
                val parenIdx = i + 1
                val destStart = i + 2
                val scan = scanLinkDestination(target, destStart, len)
                when (scan.status) {
                    LinkDestStatus.COMPLETE -> {
                        if (candidate in parenIdx..scan.closeParenIdx) {
                            return safeCharBoundary(target, scan.closeParenIdx + 1)
                        }
                        i = scan.closeParenIdx + 1
                        continue
                    }
                    LinkDestStatus.INCOMPLETE -> {
                        if (candidate >= parenIdx) {
                            return len
                        }
                        break
                    }
                    LinkDestStatus.INVALID -> {
                        i++
                        continue
                    }
                }
            }
            i++
            continue
        }
        i++
    }
    return candidate
}

/**
 * 流式渲染高度防抖高水位状态机：
 * 在流式输出期间锁住外层容器的测量高度高水位，吸收因公式/表格/行内标记瞬时收敛引起的短幅回缩；
 * 当屏幕宽度变化、消息切换、流式结束或发生超大跨度重写时自动重置，避免残留底部空白。
 */
internal class StreamingHeightStabilizerState {
    private var maxHeightPx: Int = 0
    private var lastWidthPx: Int = -1
    private var lastResetKey: Any? = null

    fun stabilize(
        measuredHeightPx: Int,
        maxWidthPx: Int,
        streaming: Boolean,
        resetKey: Any?,
        maxShrinkClampPx: Int,
    ): Int {
        if (!streaming) {
            maxHeightPx = 0
            lastWidthPx = maxWidthPx
            lastResetKey = resetKey
            return measuredHeightPx
        }
        if (resetKey != lastResetKey || (lastWidthPx >= 0 && lastWidthPx != maxWidthPx)) {
            maxHeightPx = measuredHeightPx
            lastWidthPx = maxWidthPx
            lastResetKey = resetKey
            return measuredHeightPx
        }
        lastWidthPx = maxWidthPx
        lastResetKey = resetKey
        if (measuredHeightPx >= maxHeightPx) {
            maxHeightPx = measuredHeightPx
            return measuredHeightPx
        }
        val drop = maxHeightPx - measuredHeightPx
        return if (drop <= maxShrinkClampPx) {
            maxHeightPx
        } else {
            maxHeightPx = measuredHeightPx
            measuredHeightPx
        }
    }
}

@Composable
internal fun Modifier.streamingHeightStabilizer(
    streaming: Boolean,
    resetKey: Any,
    maxShrinkClamp: Dp = 180.dp,
): Modifier {
    val state = remember(resetKey) { StreamingHeightStabilizerState() }
    val maxShrinkPx = with(LocalDensity.current) { maxShrinkClamp.roundToPx() }
    val stabilizer = remember(state, streaming, resetKey, maxShrinkPx) {
        Modifier.layout { measurable, constraints ->
            val placeable = measurable.measure(constraints)
            val stabilizedHeight = state.stabilize(
                measuredHeightPx = placeable.height,
                maxWidthPx = constraints.maxWidth,
                streaming = streaming,
                resetKey = resetKey,
                maxShrinkClampPx = maxShrinkPx,
            ).coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(placeable.width, stabilizedHeight) {
                placeable.placeRelative(0, 0)
            }
        }
    }
    return this.then(stabilizer)
}

/**
 * 流式活跃尾段安全补全：
 * 仅作用于正在逐字增长的 liveTail，自动闭合尚未传完的围栏代码块、块级数学公式、未闭合链接/图片目的地、
 * 自动链接与未闭合行内标记（`**` / `~~` / `` ` `` / `\(`），消除流式期间地址展开后瞬间缩短引发的上下跳动。
 */
internal fun repairStreamingMarkdownTail(tail: String): String {
    if (tail.isEmpty()) return tail
    var inFence = false
    var fenceMarker = ""
    var inDollarMath = false
    var inBracketMath = false
    var inArtifact = false
    var pos = 0
    val len = tail.length
    while (pos < len) {
        val nl = tail.indexOf('\n', pos)
        val end = if (nl < 0) len else nl
        val line = tail.substring(pos, end)
        val trimmed = line.trim()
        if (!inFence) {
            when {
                trimmed.startsWith("```") -> { inFence = true; fenceMarker = "```" }
                trimmed.startsWith("~~~") -> { inFence = true; fenceMarker = "~~~" }
            }
        } else if (trimmed.startsWith(fenceMarker)) {
            inFence = false
            fenceMarker = ""
        }
        if (!inFence) {
            if (trimmed == "$$" || (trimmed.startsWith("$$") && !trimmed.drop(2).contains("$$"))) {
                inDollarMath = !inDollarMath
            } else if (trimmed.startsWith("\\[") && !trimmed.contains("\\]")) {
                inBracketMath = true
            } else if (inBracketMath && trimmed.contains("\\]")) {
                inBracketMath = false
            }
            if (!inArtifact && line.contains("<antArtifact", ignoreCase = true) && line.contains('>') && !line.contains("</antArtifact>", ignoreCase = true)) {
                inArtifact = true
            } else if (inArtifact && line.contains("</antArtifact>", ignoreCase = true)) {
                inArtifact = false
            }
        }
        pos = if (nl < 0) len else nl + 1
    }
    if (inFence) {
        val needsNewline = !tail.endsWith('\n')
        return if (needsNewline) "$tail\n$fenceMarker" else "$tail$fenceMarker"
    }
    if (inDollarMath) {
        return if (tail.endsWith('\n')) "$tail$$" else "$tail\n$$"
    }
    if (inBracketMath) {
        return if (tail.endsWith('\n')) "$tail\\]" else "$tail\n\\]"
    }
    if (inArtifact) {
        return tail
    }
    // 0a. 若末尾正流式输出未闭合的 `<antArtifact ...` 起始标签，暂隐裸 XML 属性，待 `>` 到达后直接转为产物卡
    val cleanTail = INCOMPLETE_ARTIFACT_OPEN_RE.find(tail)?.let { m ->
        val before = tail.substring(0, m.range.first)
        // 确保未处于行内反引号内
        val lineStart = before.lastIndexOf('\n') + 1
        if (before.substring(lineStart).count { it == '`' } % 2 == 0) before else tail
    } ?: tail
    if (cleanTail.isEmpty()) return cleanTail

    // 0b. 优先修复当前活跃段落尾部未闭合的 Markdown 链接/图片地址，防止长文件路径/URL 先换行再坍缩
    val paraSplit = cleanTail.lastIndexOf("\n\n")
    val linkFixedTail = if (paraSplit >= 0) {
        val beforePara = cleanTail.substring(0, paraSplit + 2)
        val activePara = cleanTail.substring(paraSplit + 2)
        val repairedPara = repairTrailingPendingLink(activePara)
        if (repairedPara == activePara) cleanTail else beforePara + repairedPara
    } else {
        repairTrailingPendingLink(cleanTail)
    }

    // 仅对最后一个非空行修复常见未闭合行内格式，避免影响已完成历史行
    val lastNl = linkFixedTail.lastIndexOf('\n')
    val prefix = if (lastNl >= 0) linkFixedTail.substring(0, lastNl + 1) else ""
    val lastLine = if (lastNl >= 0) linkFixedTail.substring(lastNl + 1) else linkFixedTail
    if (lastLine.isBlank()) return linkFixedTail
    var fixed = lastLine
    // 1. 行内代码反引号（单反引号成对检查，忽略围栏行）
    val backticks = fixed.count { it == '`' }
    if (backticks % 2 == 1 && !fixed.trimStart().startsWith("```")) {
        if (fixed.endsWith("`")) {
            // 刚打出起始单个 `，尚未输入代码正文时不补闭合，免得出现空代码底块
            fixed = fixed.dropLast(1)
        } else {
            fixed += "`"
        }
    }
    // 若当前不在行内代码内，继续修复自动链接 `<url...`、粗体 **、删除线 ~~ 与行内公式 \(...\)
    val effectiveBackticks = fixed.count { it == '`' }
    if (effectiveBackticks % 2 == 0) {
        INCOMPLETE_HTML_COMMENT_RE.find(fixed)?.let { match ->
            if (fixed.substring(0, match.range.first).count { it == '`' } % 2 == 0) {
                fixed = fixed.substring(0, match.range.first)
            }
        }
        INCOMPLETE_INLINE_HTML_TAG_RE.find(fixed)?.let { match ->
            if (fixed.substring(0, match.range.first).count { it == '`' } % 2 == 0) {
                fixed = fixed.substring(0, match.range.first)
            }
        }
        if (INCOMPLETE_AUTOLINK_RE.containsMatchIn(fixed)) {
            val match = INCOMPLETE_AUTOLINK_RE.find(fixed)
            if (match != null && fixed.substring(0, match.range.first).count { it == '`' } % 2 == 0) {
                fixed += ">"
            }
        }
        // 统计非行内代码区的 **、~~ 与未闭合 \( 数量
        var inInlineCode = false
        var boldCount = 0
        var strikeCount = 0
        var openInlineMath = 0
        var i = 0
        while (i < fixed.length) {
            val ch = fixed[i]
            if (ch == '`') {
                inInlineCode = !inInlineCode
                i++
                continue
            }
            if (!inInlineCode && i + 1 < fixed.length) {
                if (ch == '*' && fixed[i + 1] == '*') {
                    boldCount++
                    i += 2
                    continue
                }
                if (ch == '~' && fixed[i + 1] == '~') {
                    strikeCount++
                    i += 2
                    continue
                }
                if (ch == '\\' && fixed[i + 1] == '(') {
                    openInlineMath++
                    i += 2
                    continue
                }
                if (ch == '\\' && fixed[i + 1] == ')' && openInlineMath > 0) {
                    openInlineMath--
                    i += 2
                    continue
                }
            }
            i++
        }
        if (openInlineMath > 0) {
            fixed = when {
                fixed.endsWith("\\(") -> fixed.dropLast(2)
                fixed.endsWith("\\") -> "$fixed)"
                else -> "$fixed\\)"
            }
        }
        if (boldCount % 2 == 1) {
            fixed = if (fixed.endsWith("**")) fixed.dropLast(2) else "$fixed**"
        }
        if (strikeCount % 2 == 1) {
            fixed = if (fixed.endsWith("~~")) fixed.dropLast(2) else "$fixed~~"
        }
    }
    return if (fixed == lastLine) linkFixedTail else prefix + fixed
}

@Immutable
internal data class PacedStreamState(
    val visibleText: String,
    val visualStreaming: Boolean,
)

internal const val STREAM_FINISH_DURATION_MS = 180f

internal fun initialStreamReveal(text: String, streaming: Boolean, recorded: Int, globalOffset: Int): Int =
    if (!streaming) text.length else safeCharBoundary(text, (recorded - globalOffset).coerceIn(0, text.length))

/** Finish against a fixed deadline instead of repeatedly reducing the remaining backlog. */
internal fun finishingRevealStep(backlog: Int, dtMs: Float, elapsedMs: Float): Int {
    if (backlog <= 0) return 0
    val remainingMs = STREAM_FINISH_DURATION_MS - elapsedMs
    if (remainingMs <= 0f) return backlog
    return ceil(backlog * dtMs / (remainingMs + dtMs)).toInt().coerceIn(1, backlog)
}

/**
 * 60/120Hz VSync 驱动的流式字符缓动器：
 * - 首次加载已完成历史消息（streaming=false 且无流式进度记录）直接零开销全量直出；
 * - 流式期间按设备刷新率平滑释放积压字符，自动随模型吐字速率自适应变速；
 * - 流式刚结束若仍有少量未释放尾字，进入 ~180ms 冲刺平滑收尾，消除收尾硬跳。
 */
@Composable
internal fun rememberPacedStreamingText(
    sourceId: String,
    fullText: String,
    streaming: Boolean,
    style: String,
    speed: String,
    globalOffset: Int = 0,
    skipMarkdownDestinations: Boolean = true,
    enableHaptics: Boolean = true,
): PacedStreamState {
    val latestFullText by rememberUpdatedState(fullText)
    val latestStreaming by rememberUpdatedState(streaming)
    val latestStyle by rememberUpdatedState(style)
    val latestSpeed by rememberUpdatedState(speed)
    val latestSkipMarkdownDestinations by rememberUpdatedState(skipMarkdownDestinations)
    val latestStreamingHaptics by rememberUpdatedState(enableHaptics && RPrefs.streamingHaptics)
    val haptics = rememberSolbraidHaptics()

    val initialRevealed = remember(sourceId, globalOffset) {
        initialStreamReveal(fullText, streaming, StreamRevealProgressRegistry.maxRevealed(sourceId), globalOffset)
    }

    var revealedLen by remember(sourceId, globalOffset) { mutableIntStateOf(initialRevealed) }
    var everStreamed by remember(sourceId, globalOffset) { mutableStateOf(streaming || initialRevealed < fullText.length) }
    if (streaming && !everStreamed) everStreamed = true

    // 当目标文本被缩短（如重写/回退）或切至直接显示时立即对齐边界
    if (revealedLen > fullText.length) {
        revealedLen = fullText.length
    }
    if (style == STREAM_ANIM_INSTANT || !everStreamed) {
        if (revealedLen != fullText.length) {
            revealedLen = fullText.length
        }
        if (sourceId.isNotBlank() && streaming) {
            StreamRevealProgressRegistry.record(sourceId, globalOffset + fullText.length)
        }
        return PacedStreamState(visibleText = fullText, visualStreaming = streaming)
    }

    val needsAdvance = revealedLen < fullText.length
    val smoother = remember(sourceId, globalOffset) { AdaptiveStreamSmoother(StreamSmoothingConfig.forSpeed(speed)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(sourceId, globalOffset, streaming, needsAdvance, style, speed, lifecycleOwner) {
        if (!needsAdvance) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var lastStepNanos = System.nanoTime()
            var finishingStartedNanos = 0L
            var lastHapticNanos = 0L
            while (true) {
                if (revealedLen >= latestFullText.length) break
                val curStyle = latestStyle
                if (curStyle == STREAM_ANIM_INSTANT) {
                    revealedLen = latestFullText.length
                    StreamRevealProgressRegistry.record(sourceId, globalOffset + revealedLen)
                    break
                }
                val curBeforeWait = revealedLen.coerceAtMost(latestFullText.length)
                // 活跃流式直接以 42ms (~24Hz) 合批推进，替代 120Hz withFrameNanos 空转唤醒；首字零等待，收尾 16ms 顺滑收束。
                if (curBeforeWait > 0) {
                    delay(if (latestStreaming) 42L else 16L)
                }
                val nowNanos = System.nanoTime()
                val stepDtMs = ((nowNanos - lastStepNanos) / 1_000_000f).coerceIn(8f, 48f)
                lastStepNanos = nowNanos
                val target = latestFullText
                val cur = revealedLen.coerceAtMost(target.length)
                val backlog = target.length - cur
                if (backlog <= 0) break
                val nextChar = target.getOrNull(cur)
                val step = if (!latestStreaming) {
                    if (finishingStartedNanos == 0L) finishingStartedNanos = nowNanos
                    finishingRevealStep(backlog, stepDtMs, (nowNanos - finishingStartedNanos) / 1_000_000f)
                } else {
                    smoother.nextStep(
                        backlog = backlog,
                        dtMs = stepDtMs,
                        config = StreamSmoothingConfig.forSpeed(latestSpeed),
                        style = curStyle,
                        nextChar = nextChar,
                    )
                }
                if (step <= 0) continue
                val nextLen = if (latestSkipMarkdownDestinations) {
                    advancePacedRevealIndex(target, cur, step)
                } else {
                    safeCharBoundary(target, cur + step)
                }
                if (nextLen != revealedLen) {
                    val advanced = nextLen > revealedLen
                    revealedLen = nextLen
                    StreamRevealProgressRegistry.record(sourceId, globalOffset + nextLen)
                    if (advanced && latestStreaming) {
                        SmartRefreshRateController.notifyStreamingBurst()
                        if (latestStreamingHaptics && nowNanos - lastHapticNanos >= 36_000_000L) {
                            lastHapticNanos = nowNanos
                            haptics.streamTick()
                        }
                    }
                }
            }
        }
    }

    val safeLen = safeCharBoundary(fullText, revealedLen)
    val visible = if (safeLen >= fullText.length) fullText else fullText.substring(0, safeLen)
    val visualActive = streaming || safeLen < fullText.length
    return PacedStreamState(visibleText = visible, visualStreaming = visualActive)
}

private data class RevealSpan(
    val start: Int,
    val end: Int,
    val startNanos: Long,
)

private const val STREAM_CURSOR_INLINE_ID = "solbraid_stream_cursor"
private const val STREAM_INITIAL_FADE_MAX_CHARS = 16

/**
 * 计算流式尾部文本真正需要淡入的新增字符区间：
 * - 常规单调追加（或尾部 <= 4 字符 Markdown 闭合收敛）：仅淡入公共前缀之后的新增尾字；
 * - 块冻结切分/列表回收导致新段整体挂载且已有较长内容（>16 字）：返回 null，保持常亮，严禁整段闪白重淡入。
 */
internal fun computeStreamingRevealDelta(prevText: String, curText: String, streaming: Boolean): IntRange? {
    if (!streaming || curText.isEmpty() || curText == prevText) return null
    val limit = minOf(prevText.length, curText.length)
    var common = 0
    while (common < limit && prevText[common] == curText[common]) common++
    // 常规增量追加（允许最多 4 字符尾部 Markdown 语法闭合收敛，例如 `**` / `` ` ``）
    if (prevText.isNotEmpty() && curText.length > prevText.length && common >= (prevText.length - 4).coerceAtLeast(0)) {
        return common until curText.length
    }
    // 段落刚起步且尚未积累大量文字时，仅淡入首段短字，避免切块后长段落整块重播
    if (prevText.isEmpty() && curText.length <= STREAM_INITIAL_FADE_MAX_CHARS) {
        return 0 until curText.length
    }
    // 若前缀完全替换（例如冻结块剥离了前一段），仅当剩余新尾段很短时做轻淡入
    if (common == 0 && curText.length <= STREAM_INITIAL_FADE_MAX_CHARS) {
        return 0 until curText.length
    }
    return null
}

/**
 * 渲染空间尾部流式动效文本组件：
 * 直接基于已排版的 `AnnotatedString` 字符增量记录独立淡入时间轴，
 * 完整保留粗体/斜体/行内代码/数学公式/超链接样式，同时支持 6 种差异化流式动效与行内基线对齐 GPU 光标。
 */
@Composable
internal fun StreamingTailText(
    annotated: AnnotatedString,
    style: String,
    baseColor: Color,
    textStyle: TextStyle,
    streaming: Boolean,
    effectKey: Any,
    modifier: Modifier = Modifier,
    fontWeight: FontWeight? = null,
    overrideTextColor: Color? = null,
) {
    val accentColor = G.accent
    val darkTheme = G.dark
    val adjustedTextStyle = remember(textStyle) { textStyle.withInlinePillLineHeight() }
    val baseSp = if (adjustedTextStyle.fontSize.value > 0f) adjustedTextStyle.fontSize.value else 15f
    val pillSpec = rememberInlinePillDrawSpec(baseFontSizeSp = baseSp, overrideTextColor = overrideTextColor)
    val hasPills = remember(annotated) { annotated.getStringAnnotations(INLINE_PILL_TAG, 0, annotated.length).isNotEmpty() }
    val spans = remember(effectKey, style) { ArrayDeque<RevealSpan>() }
    val layoutRef = remember(effectKey, style) { object { var value: TextLayoutResult? = null } }
    var prevText by remember(effectKey, style) {
        mutableStateOf(if (streaming && annotated.length <= STREAM_INITIAL_FADE_MAX_CHARS) "" else annotated.text)
    }
    var spanActivationTick by remember(effectKey, style) { mutableIntStateOf(0) }
    var hasActiveSpans by remember(effectKey, style) { mutableStateOf(false) }
    var frameClockNanos by remember(effectKey, style) { mutableLongStateOf(0L) }

    val fadeDurationMs = when (style) {
        STREAM_ANIM_TYPEWRITER -> 115f
        STREAM_ANIM_SMOOTH_FADE -> 310f
        STREAM_ANIM_LUMINOUS_SWEEP -> 390f
        STREAM_ANIM_INK_BLOOM -> 440f
        STREAM_ANIM_BLUR_SLIDE -> 320f
        else -> 0f
    }
    val fadeDurationNanos = (fadeDurationMs * 1_000_000f).toLong()

    // 仅对真正新追加的尾部增量字符施加淡入 Span；若发生冻结切块/前缀收敛，绝不把已显示的整段文字重置为透明重播
    val curText = annotated.text
    val curLen = curText.length
    if (!streaming && spans.isEmpty()) {
        prevText = curText
    } else if (curText != prevText) {
        val delta = if (fadeDurationNanos > 0L) computeStreamingRevealDelta(prevText, curText, streaming) else null
        if (delta != null && delta.first <= delta.last) {
            while (spans.isNotEmpty() && spans.last().start >= curLen) spans.removeLast()
            val tailSpan = spans.lastOrNull()
            if (tailSpan != null && tailSpan.end > curLen) {
                spans.removeLast()
                spans.addLast(tailSpan.copy(end = curLen))
            }
            val now = System.nanoTime()
            val wasEmpty = spans.isEmpty()
            val start = delta.first
            val end = delta.last + 1
            val last = spans.lastOrNull()
            if (last != null && last.end == start && (now - last.startNanos) < 10_000_000L) {
                spans.removeLast()
                spans.addLast(RevealSpan(last.start, end, last.startNanos))
            } else {
                spans.addLast(RevealSpan(start, end, now))
                while (spans.size > 28) spans.removeFirst()
            }
            if (wasEmpty) {
                hasActiveSpans = true
                spanActivationTick++
                frameClockNanos = now
            }
        } else {
            val limit = minOf(prevText.length, curLen)
            var common = 0
            while (common < limit && prevText[common] == curText[common]) common++
            if (common < (prevText.length - 4).coerceAtLeast(0)) {
                spans.clear()
                hasActiveSpans = false
            } else {
                while (spans.isNotEmpty() && spans.last().start >= curLen) spans.removeLast()
                val tailSpan = spans.lastOrNull()
                if (tailSpan != null && tailSpan.end > curLen) {
                    spans.removeLast()
                    spans.addLast(tailSpan.copy(end = curLen))
                }
                if (spans.isEmpty()) hasActiveSpans = false
            }
        }
        prevText = curText
    }

    val revealLifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(effectKey, style, spanActivationTick, revealLifecycleOwner) {
        if (fadeDurationNanos <= 0L || spans.isEmpty()) {
            hasActiveSpans = false
            return@LaunchedEffect
        }
        hasActiveSpans = true
        revealLifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (spans.isNotEmpty()) {
                delay(SmartRefreshRateController.currentRevealStepMs())
                val monoNow = System.nanoTime()
                while (spans.isNotEmpty() && (monoNow - spans.first().startNanos) >= fadeDurationNanos) {
                    spans.removeFirst()
                }
                frameClockNanos = monoNow
                if (spans.isEmpty()) break
            }
        }
        if (spans.isEmpty()) hasActiveSpans = false
    }

    // 上浮：仅在新块刚起步（短文本）出现在活跃流式尾部时执行一次极轻量 GPU 上浮滑入，避免切块后长段整体抖动
    val entryLift = remember(effectKey, style) {
        androidx.compose.animation.core.Animatable(
            if (streaming && style == STREAM_ANIM_BLUR_SLIDE && annotated.length <= STREAM_INITIAL_FADE_MAX_CHARS) 1f else 0f,
        )
    }
    LaunchedEffect(effectKey, style) {
        if (entryLift.value > 0f) {
            entryLift.animateTo(0f, tween(durationMillis = 220, easing = FastOutSlowInEasing))
        }
    }

    // 文本与布局仅随内容/流式态变化更新；动画时钟完全下沉至 GPU 绘制阶段，逐帧 0 次 AnnotatedString 拷贝、0 次 Text 重组。
    val displayText = remember(annotated, streaming) {
        if (!streaming) {
            annotated
        } else {
            buildAnnotatedString {
                append(annotated)
                appendInlineContent(STREAM_CURSOR_INLINE_ID, "\u200B")
            }
        }
    }

    val inlineContent = remember(streaming, style, baseColor, accentColor) {
        if (!streaming) {
            emptyMap()
        } else {
            val widthSp = when (style) {
                STREAM_ANIM_BLUR_SLIDE -> 24.sp
                STREAM_ANIM_TYPEWRITER -> 10.sp
                STREAM_ANIM_LUMINOUS_SWEEP -> 11.sp
                STREAM_ANIM_INK_BLOOM -> 14.sp
                STREAM_ANIM_INSTANT -> 9.sp
                else -> 13.sp
            }
            val heightSp = when (style) {
                STREAM_ANIM_TYPEWRITER, STREAM_ANIM_LUMINOUS_SWEEP -> 17.sp
                else -> 14.sp
            }
            mapOf(
                STREAM_CURSOR_INLINE_ID to InlineTextContent(
                    Placeholder(
                        width = widthSp,
                        height = heightSp,
                        placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
                    ),
                ) {
                    StreamingInlineCursor(style = style, inkColor = baseColor, accentColor = accentColor)
                },
            )
        }
    }

    val drawRevealModifier = modifier
        .graphicsLayer {
            compositingStrategy = if (hasActiveSpans) CompositingStrategy.Offscreen else CompositingStrategy.Auto
            if (style == STREAM_ANIM_BLUR_SLIDE) {
                val p = entryLift.value
                translationY = p * 5.dp.toPx()
                alpha = 1f - p * 0.25f
            }
        }
        .drawWithContent {
            val pillLayout = layoutRef.value
            if (hasPills && pillLayout != null) {
                drawInlinePills(pillLayout, annotated, pillSpec)
            }
            drawContent()
            if (!hasActiveSpans || fadeDurationNanos <= 0L) return@drawWithContent
            val tickNanos = frameClockNanos
            val layout = layoutRef.value ?: return@drawWithContent
            val contentLen = minOf(annotated.length, layout.layoutInput.text.length)
            if (contentLen <= 0 || layout.lineCount <= 0) return@drawWithContent
            val textStr = annotated.text
            for (sp in spans) {
                val s = safeCharBoundary(textStr, sp.start).coerceIn(0, contentLen)
                val e = safeCharBoundary(textStr, sp.end).coerceIn(s, contentLen)
                if (s >= e) continue
                val rawT = ((tickNanos - sp.startNanos).toFloat() / fadeDurationNanos.toFloat()).coerceIn(0f, 1f)
                val ease = FastOutSlowInEasing.transform(rawT)
                val targetAlpha: Float
                val glowAlpha: Float
                when (style) {
                    STREAM_ANIM_SMOOTH_FADE -> {
                        targetAlpha = 0.08f + 0.92f * ease
                        glowAlpha = 0f
                    }
                    STREAM_ANIM_TYPEWRITER -> {
                        targetAlpha = 0.55f + 0.45f * ease
                        glowAlpha = (1f - ease) * (if (darkTheme) 0.16f else 0.10f)
                    }
                    STREAM_ANIM_LUMINOUS_SWEEP -> {
                        targetAlpha = 0.25f + 0.75f * ease
                        glowAlpha = (1f - ease) * (if (darkTheme) 0.20f else 0.14f)
                    }
                    STREAM_ANIM_INK_BLOOM -> {
                        targetAlpha = 0.14f + 0.86f * ease
                        glowAlpha = (1f - ease) * (1f - ease) * (if (darkTheme) 0.16f else 0.11f)
                    }
                    STREAM_ANIM_BLUR_SLIDE -> {
                        targetAlpha = 0.10f + 0.90f * ease
                        glowAlpha = 0f
                    }
                    else -> {
                        targetAlpha = 1f
                        glowAlpha = 0f
                    }
                }
                val eraseAlpha = (1f - targetAlpha).coerceIn(0f, 1f)
                if (eraseAlpha <= 0.004f && glowAlpha <= 0.008f) continue
                val firstLine = layout.getLineForOffset(s).coerceIn(0, layout.lineCount - 1)
                val lastLine = layout.getLineForOffset((e - 1).coerceAtLeast(s)).coerceIn(firstLine, layout.lineCount - 1)
                for (line in firstLine..lastLine) {
                    val lineStart = maxOf(s, layout.getLineStart(line))
                    val lineEnd = minOf(e, layout.getLineEnd(line, visibleEnd = true))
                    if (lineStart >= lineEnd || lineStart >= contentLen) continue
                    val startBox = layout.getBoundingBox(lineStart)
                    val endBox = layout.getBoundingBox((lineEnd - 1).coerceIn(lineStart, contentLen - 1))
                    val left = minOf(startBox.left, endBox.left).coerceAtLeast(0f)
                    val right = maxOf(startBox.right, endBox.right).coerceAtMost(size.width)
                    val top = layout.getLineTop(line)
                    val bottom = layout.getLineBottom(line)
                    val rectW = right - left
                    val rectH = bottom - top
                    if (rectW <= 0.5f || rectH <= 0.5f) continue
                    // BlendMode.DstOut 在区域外 alpha_src=0 为恒等变换，区域内按 targetAlpha 精确淡入新增字形
                    if (eraseAlpha > 0.004f) {
                        drawRect(
                            color = Color.Black.copy(alpha = eraseAlpha),
                            topLeft = Offset(left, top),
                            size = Size(rectW, rectH),
                            blendMode = BlendMode.DstOut,
                        )
                    }
                    if (glowAlpha > 0.008f) {
                        drawRoundRect(
                            color = accentColor.copy(alpha = glowAlpha),
                            topLeft = Offset(left, top + 1f),
                            size = Size(rectW, (rectH - 2f).coerceAtLeast(1f)),
                            cornerRadius = CornerRadius(4f, 4f),
                        )
                    }
                }
            }
        }

    Text(
        text = displayText,
        inlineContent = inlineContent,
        style = adjustedTextStyle,
        color = baseColor,
        fontWeight = fontWeight,
        onTextLayout = { layoutRef.value = it },
        modifier = drawRevealModifier,
    )
}

/** 纯 GPU 绘制阶段驱动的行内流式光标（30 FPS 独立慢速频道，在页持续运行、离开页面自动 0 FPS，全程 0 次重组）。 */
@Composable
internal fun StreamingInlineCursor(
    style: String,
    inkColor: Color,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    val animateNow = rememberAmbientAnimationActive(active = true)
    val clockMs = if (animateNow) {
        rememberAmbientElapsedMsState(smoothMotion = false, active = true)
    } else {
        null
    }
    when (style) {
        STREAM_ANIM_TYPEWRITER -> {
            Canvas(modifier.fillMaxSize()) {
                val blink = if (clockMs != null) {
                    val p = AmbientAnimationClock.phaseOf(clockMs.value, 900)
                    when {
                        p < 0.467f -> 1f
                        p < 0.556f -> 1f - ((p - 0.467f) / 0.089f) * 0.88f
                        p < 0.911f -> 0.12f
                        else -> 0.12f + ((p - 0.911f) / 0.089f) * 0.88f
                    }.coerceIn(0.12f, 1f)
                } else {
                    0.85f
                }
                val barW = (size.width * 0.44f).coerceIn(2.2.dp.toPx(), 5.dp.toPx())
                val barH = (size.height * 0.88f).coerceAtLeast(10.dp.toPx())
                val x = (size.width - barW) * 0.45f
                val y = (size.height - barH) * 0.5f
                drawRoundRect(
                    color = accentColor.copy(alpha = blink),
                    topLeft = Offset(x, y),
                    size = Size(barW, barH),
                    cornerRadius = CornerRadius(1.2.dp.toPx()),
                )
            }
        }
        STREAM_ANIM_LUMINOUS_SWEEP -> {
            Canvas(modifier.fillMaxSize()) {
                val p = if (clockMs != null) AmbientAnimationClock.breathOf(clockMs.value, 1840) else 0.5f
                val cx = size.width * 0.52f
                val h = size.height * 0.92f
                val topY = (size.height - h) * 0.5f
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(accentColor.copy(alpha = 0.40f * (0.6f + 0.4f * p)), Color.Transparent),
                        center = Offset(cx, size.height * 0.5f),
                        radius = size.minDimension * 0.65f,
                    ),
                    radius = size.minDimension * 0.65f,
                    center = Offset(cx, size.height * 0.5f),
                )
                val needleW = 2.dp.toPx()
                drawRoundRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            accentColor.copy(alpha = 0.25f),
                            accentColor.copy(alpha = 0.85f + 0.15f * p),
                            accentColor.copy(alpha = 0.25f),
                        ),
                        startY = topY,
                        endY = topY + h,
                    ),
                    topLeft = Offset(cx - needleW / 2f, topY),
                    size = Size(needleW, h),
                    cornerRadius = CornerRadius(needleW / 2f),
                )
            }
        }
        STREAM_ANIM_INK_BLOOM -> {
            val coreBase = remember(inkColor, accentColor) { lerp(inkColor, accentColor, 0.58f) }
            Canvas(modifier.fillMaxSize()) {
                val p = if (clockMs != null) AmbientAnimationClock.breathOf(clockMs.value, 2300) else 0.5f
                val center = Offset(size.width * 0.55f, size.height * 0.54f)
                val coreR = (2.3f + 0.55f * p).dp.toPx()
                val haloR = (4.2f + 1.8f * p).dp.toPx()
                drawCircle(
                    color = accentColor.copy(alpha = 0.22f * (1f - p * 0.45f)),
                    radius = haloR,
                    center = center,
                )
                drawCircle(
                    color = coreBase.copy(alpha = 0.72f + 0.28f * p),
                    radius = coreR,
                    center = center,
                )
            }
        }
        STREAM_ANIM_BLUR_SLIDE -> {
            Canvas(modifier.fillMaxSize()) {
                val r = 1.85.dp.toPx()
                val gap = 5.4.dp.toPx()
                val startX = (size.width - gap * 2f) * 0.5f + 1.dp.toPx()
                val baseY = size.height * 0.58f
                val amp = 2.1.dp.toPx()
                if (clockMs != null) {
                    val wave = AmbientAnimationClock.phaseOf(clockMs.value, 960) * (2.0 * PI).toFloat()
                    for (i in 0 until 3) {
                        val phase = wave - i * 0.85f
                        val dy = -sin(phase).coerceAtLeast(0f) * amp
                        val alpha = 0.38f + 0.62f * ((cos(phase - PI.toFloat() / 2f) + 1f) * 0.5f)
                        drawCircle(
                            color = accentColor.copy(alpha = alpha),
                            radius = r,
                            center = Offset(startX + i * gap, baseY + dy),
                        )
                    }
                } else {
                    for (i in 0 until 3) {
                        drawCircle(
                            color = accentColor.copy(alpha = 0.72f),
                            radius = r,
                            center = Offset(startX + i * gap, baseY),
                        )
                    }
                }
            }
        }
        STREAM_ANIM_INSTANT -> {
            Canvas(modifier.fillMaxSize()) {
                val pulse = if (clockMs != null) 0.45f + 0.50f * AmbientAnimationClock.breathOf(clockMs.value, 1440) else 0.78f
                drawCircle(
                    color = accentColor.copy(alpha = pulse),
                    radius = 2.1.dp.toPx(),
                    center = Offset(size.width * 0.58f, size.height * 0.55f),
                )
            }
        }
        else -> {
            // smooth_fade：柔光呼吸圆点
            Canvas(modifier.fillMaxSize()) {
                val p = if (clockMs != null) AmbientAnimationClock.breathOf(clockMs.value, 2040) else 0.5f
                val center = Offset(size.width * 0.55f, size.height * 0.54f)
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(accentColor.copy(alpha = 0.34f * (0.55f + 0.45f * p)), Color.Transparent),
                        center = center,
                        radius = 5.6.dp.toPx(),
                    ),
                    radius = 5.6.dp.toPx(),
                    center = center,
                )
                drawCircle(
                    color = accentColor.copy(alpha = 0.72f + 0.28f * p),
                    radius = (2.5f + 0.45f * p).dp.toPx(),
                    center = center,
                )
            }
        }
    }
}

private val STREAM_PREVIEW_CHUNKS = listOf(
    "正在分析 ",
    "**流式输出链路**，",
    "已完成三项关键优化：\n\n",
    "- **首字直通**：取消新消息首个增量的人为等待，",
    "同时将合帧降至 `24ms`\n",
    "- **块级冻结**：历史段落命中 `LRU` 缓存，",
    "仅重排版活跃尾部\n",
    "- **VSync 缓动**：按屏幕刷新率平滑释放分包，",
    "消除卡顿与跳行。",
)

/** 常规设置页内嵌实时流式动效沙盒预览卡：模拟真实 SSE 分包到达，支持切换动效/流速即刻重播对比。 */
@Composable
fun StreamingAnimationPreviewCard(
    style: String,
    speed: String,
    modifier: Modifier = Modifier,
) {
    var replayEpoch by remember { mutableIntStateOf(0) }
    var arrivedText by remember(style, speed, replayEpoch) { mutableStateOf("") }
    var isStreaming by remember(style, speed, replayEpoch) { mutableStateOf(true) }
    val previewSourceId = remember(style, speed, replayEpoch) { "preview-$style-$speed-$replayEpoch" }

    val previewLifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(style, speed, replayEpoch, previewLifecycleOwner) {
        previewLifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            StreamRevealProgressRegistry.clear(previewSourceId)
            val sb = StringBuilder()
            while (true) {
                sb.setLength(0)
                arrivedText = ""
                isStreaming = true
                StreamRevealProgressRegistry.clear(previewSourceId)
                delay(180L)
                for ((idx, chunk) in STREAM_PREVIEW_CHUNKS.withIndex()) {
                    sb.append(chunk)
                    arrivedText = sb.toString()
                    val burstDelay = when {
                        style == STREAM_ANIM_INSTANT -> 165L
                        idx % 3 == 0 -> 150L
                        else -> 95L
                    }
                    delay(burstDelay)
                }
                isStreaming = false
                delay(2200L)
                // 循环重播时更换内部 sourceId 清理已揭示记录，确保完整展示下一轮动效
                replayEpoch++
                break
            }
        }
    }

    val paced = rememberPacedStreamingText(
        sourceId = previewSourceId,
        fullText = arrivedText,
        streaming = isStreaming,
        style = style,
        speed = speed,
        enableHaptics = false,
    )
    val option = remember(style) {
        STREAM_ANIMATION_OPTIONS.firstOrNull { it.id == style } ?: STREAM_ANIMATION_OPTIONS.first()
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = D.shape(12.dp),
        color = G.surfaceSubtle.copy(alpha = if (G.dark) 0.56f else 0.72f),
        border = BorderStroke(D.borderWidth, G.border),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(GaliaisIcons.Sparkles, contentDescription = null, tint = G.accent, modifier = Modifier.size(13.dp))
                Text(
                    "实时预览",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = G.ink,
                )
                TagPill(option.title, fg = G.accent, bg = G.accentContainer)
                Box(Modifier.weight(1f))
                Row(
                    modifier = Modifier
                        .clip(D.shape(6.dp))
                        .background(G.surface)
                        .clickable { replayEpoch++ }
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(GaliaisIcons.Refresh, contentDescription = "重播预览", tint = G.inkMuted, modifier = Modifier.size(11.dp))
                    Text("重播", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 156.dp),
            ) {
                if (paced.visibleText.isNotEmpty()) {
                    Markdown(
                        text = paced.visibleText,
                        compact = true,
                        sourceItemId = previewSourceId,
                        streaming = paced.visualStreaming,
                        streamStyleOverride = style,
                    )
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TypingWaveDots(G.accent, dotSize = 4.5.dp)
                        Text("正在生成…", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    }
                }
            }
        }
    }
}
