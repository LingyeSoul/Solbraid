package com.galiais.agent.ui

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import android.content.ClipData
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import com.galiais.agent.engine.STREAM_ANIM_SMOOTH_FADE
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.engine.ArtifactKind
import com.galiais.agent.engine.ChatArtifact
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.FileDiff
import com.galiais.agent.engine.MessageSegment
import com.galiais.agent.engine.MessageImage
import com.galiais.agent.engine.splitMessageSegments
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.Image as MdImage
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.Parser

private val markdownParsers = ThreadLocal.withInitial {
    Parser.builder().extensions(listOf(TablesExtension.create(), StrikethroughExtension.create())).build()
}
private val parser: Parser get() = markdownParsers.get()!!

/** Local Markdown links are routed by the chat screen to the file browser. */
val LocalFileLinkHandler = staticCompositionLocalOf<((path: String, lineSpec: String?) -> Unit)?> { null }

/** Solbraid session links (`sb://s/<eng>/<id>` or `solbraid://session/<engine>/<id>`) are routed in-app to the target conversation. */
val LocalSessionLinkHandler = staticCompositionLocalOf<((ConversationKey) -> Unit)?> { null }
/** Optional lookup from a session key (including short prefix keys) to its display title for compact inline chips. */
val LocalSessionTitleResolver = staticCompositionLocalOf<((ConversationKey) -> String?)?> { null }

/** 识别 GFM 任务列表项前缀 `[ ] ` / `[x] ` / `[X] `，返回 `(checked, prefixLength)`。 */
internal fun extractTaskListMarker(item: ListItem): Pair<Boolean, Int>? {
    val para = item.firstChild as? Paragraph ?: return null
    val firstText = para.firstChild as? org.commonmark.node.Text ?: return null
    val lit = firstText.literal ?: return null
    return when {
        lit.startsWith("[ ] ") -> false to 4
        lit.startsWith("[x] ", ignoreCase = true) -> true to 4
        lit == "[ ]" -> false to 3
        lit.equals("[x]", ignoreCase = true) -> true to 3
        else -> null
    }
}

private fun Node.children(): List<Node> = generateSequence(firstChild) { it.next }.toList()

private data class ParsedMarkdownCacheKey(val markdown: String, val renderMath: Boolean)
internal data class ParsedMarkdownDoc(val document: Node, val protectedMath: ProtectedMarkdown)

private val parsedMarkdownDocCache = LinkedHashMap<ParsedMarkdownCacheKey, ParsedMarkdownDoc>(128, 0.75f, true)
private var parsedMarkdownCacheChars = 0

internal fun peekParsedMarkdownCache(markdown: String, renderMath: Boolean = true): ParsedMarkdownDoc? {
    if (markdown.length > 64_000) return null
    return synchronized(parsedMarkdownDocCache) { parsedMarkdownDocCache[ParsedMarkdownCacheKey(markdown, renderMath)] }
}

internal fun parseMarkdownDoc(markdown: String, renderMath: Boolean): ParsedMarkdownDoc {
    val safeLen = if (markdown.length > MarkdownGuards.MAX_SINGLE_DOC_CHARS) {
        markdown.take(MarkdownGuards.MAX_SINGLE_DOC_CHARS) + "\n\n…（内容过长，已安全截断渲染）"
    } else markdown
    val safeDepth = MarkdownGuards.sanitizeMarkdownNesting(safeLen)
    val protected = protectMathInMarkdown(safeDepth, enabled = renderMath)
    val normalized = normalizeCjkEmphasisBoundaries(protected.markdown)
    return ParsedMarkdownDoc(parser.parse(normalized), protected)
}

private const val INLINE_FRAGMENT_SENTINEL = "\uE005 "

/**
 * 强制将单行内联 HTML/Markdown 片段解析为 Paragraph（防止以 `<ul>`/`<p>`/`<div>` 开头时被 CommonMark 吞为无子节点的 HtmlBlock）。
 */
internal fun parseInlineMarkdownFragment(fragment: String, renderMath: Boolean): Pair<Node, ProtectedMarkdown> {
    val normalized = fragment.replace(Regex("""\r?\n"""), " ").trim()
    if (normalized.isEmpty()) return Paragraph() to ProtectedMarkdown("", emptyList())
    val protected = protectMathInMarkdown(normalized, enabled = renderMath)
    val emphasisFixed = normalizeCjkEmphasisBoundaries(protected.markdown)
    val doc = parser.parse(INLINE_FRAGMENT_SENTINEL + emphasisFixed)
    val para = (doc.firstChild as? Paragraph) ?: Paragraph()
    val firstText = para.firstChild as? org.commonmark.node.Text
    if (firstText != null && firstText.literal.startsWith(INLINE_FRAGMENT_SENTINEL)) {
        val rest = firstText.literal.removePrefix(INLINE_FRAGMENT_SENTINEL)
        if (rest.isEmpty()) firstText.unlink() else firstText.literal = rest
    }
    return para to protected
}

internal fun parseMarkdownCached(markdown: String, renderMath: Boolean, streaming: Boolean): ParsedMarkdownDoc {
    if (streaming || markdown.length > 64_000) return parseMarkdownDoc(markdown, renderMath)
    val key = ParsedMarkdownCacheKey(markdown, renderMath)
    synchronized(parsedMarkdownDocCache) {
        parsedMarkdownDocCache[key]?.let { return it }
    }
    val parsed = parseMarkdownDoc(markdown, renderMath)
    synchronized(parsedMarkdownDocCache) {
        if (parsedMarkdownDocCache.put(key, parsed) == null) parsedMarkdownCacheChars += markdown.length
        while (parsedMarkdownDocCache.size > 256 || parsedMarkdownCacheChars > 2 * 1024 * 1024) {
            val oldest = parsedMarkdownDocCache.entries.iterator()
            parsedMarkdownCacheChars -= oldest.next().key.markdown.length
            oldest.remove()
        }
    }
    return parsed
}

@Composable
private fun OptionalSelectionContainer(
    enabled: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (enabled) SelectionContainer(modifier = modifier, content = content) else content()
}

/** Compose 原生 Markdown 渲染：支持块级增量冻结、流式未闭合语法修复、6 种流式输出动效、标题、列表、Callout 引用、语法高亮代码块、表格、Diff、可排序 CSV、行内/块级数学公式及离线交互可视化组件。 */
@Composable
fun Markdown(
    text: String,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    sourceItemId: String = "",
    streaming: Boolean = false,
    overrideTextColor: Color? = null,
    onOpenArtifact: ((ChatArtifact) -> Unit)? = null,
    streamStyleOverride: String? = null,
) {
    var selectedImage by remember(sourceItemId) { mutableStateOf<MessageImage?>(null) }
    val openImage: (MessageImage) -> Unit = remember(sourceItemId) { { selectedImage = it } }
    CompositionLocalProvider(LocalMarkdownImagePreview provides openImage) {
        MarkdownContent(text, modifier, compact, sourceItemId, streaming, overrideTextColor, onOpenArtifact, streamStyleOverride)
    }
    selectedImage?.let { MessageImagePreview(it) { selectedImage = null } }
}

@Composable
private fun MarkdownContent(
    text: String,
    modifier: Modifier,
    compact: Boolean,
    sourceItemId: String,
    streaming: Boolean,
    overrideTextColor: Color?,
    onOpenArtifact: ((ChatArtifact) -> Unit)?,
    streamStyleOverride: String?,
) {
    val effectiveStreamStyle = streamStyleOverride ?: RPrefs.streamAnimationStyle
    // 一旦进入过流式分块树，流式结束后继续沿用同一分块 Column，仅将尾块 streaming 切换为 false，
    // 彻底杜绝流式结束时整棵分块树被另一份全量 MarkdownBody 替换导致的重排/占位闪烁。
    var everStreamed by remember(sourceItemId) { mutableStateOf(streaming) }
    if (streaming && !everStreamed) everStreamed = true
    if (everStreamed) {
        val stabilizedModifier = modifier.streamingHeightStabilizer(
            streaming = streaming,
            resetKey = sourceItemId,
        )
        val splitMemo = remember(sourceItemId) { StreamingMarkdownSplitMemo() }
        val split = remember(text, splitMemo) { splitMemo.split(text) }
        val tailMarkdown = remember(split.liveTail, streaming) {
            if (streaming) repairStreamingMarkdownTail(split.liveTail) else split.liveTail
        }
        Column(stabilizedModifier, verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 9.dp)) {
            split.frozenBlocks.forEachIndexed { blockIdx, blockText ->
                key("fb-$blockIdx") {
                    MarkdownBody(
                        text = blockText,
                        compact = compact,
                        sourceItemId = "$sourceItemId:fb$blockIdx",
                        streaming = false,
                        overrideTextColor = overrideTextColor,
                        onOpenArtifact = onOpenArtifact,
                        streamStyle = effectiveStreamStyle,
                    )
                }
            }
            if (tailMarkdown.isNotEmpty()) {
                key("stream_tail") {
                    MarkdownBody(
                        text = tailMarkdown,
                        compact = compact,
                        sourceItemId = "$sourceItemId:tail",
                        streaming = streaming,
                        overrideTextColor = overrideTextColor,
                        onOpenArtifact = onOpenArtifact,
                        streamStyle = effectiveStreamStyle,
                        tailEffectKey = "$sourceItemId:tail",
                    )
                }
            }
        }
        return
    }
    MarkdownBody(
        text = text,
        modifier = modifier,
        compact = compact,
        sourceItemId = sourceItemId,
        streaming = false,
        overrideTextColor = overrideTextColor,
        onOpenArtifact = onOpenArtifact,
        streamStyle = effectiveStreamStyle,
    )
}

@Composable
private fun MarkdownBody(
    text: String,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    sourceItemId: String = "",
    streaming: Boolean = false,
    overrideTextColor: Color? = null,
    onOpenArtifact: ((ChatArtifact) -> Unit)? = null,
    streamStyle: String = STREAM_ANIM_SMOOTH_FADE,
    tailEffectKey: String = sourceItemId,
) {
    val prefs = RPrefs
    val syncSegments = remember(sourceItemId, text, streaming) {
        when {
            !text.contains("<antArtifact", ignoreCase = true) && !text.contains("<svg", ignoreCase = true) ->
                listOf(MessageSegment.Text(text))
            text.length <= 16_000 -> splitMessageSegments(sourceItemId, text, streaming)
            else -> null
        }
    }
    val segments = syncSegments ?: rememberRetainedBackgroundValue(
        listOf(MessageSegment.Text(text)),
        sourceItemId,
        text,
        streaming,
    ) { splitMessageSegments(sourceItemId, text, streaming) }.value
    Column(modifier, verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 9.dp)) {
        segments.forEachIndexed { segIdx, seg ->
            val isLastSegment = segIdx == segments.lastIndex
            when (seg) {
                is MessageSegment.Artifact -> {
                    if (!compact && prefs.inlineVisualArtifacts && seg.artifact.kind == ArtifactKind.CSV && !seg.artifact.streaming) {
                        InlineCsvTableCard(
                            csvText = seg.artifact.content,
                            onOpenStudio = onOpenArtifact?.let { open -> { open(seg.artifact) } },
                        )
                    } else if (!compact && prefs.inlineVisualArtifacts && seg.artifact.kind != ArtifactKind.CODE && seg.artifact.kind != ArtifactKind.MARKDOWN) {
                        InlineVisualArtifactCard(artifact = seg.artifact, onOpenStudio = onOpenArtifact)
                    } else if (onOpenArtifact != null) {
                        InlineArtifactCard(artifact = seg.artifact, onOpen = onOpenArtifact)
                    } else {
                        CodeBlock(
                            code = seg.artifact.content,
                            language = seg.artifact.language,
                            streaming = streaming && isLastSegment,
                            streamStyle = streamStyle,
                        )
                    }
                }
                is MessageSegment.Text -> {
                    val renderMath = prefs.renderMathFormulas
                    val segIdentity = "$sourceItemId:$segIdx"
                    val lastValidParsedRef = remember(segIdentity) { object { var value: ParsedMarkdownDoc? = null } }
                    val syncParsed = remember(seg.markdown, renderMath, streaming) {
                        when {
                            !streaming -> peekParsedMarkdownCache(seg.markdown, renderMath)
                                ?: if (seg.markdown.length <= 6_000) parseMarkdownCached(seg.markdown, renderMath, false) else null
                            seg.markdown.length <= 6_000 -> parseMarkdownCached(seg.markdown, renderMath, true)
                            else -> null
                        }
                    }
                    if (syncParsed != null) {
                        lastValidParsedRef.value = syncParsed
                    }
                    val asyncParsed = rememberRetainedBackgroundValue<ParsedMarkdownDoc?>(
                        lastValidParsedRef.value,
                        segIdentity,
                        syncParsed == null,
                        if (syncParsed == null) seg.markdown else null,
                        renderMath,
                        streaming,
                    ) {
                        if (syncParsed != null) syncParsed else parseMarkdownCached(seg.markdown, renderMath, streaming)
                    }.value
                    if (asyncParsed != null) {
                        lastValidParsedRef.value = asyncParsed
                    }
                    val parsed = syncParsed ?: asyncParsed ?: lastValidParsedRef.value
                    val blocks = remember(parsed) {
                        parsed?.document?.children()?.let(::groupMarkdownBlocks).orEmpty()
                    }
                    if (parsed == null && seg.markdown.isNotBlank()) {
                        Text(
                            seg.markdown.take(2000),
                            style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
                            color = overrideTextColor ?: if (compact) G.inkMuted else G.ink,
                        )
                    } else if (blocks.size > 40) {
                        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 600.dp), verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 9.dp)) {
                            items(blocks.size, key = { it }, contentType = { blocks[it]::class.java.simpleName }) { blockIdx ->
                                val child = blocks[blockIdx]
                                val isActiveTail = streaming && isLastSegment && blockIdx == blocks.lastIndex
                                OptionalSelectionContainer(!streaming) {
                                    RenderedBlockView(
                                        block = child,
                                        compact = compact,
                                        sourceItemId = sourceItemId,
                                        streaming = streaming,
                                        overrideTextColor = overrideTextColor,
                                        onOpenArtifact = onOpenArtifact,
                                        isActiveStreamTail = isActiveTail,
                                        streamStyle = streamStyle,
                                        tailEffectKey = "$tailEffectKey:s$segIdx:b$blockIdx",
                                        mathContext = parsed?.protectedMath,
                                    )
                                }
                            }
                        }
                    } else {
                        OptionalSelectionContainer(!streaming) {
                            Column(verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 9.dp)) {
                                blocks.forEachIndexed { blockIdx, child ->
                                    val isActiveTail = streaming && isLastSegment && blockIdx == blocks.lastIndex
                                    RenderedBlockView(
                                        block = child,
                                        compact = compact,
                                        sourceItemId = sourceItemId,
                                        streaming = streaming,
                                        overrideTextColor = overrideTextColor,
                                        onOpenArtifact = onOpenArtifact,
                                        isActiveStreamTail = isActiveTail,
                                        streamStyle = streamStyle,
                                        tailEffectKey = "$tailEffectKey:s$segIdx:b$blockIdx",
                                        mathContext = parsed?.protectedMath,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RenderedBlockView(
    block: RenderedBlock,
    compact: Boolean = false,
    sourceItemId: String = "",
    streaming: Boolean = false,
    overrideTextColor: Color? = null,
    onOpenArtifact: ((ChatArtifact) -> Unit)? = null,
    isActiveStreamTail: Boolean = false,
    streamStyle: String = STREAM_ANIM_SMOOTH_FADE,
    tailEffectKey: String = "",
    mathContext: ProtectedMarkdown? = null,
) {
    when (block) {
        is RenderedBlock.Standard -> Block(
            node = block.node,
            compact = compact,
            sourceItemId = sourceItemId,
            streaming = streaming,
            overrideTextColor = overrideTextColor,
            onOpenArtifact = onOpenArtifact,
            isActiveStreamTail = isActiveStreamTail,
            streamStyle = streamStyle,
            tailEffectKey = tailEffectKey,
            mathContext = mathContext,
        )
        is RenderedBlock.Details -> DetailsBlockView(
            details = block,
            compact = compact,
            sourceItemId = sourceItemId,
            streaming = streaming,
            overrideTextColor = overrideTextColor,
            onOpenArtifact = onOpenArtifact,
            isActiveStreamTail = isActiveStreamTail,
            streamStyle = streamStyle,
            tailEffectKey = tailEffectKey,
            mathContext = mathContext,
        )
    }
}

@Composable
private fun DetailsBlockView(
    details: RenderedBlock.Details,
    compact: Boolean,
    sourceItemId: String,
    streaming: Boolean,
    overrideTextColor: Color?,
    onOpenArtifact: ((ChatArtifact) -> Unit)?,
    isActiveStreamTail: Boolean,
    streamStyle: String,
    tailEffectKey: String,
    mathContext: ProtectedMarkdown?,
) {
    var expanded by remember(tailEffectKey, details.initiallyOpen) { mutableStateOf(details.initiallyOpen || streaming) }
    val renderMath = RPrefs.renderMathFormulas
    val summaryParsed = remember(details.summaryMarkdown, renderMath) {
        parseInlineMarkdownFragment(details.summaryMarkdown, renderMath)
    }
    val summaryNode = summaryParsed.first
    val leadingDoc = remember(details.leadingBodyMarkdown, renderMath) {
        if (details.leadingBodyMarkdown.isNotBlank()) parseMarkdownDoc(details.leadingBodyMarkdown, renderMath) else null
    }
    val trailingDoc = remember(details.trailingBodyMarkdown, renderMath) {
        if (details.trailingBodyMarkdown.isNotBlank()) parseMarkdownDoc(details.trailingBodyMarkdown, renderMath) else null
    }
    val groupedBody = remember(details.bodyNodes) { groupMarkdownBlocks(details.bodyNodes) }
    val headerBg = overrideTextColor?.copy(alpha = 0.12f) ?: G.surfaceSubtle
    val borderColor = overrideTextColor?.copy(alpha = 0.26f) ?: G.border
    val textColor = overrideTextColor ?: G.ink
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = D.shape(11.dp),
        color = overrideTextColor?.copy(alpha = 0.08f) ?: G.surface,
        border = BorderStroke(D.borderWidth, borderColor),
    ) {
        Column(Modifier.fillMaxWidth()) {
            DisableSelection {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(headerBg)
                        .clickable(role = Role.Button) { expanded = !expanded }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AnimatedChevron(expanded = expanded, tint = overrideTextColor?.copy(alpha = 0.78f) ?: G.inkMuted, size = 14.dp)
                    val summaryStyle = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium
                    MarkdownRichText(
                        text = inline(summaryNode, overrideTextColor, mathContext = summaryParsed.second, baseFontSizeSp = summaryStyle.fontSize.value),
                        style = summaryStyle,
                        fontWeight = FontWeight.Medium,
                        color = textColor,
                        overrideTextColor = overrideTextColor,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            AnimatedExpandable(expanded = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 8.dp),
                ) {
                    if (leadingDoc != null) {
                        val leadBlocks = remember(leadingDoc) { groupMarkdownBlocks(leadingDoc.document.children()) }
                        leadBlocks.forEachIndexed { idx, child ->
                            RenderedBlockView(
                                block = child,
                                compact = compact,
                                sourceItemId = sourceItemId,
                                streaming = streaming,
                                overrideTextColor = overrideTextColor,
                                onOpenArtifact = onOpenArtifact,
                                isActiveStreamTail = isActiveStreamTail && groupedBody.isEmpty() && trailingDoc == null && idx == leadBlocks.lastIndex,
                                streamStyle = streamStyle,
                                tailEffectKey = "$tailEffectKey:dl$idx",
                                mathContext = leadingDoc.protectedMath,
                            )
                        }
                    }
                    groupedBody.forEachIndexed { idx, child ->
                        RenderedBlockView(
                            block = child,
                            compact = compact,
                            sourceItemId = sourceItemId,
                            streaming = streaming,
                            overrideTextColor = overrideTextColor,
                            onOpenArtifact = onOpenArtifact,
                            isActiveStreamTail = isActiveStreamTail && trailingDoc == null && idx == groupedBody.lastIndex,
                            streamStyle = streamStyle,
                            tailEffectKey = "$tailEffectKey:db$idx",
                            mathContext = mathContext,
                        )
                    }
                    if (trailingDoc != null) {
                        val trailBlocks = remember(trailingDoc) { groupMarkdownBlocks(trailingDoc.document.children()) }
                        trailBlocks.forEachIndexed { idx, child ->
                            RenderedBlockView(
                                block = child,
                                compact = compact,
                                sourceItemId = sourceItemId,
                                streaming = streaming,
                                overrideTextColor = overrideTextColor,
                                onOpenArtifact = onOpenArtifact,
                                isActiveStreamTail = isActiveStreamTail && idx == trailBlocks.lastIndex,
                                streamStyle = streamStyle,
                                tailEffectKey = "$tailEffectKey:dt$idx",
                                mathContext = trailingDoc.protectedMath,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Block(
    node: Node,
    compact: Boolean = false,
    sourceItemId: String = "",
    streaming: Boolean = false,
    overrideTextColor: Color? = null,
    onOpenArtifact: ((ChatArtifact) -> Unit)? = null,
    isActiveStreamTail: Boolean = false,
    streamStyle: String = STREAM_ANIM_SMOOTH_FADE,
    tailEffectKey: String = "",
    mathContext: ProtectedMarkdown? = null,
) {
    val prefs = RPrefs
    val bodyStyle = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge
    val textColor = overrideTextColor ?: if (compact) G.inkMuted else G.ink
    when (node) {
        is Paragraph -> {
            val images = remember(node) {
                node.children().filterIsInstance<MdImage>().filter { it.destination != STREAM_PENDING_IMAGE_URL }
            }
            val mathSegments = remember(node, mathContext, prefs.renderMathFormulas) {
                if (prefs.renderMathFormulas) splitParagraphDisplayMath(node, mathContext) else emptyList()
            }
            if (images.isNotEmpty() && !compact) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    images.forEach { img ->
                        val alt = rawPlainTextFromNode(img).ifBlank { img.title.orEmpty() }
                        InlineImageCard(destination = img.destination.orEmpty(), alt = alt)
                    }
                    val content = inline(
                        node = node,
                        overrideTextColor = overrideTextColor,
                        omitImages = true,
                        mathContext = mathContext,
                        baseFontSizeSp = bodyStyle.fontSize.value,
                    )
                    if (content.text.isNotBlank()) {
                        if (isActiveStreamTail) {
                            StreamingTailText(content, streamStyle, textColor, bodyStyle, streaming = true, effectKey = "$tailEffectKey:imgp", overrideTextColor = overrideTextColor)
                        } else {
                            MarkdownRichText(content, style = bodyStyle, color = textColor, overrideTextColor = overrideTextColor)
                        }
                    }
                }
            } else if (mathSegments.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    mathSegments.forEachIndexed { idx, seg ->
                        when (seg) {
                            is ParagraphSegment.InlineNodes -> {
                                val content = inlineNodes(
                                    nodes = seg.nodes,
                                    overrideTextColor = overrideTextColor,
                                    mathContext = mathContext,
                                    baseFontSizeSp = bodyStyle.fontSize.value,
                                )
                                if (content.text.isNotBlank()) {
                                    if (isActiveStreamTail && idx == mathSegments.lastIndex) {
                                        StreamingTailText(content, streamStyle, textColor, bodyStyle, streaming = true, effectKey = "$tailEffectKey:ms$idx", overrideTextColor = overrideTextColor)
                                    } else {
                                        MarkdownRichText(content, style = bodyStyle, color = textColor, overrideTextColor = overrideTextColor)
                                    }
                                }
                            }
                            is ParagraphSegment.DisplayMath -> {
                                val tex = seg.tex
                                val mathArt = remember(tex, sourceItemId, idx, streaming) {
                                    ChatArtifact(
                                        id = "$sourceItemId:math:$idx:${tex.hashCode()}",
                                        identifier = "math-${tex.hashCode()}",
                                        title = "数学公式",
                                        kind = ArtifactKind.MATH,
                                        language = "latex",
                                        content = tex,
                                        sourceItemId = sourceItemId,
                                        streaming = streaming,
                                    )
                                }
                                // 块级数学公式默认采用原生零 WebView TeX 盒模型排版（支持真分式/根号/矩阵/上下限），点「公式预览」可全屏渲染
                                Surface(
                                    shape = D.shape(9.dp),
                                    color = overrideTextColor?.copy(alpha = 0.14f) ?: G.surfaceSubtle,
                                    border = BorderStroke(D.hairline, overrideTextColor?.copy(alpha = 0.28f) ?: G.border),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        NativeDisplayMathView(
                                            tex = tex,
                                            textColor = textColor,
                                            baseFontSizeSp = bodyStyle.fontSize.value,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (!compact && overrideTextColor == null && onOpenArtifact != null && !streaming) {
                                            DisableSelection {
                                                TagPill(
                                                    text = "公式预览",
                                                    fg = G.claude,
                                                    bg = G.claudeTint,
                                                    onClick = { onOpenArtifact(mathArt) },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                val content = inline(
                    node = node,
                    overrideTextColor = overrideTextColor,
                    mathContext = mathContext,
                    baseFontSizeSp = bodyStyle.fontSize.value,
                )
                if (isActiveStreamTail) {
                    StreamingTailText(content, streamStyle, textColor, bodyStyle, streaming = true, effectKey = "$tailEffectKey:p", overrideTextColor = overrideTextColor)
                } else {
                    MarkdownRichText(content, style = bodyStyle, color = textColor, overrideTextColor = overrideTextColor)
                }
            }
        }
        is Heading -> {
            val headingStyle = if (compact) {
                when (node.level) {
                    1 -> MaterialTheme.typography.titleSmall
                    2 -> MaterialTheme.typography.bodyLarge
                    else -> MaterialTheme.typography.bodyMedium
                }
            } else {
                when (node.level) {
                    1 -> MaterialTheme.typography.titleLarge
                    2 -> MaterialTheme.typography.titleMedium
                    3 -> MaterialTheme.typography.titleSmall
                    else -> MaterialTheme.typography.bodyLarge
                }
            }
            val headingColor = overrideTextColor ?: if (node.level >= 4) G.inkMuted else G.ink
            val headingWeight = if (node.level <= 2) FontWeight.Bold else FontWeight.SemiBold
            val content = inline(
                node = node,
                overrideTextColor = overrideTextColor,
                mathContext = mathContext,
                baseFontSizeSp = headingStyle.fontSize.value,
            )
            val headingMod = Modifier.padding(top = if (node.level <= 2) 6.dp else 3.dp, bottom = 1.dp)
            if (isActiveStreamTail) {
                StreamingTailText(
                    annotated = content,
                    style = streamStyle,
                    baseColor = headingColor,
                    textStyle = headingStyle,
                    fontWeight = headingWeight,
                    streaming = true,
                    effectKey = "$tailEffectKey:h${node.level}",
                    modifier = headingMod,
                    overrideTextColor = overrideTextColor,
                )
            } else {
                MarkdownRichText(
                    text = content,
                    style = headingStyle,
                    color = headingColor,
                    fontWeight = headingWeight,
                    overrideTextColor = overrideTextColor,
                    modifier = headingMod,
                )
            }
        }
        is FencedCodeBlock -> {
            val code = node.literal.removeSuffix("\n")
            val lang = node.info?.trim()?.substringBefore(' ')?.takeIf { it.isNotEmpty() }
            val lowerLang = lang?.lowercase()
            if (!compact && (lowerLang == "diff" || lowerLang == "patch") && code.isNotBlank()) {
                DiffView(FileDiff(path = "代码变更", kind = "update", diff = code), inlineCompact = true)
            } else if (!compact && prefs.inlineVisualArtifacts && (lowerLang == "csv" || lowerLang == "tsv") && '\n' in code) {
                val csvArt = remember(code, sourceItemId) {
                    ChatArtifact(
                        id = "$sourceItemId:csv:${code.hashCode()}",
                        identifier = "csv-${code.hashCode()}",
                        title = "数据图表",
                        kind = ArtifactKind.CSV,
                        language = lowerLang,
                        content = code,
                        sourceItemId = sourceItemId,
                    )
                }
                InlineCsvTableCard(
                    csvText = code,
                    onOpenStudio = onOpenArtifact?.let { open -> { open(csvArt) } },
                )
            } else {
                val previewKind = remember(lowerLang, code) {
                    when (lowerLang) {
                        "html", "htm" -> if (code.length >= 30) ArtifactKind.HTML else null
                        "svg" -> ArtifactKind.SVG
                        "mermaid", "mmd" -> ArtifactKind.MERMAID
                        "chart", "echarts", "chartjs", "plot", "vega", "vega-lite" -> ArtifactKind.CHART
                        "math", "katex" -> ArtifactKind.MATH
                        "latex", "tex" -> ArtifactKind.LATEX
                        "jsx", "tsx" -> if (code.length >= 50) ArtifactKind.REACT else null
                        "sdui", "solbraid-sdui", "solbraid-ui", "ui-json" -> ArtifactKind.SDUI
                        else -> null
                    }
                }
                if (!compact && prefs.inlineVisualArtifacts && overrideTextColor == null && previewKind != null) {
                    val visualArt = remember(previewKind, code, sourceItemId, streaming) {
                        ChatArtifact(
                            id = "$sourceItemId:vis:${previewKind.wire}:${code.hashCode()}",
                            identifier = "vis-${previewKind.wire}-${code.hashCode()}",
                            title = previewKind.label,
                            kind = previewKind,
                            language = lang ?: previewKind.extension,
                            content = code,
                            sourceItemId = sourceItemId,
                            streaming = streaming,
                        )
                    }
                    InlineVisualArtifactCard(artifact = visualArt, onOpenStudio = onOpenArtifact)
                } else {
                    val onPreview = if (previewKind != null && onOpenArtifact != null) {
                        {
                            onOpenArtifact(
                                ChatArtifact(
                                    id = "$sourceItemId:code:${code.hashCode()}",
                                    identifier = "code-${previewKind.wire}-${code.hashCode()}",
                                    title = "${previewKind.label} 预览",
                                    kind = previewKind,
                                    language = lang ?: previewKind.extension,
                                    content = code,
                                    sourceItemId = sourceItemId,
                                ),
                            )
                        }
                    } else null
                    CodeBlock(
                        code = code,
                        language = lang,
                        onPreview = onPreview,
                        previewLabel = if (previewKind == ArtifactKind.LATEX) "编译预览" else "预览",
                        streaming = isActiveStreamTail,
                        streamStyle = streamStyle,
                    )
                }
            }
        }
        is IndentedCodeBlock -> CodeBlock(node.literal.removeSuffix("\n"), null, streaming = isActiveStreamTail, streamStyle = streamStyle)
        is HtmlBlock -> HtmlBlockView(
            node = node,
            compact = compact,
            overrideTextColor = overrideTextColor,
            isActiveStreamTail = isActiveStreamTail,
            streamStyle = streamStyle,
        )
        is BulletList -> ListBlock(node, ordered = false, start = 1, compact = compact, sourceItemId = sourceItemId, streaming = streaming, overrideTextColor = overrideTextColor, onOpenArtifact = onOpenArtifact, isActiveStreamTail = isActiveStreamTail, streamStyle = streamStyle, tailEffectKey = tailEffectKey, mathContext = mathContext)
        is OrderedList -> ListBlock(node, ordered = true, start = node.markerStartNumber ?: 1, compact = compact, sourceItemId = sourceItemId, streaming = streaming, overrideTextColor = overrideTextColor, onOpenArtifact = onOpenArtifact, isActiveStreamTail = isActiveStreamTail, streamStyle = streamStyle, tailEffectKey = tailEffectKey, mathContext = mathContext)
        is BlockQuote -> {
            val callout = remember(node) { extractCalloutHeader(node) }
            if (callout != null && overrideTextColor == null) {
                val tag = callout.type
                val accent = when (tag) {
                    "TIP" -> G.success
                    "IMPORTANT" -> G.claude
                    "WARNING" -> G.warning
                    "CAUTION" -> G.danger
                    else -> G.accent
                }
                val tint = when (tag) {
                    "TIP" -> G.successTint
                    "IMPORTANT" -> G.claudeTint
                    "WARNING" -> G.warningTint
                    "CAUTION" -> G.dangerTint
                    else -> G.accentContainer
                }
                val label = when (tag) {
                    "TIP" -> "提示"
                    "IMPORTANT" -> "重要"
                    "WARNING" -> "注意"
                    "CAUTION" -> "警告"
                    else -> "说明"
                }
                val icon = when (tag) {
                    "TIP" -> GaliaisIcons.Lightbulb
                    "IMPORTANT" -> GaliaisIcons.Sparkles
                    "WARNING" -> GaliaisIcons.AlertTriangle
                    "CAUTION" -> GaliaisIcons.ShieldCheck
                    else -> GaliaisIcons.Info
                }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = D.shape(12.dp),
                    color = tint.copy(alpha = if (G.dark) 0.24f else 0.44f),
                    border = BorderStroke(D.borderWidth, accent.copy(alpha = 0.28f)),
                ) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(14.dp))
                            Text(label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = accent)
                        }
                        val firstPara = node.firstChild as? Paragraph
                        val restBlocks = remember(node) { groupMarkdownBlocks(node.children().drop(1)) }
                        if (firstPara != null) {
                            val firstText = inline(
                                node = firstPara,
                                overrideTextColor = null,
                                stripLeadingChars = callout.stripPrefixChars,
                                stripLeadingBreakAfterStrip = true,
                                mathContext = mathContext,
                                baseFontSizeSp = bodyStyle.fontSize.value,
                            )
                            if (firstText.text.isNotBlank()) {
                                val firstColor = if (compact) G.inkMuted else G.ink
                                if (isActiveStreamTail && restBlocks.isEmpty()) {
                                    StreamingTailText(firstText, streamStyle, firstColor, bodyStyle, streaming = true, effectKey = "$tailEffectKey:co0")
                                } else {
                                    MarkdownRichText(firstText, style = bodyStyle, color = firstColor)
                                }
                            }
                        }
                        restBlocks.forEachIndexed { idx, child ->
                            RenderedBlockView(
                                block = child,
                                compact = compact,
                                sourceItemId = sourceItemId,
                                streaming = streaming,
                                overrideTextColor = null,
                                onOpenArtifact = onOpenArtifact,
                                isActiveStreamTail = isActiveStreamTail && idx == restBlocks.lastIndex,
                                streamStyle = streamStyle,
                                tailEffectKey = "$tailEffectKey:co1:$idx",
                                mathContext = mathContext,
                            )
                        }
                    }
                }
            } else {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = D.shape(11.dp),
                    color = overrideTextColor?.copy(alpha = 0.1f) ?: G.surfaceSubtle.copy(alpha = if (G.dark) 0.55f else 0.68f),
                    border = BorderStroke(D.borderWidth, overrideTextColor?.copy(alpha = 0.24f) ?: G.border.copy(alpha = 0.72f)),
                ) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 13.dp, vertical = 9.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val quoteBlocks = remember(node) { groupMarkdownBlocks(node.children()) }
                        quoteBlocks.forEachIndexed { idx, child ->
                            RenderedBlockView(
                                block = child,
                                compact = compact,
                                sourceItemId = sourceItemId,
                                streaming = streaming,
                                overrideTextColor = overrideTextColor ?: G.inkMuted,
                                onOpenArtifact = onOpenArtifact,
                                isActiveStreamTail = isActiveStreamTail && idx == quoteBlocks.lastIndex,
                                streamStyle = streamStyle,
                                tailEffectKey = "$tailEffectKey:bq:$idx",
                                mathContext = mathContext,
                            )
                        }
                    }
                }
            }
        }
        is ThematicBreak -> Hairline(Modifier.padding(vertical = 6.dp))
        is TableBlock -> TableView(node, compact = compact, overrideTextColor = overrideTextColor, mathContext = mathContext)
        else -> {
            val kids = remember(node) { groupMarkdownBlocks(node.children()) }
            kids.forEachIndexed { idx, child ->
                RenderedBlockView(
                    block = child,
                    compact = compact,
                    sourceItemId = sourceItemId,
                    streaming = streaming,
                    overrideTextColor = overrideTextColor,
                    onOpenArtifact = onOpenArtifact,
                    isActiveStreamTail = isActiveStreamTail && idx == kids.lastIndex,
                    streamStyle = streamStyle,
                    tailEffectKey = "$tailEffectKey:e:$idx",
                    mathContext = mathContext,
                )
            }
        }
    }
}

@Composable
private fun HtmlBlockView(
    node: HtmlBlock,
    compact: Boolean,
    overrideTextColor: Color?,
    isActiveStreamTail: Boolean,
    streamStyle: String,
) {
    val rawHtml = node.literal
    val classified = remember(rawHtml) { classifyHtmlBlock(rawHtml) }
    val renderMath = RPrefs.renderMathFormulas
    val bodyStyle = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge
    val textColor = overrideTextColor ?: if (compact) G.inkMuted else G.ink
    when (classified) {
        ParsedHtmlBlock.Empty -> Unit
        ParsedHtmlBlock.HorizontalRule -> Hairline(Modifier.padding(vertical = 6.dp))
        is ParsedHtmlBlock.LineBreaks -> Spacer(Modifier.height((classified.count * 6).dp))
        is ParsedHtmlBlock.CodeSnippet -> CodeBlock(
            code = classified.code,
            language = classified.language,
            streaming = isActiveStreamTail,
            streamStyle = streamStyle,
        )
        is ParsedHtmlBlock.RawCodeFallback -> CodeBlock(
            code = classified.html,
            language = "html",
            streaming = isActiveStreamTail,
            streamStyle = streamStyle,
        )
        is ParsedHtmlBlock.ImageBlock -> {
            if (!compact) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    InlineImageCard(destination = classified.src, alt = classified.alt)
                    if (!classified.caption.isNullOrBlank()) {
                        val (capNode, capMath) = remember(classified.caption, renderMath) {
                            parseInlineMarkdownFragment(classified.caption, renderMath)
                        }
                        val capStyle = MaterialTheme.typography.bodySmall
                        MarkdownRichText(
                            text = inline(capNode, overrideTextColor ?: G.inkMuted, mathContext = capMath, baseFontSizeSp = capStyle.fontSize.value),
                            style = capStyle,
                            color = overrideTextColor?.copy(alpha = 0.8f) ?: G.inkMuted,
                            textAlign = classified.align,
                            overrideTextColor = overrideTextColor ?: G.inkMuted,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            } else {
                val label = classified.alt.ifBlank { "图片" }
                Text("[$label]", style = bodyStyle, color = overrideTextColor ?: G.link)
            }
        }
        is ParsedHtmlBlock.HtmlTable -> {
            val tableModel = remember(classified.rows, renderMath) {
                val mathCtxRows = ArrayList<List<ProtectedMarkdown>>(classified.rows.size)
                val rows = classified.rows.map { row ->
                    val cellCtxs = ArrayList<ProtectedMarkdown>(row.cells.size)
                    val cells = row.cells.map { cell ->
                        val (cellNode, cellMath) = parseInlineMarkdownFragment(cell.content, renderMath)
                        cellCtxs.add(cellMath)
                        RenderedTableCell(node = cellNode, isHeader = cell.isHeader, alignment = cell.alignment)
                    }
                    mathCtxRows.add(cellCtxs)
                    RenderedTableRow(cells = cells, isHeaderRow = row.isHeaderRow)
                }
                rows to mathCtxRows
            }
            UnifiedTableView(
                rows = tableModel.first,
                compact = compact,
                overrideTextColor = overrideTextColor,
                mathContext = null,
                perCellMathContexts = tableModel.second,
            )
        }
        is ParsedHtmlBlock.RichFragment -> {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp)) {
                classified.items.forEach { frag ->
                    val (fragNode, fragMath) = remember(frag.inlineMarkdown, renderMath) {
                        parseInlineMarkdownFragment(frag.inlineMarkdown, renderMath)
                    }
                    val fragStyle = when (frag.headingLevel) {
                        1 -> if (compact) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleLarge
                        2 -> if (compact) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.titleMedium
                        3 -> if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleSmall
                        in 4..6 -> if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge
                        else -> bodyStyle
                    }
                    val fragWeight = when (frag.headingLevel) {
                        1, 2 -> FontWeight.Bold
                        in 3..6 -> FontWeight.SemiBold
                        else -> null
                    }
                    val fragColor = if (frag.isQuote) (overrideTextColor ?: G.inkMuted) else textColor
                    val content = inline(
                        node = fragNode,
                        overrideTextColor = if (frag.isQuote) (overrideTextColor ?: G.inkMuted) else overrideTextColor,
                        mathContext = fragMath,
                        baseFontSizeSp = fragStyle.fontSize.value,
                    )
                    if (content.text.isNotBlank()) {
                        if (frag.isQuote) {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = D.shape(11.dp),
                                color = overrideTextColor?.copy(alpha = 0.1f) ?: G.surfaceSubtle.copy(alpha = if (G.dark) 0.55f else 0.68f),
                                border = BorderStroke(D.borderWidth, overrideTextColor?.copy(alpha = 0.24f) ?: G.border.copy(alpha = 0.72f)),
                            ) {
                                MarkdownRichText(
                                    text = content,
                                    style = fragStyle,
                                    color = fragColor,
                                    textAlign = frag.align,
                                    overrideTextColor = if (frag.isQuote) (overrideTextColor ?: G.inkMuted) else overrideTextColor,
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 13.dp, vertical = 9.dp),
                                )
                            }
                        } else {
                            MarkdownRichText(
                                text = content,
                                style = fragStyle,
                                fontWeight = fragWeight,
                                color = fragColor,
                                textAlign = frag.align,
                                overrideTextColor = overrideTextColor,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ListBlock(
    node: Node,
    ordered: Boolean,
    start: Int,
    compact: Boolean = false,
    sourceItemId: String = "",
    streaming: Boolean = false,
    overrideTextColor: Color? = null,
    onOpenArtifact: ((ChatArtifact) -> Unit)? = null,
    isActiveStreamTail: Boolean = false,
    streamStyle: String = STREAM_ANIM_SMOOTH_FADE,
    tailEffectKey: String = "",
    mathContext: ProtectedMarkdown? = null,
) {
    val listItems = remember(node) { node.children().filterIsInstance<ListItem>() }
    val renderItem: @Composable (Int) -> Unit = { index ->
        val item = listItems[index]
        val isLastListItem = index == listItems.lastIndex
        val taskMarker = if (!ordered) extractTaskListMarker(item) else null
        Row(Modifier.fillMaxWidth()) {
            if (taskMarker != null) {
                val checked = taskMarker.first
                Box(
                    modifier = Modifier
                        .padding(top = 3.dp, end = 7.dp)
                        .size(15.dp)
                        .clip(D.shape(4.dp))
                        .background(if (checked) G.success else Color.Transparent)
                        .border(1.25.dp, if (checked) G.success else G.borderStrong, D.shape(4.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (checked) {
                        Icon(GaliaisIcons.Check, contentDescription = "已完成", tint = Color.White, modifier = Modifier.size(10.dp))
                    }
                }
            } else if (ordered) {
                Text(
                    "${start + index}.",
                    modifier = Modifier.width(24.dp).padding(end = 4.dp),
                    style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.End,
                    color = overrideTextColor?.copy(alpha = 0.72f) ?: G.inkSubtle,
                )
            } else {
                Box(
                    modifier = Modifier.width(16.dp).padding(top = if (compact) 8.dp else 9.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Box(
                        modifier = Modifier
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(overrideTextColor?.copy(alpha = 0.6f) ?: G.inkSubtle.copy(alpha = 0.72f)),
                    )
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val itemBlocks = remember(item) { groupMarkdownBlocks(item.children()) }
                itemBlocks.forEachIndexed { childIdx, childBlock ->
                    val childIsTail = isActiveStreamTail && isLastListItem && childIdx == itemBlocks.lastIndex
                    val firstPara = (childBlock as? RenderedBlock.Standard)?.node as? Paragraph
                    if (childIdx == 0 && taskMarker != null && firstPara != null) {
                        val checked = taskMarker.first
                        val taskColor = if (checked) (overrideTextColor?.copy(alpha = 0.65f) ?: G.inkMuted) else (overrideTextColor ?: G.ink)
                        val taskStyle = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge
                        val taskText = inline(
                            node = firstPara,
                            overrideTextColor = if (checked) (overrideTextColor?.copy(alpha = 0.65f) ?: G.inkMuted) else overrideTextColor,
                            stripLeadingChars = taskMarker.second,
                            strikethrough = checked,
                            mathContext = mathContext,
                            baseFontSizeSp = taskStyle.fontSize.value,
                        )
                        val taskOverride = if (checked) (overrideTextColor?.copy(alpha = 0.65f) ?: G.inkMuted) else overrideTextColor
                        if (childIsTail) {
                            StreamingTailText(taskText, streamStyle, taskColor, taskStyle, streaming = true, effectKey = "$tailEffectKey:li$index:t", overrideTextColor = taskOverride)
                        } else {
                            MarkdownRichText(text = taskText, style = taskStyle, color = taskColor, overrideTextColor = taskOverride)
                        }
                    } else {
                        RenderedBlockView(
                            block = childBlock,
                            compact = compact,
                            sourceItemId = sourceItemId,
                            streaming = streaming,
                            overrideTextColor = overrideTextColor,
                            onOpenArtifact = onOpenArtifact,
                            isActiveStreamTail = childIsTail,
                            streamStyle = streamStyle,
                            tailEffectKey = "$tailEffectKey:li$index:c$childIdx",
                            mathContext = mathContext,
                        )
                    }
                }
            }
        }
    }
    if (listItems.size > 40) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 5.dp)) {
            items(listItems.size, key = { it }, contentType = { "list-item" }) { renderItem(it) }
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 5.dp)) {
            listItems.indices.forEach { renderItem(it) }
        }
    }
}

internal data class ReasoningPreview(val title: String?, val body: String)

private val reasoningBoldTitle = Regex("^\\*\\*([^\\n]*?)\\*\\*")
private val reasoningHeading = Regex("^#{1,6}[ \\t]+[^\\r\\n]+(?:\\r?\\n|$)")
private val reasoningStandaloneBoldLine = Regex("^\\*\\*([^\\r\\n]+?)\\*\\*$")

/** 轻量微秒级推理摘要标题提取：逆向扫描 Markdown 标题/加粗行，避免流式期间每 48ms 做整段 CommonMark AST 解析。 */
internal fun reasoningPreview(text: String, streaming: Boolean): ReasoningPreview {
    val trimmed = text.trimStart()
    val bold = reasoningBoldTitle.find(trimmed)
    // 标题尚未传完时不显示半个 Markdown 标记。
    if (streaming && trimmed.startsWith("**") && bold == null) return ReasoningPreview(null, "")
    val leading = bold ?: reasoningHeading.find(trimmed)
    var title: String? = null
    var end = trimmed.length
    var scannedLines = 0
    while (end > 0 && scannedLines < 200) {
        val nl = trimmed.lastIndexOf('\n', end - 1)
        val line = trimmed.substring(nl + 1, end).trim()
        end = nl
        if (line.isEmpty()) continue
        scannedLines++
        val candidate = when {
            line.startsWith('#') -> {
                var hashes = 0
                while (hashes < line.length && hashes < 6 && line[hashes] == '#') hashes++
                if (hashes in 1..6 && hashes < line.length && (line[hashes] == ' ' || line[hashes] == '\t')) {
                    line.substring(hashes).trim().trimEnd('#').trim()
                } else null
            }
            line.startsWith("**") && line.endsWith("**") && line.length > 4 ->
                reasoningStandaloneBoldLine.matchEntire(line)?.groupValues?.getOrNull(1)?.trim()
            else -> null
        }
        if (!candidate.isNullOrBlank()) {
            title = candidate.replace("`", "").replace("**", "").trim().takeIf { it.isNotEmpty() }
            if (title != null) break
        }
    }
    if (title == null) {
        title = bold?.groupValues?.get(1)?.replace("`", "")?.trim()?.takeIf { it.isNotEmpty() }
    }
    return ReasoningPreview(title, if (leading == null) trimmed else trimmed.substring(leading.range.last + 1).trimStart())
}

@Composable
private fun TableView(
    table: TableBlock,
    compact: Boolean = false,
    overrideTextColor: Color? = null,
    mathContext: ProtectedMarkdown? = null,
) {
    val rows = remember(table) {
        table.children()
            .flatMap { section -> section.children() }
            .filterIsInstance<TableRow>()
            .mapIndexed { idx, row ->
                val cells = row.children().filterIsInstance<TableCell>().map { cell ->
                    val align = when (cell.alignment) {
                        TableCell.Alignment.CENTER -> TextAlign.Center
                        TableCell.Alignment.RIGHT -> TextAlign.End
                        else -> TextAlign.Start
                    }
                    RenderedTableCell(node = cell, isHeader = cell.isHeader, alignment = align)
                }
                RenderedTableRow(cells = cells, isHeaderRow = idx == 0 || cells.any { it.isHeader })
            }
    }
    val tableHealth = remember(rows) {
        var total = 0
        var empty = 0
        for (r in rows) {
            total += r.cells.size
            for (c in r.cells) {
                if (extractRawText(c.node).isBlank()) empty++
            }
        }
        MarkdownGuards.evaluateTableHealth(rows.size, total, empty)
    }
    if (tableHealth != MarkdownGuards.TableHealthVerdict.OK) {
        val clipped = remember(rows) { rows.take(40).map { it.copy(cells = it.cells.take(10)) } }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            UnifiedTableView(
                rows = clipped,
                compact = compact,
                overrideTextColor = overrideTextColor,
                mathContext = mathContext,
            )
            Text(
                "表格规模较大（${rows.size} 行），已启用性能保护仅渲染前 ${clipped.size} 行以保持流畅滚动",
                style = MaterialTheme.typography.labelSmall,
                color = overrideTextColor?.copy(alpha = 0.72f) ?: G.inkSubtle,
            )
        }
        return
    }
    UnifiedTableView(
        rows = rows,
        compact = compact,
        overrideTextColor = overrideTextColor,
        mathContext = mathContext,
    )
}

@Composable
private fun UnifiedTableView(
    rows: List<RenderedTableRow>,
    compact: Boolean = false,
    overrideTextColor: Color? = null,
    mathContext: ProtectedMarkdown? = null,
    perCellMathContexts: List<List<ProtectedMarkdown>>? = null,
) {
    if (rows.isEmpty()) return
    val renderMath = RPrefs.renderMathFormulas
    val fontScale = LocalDensity.current.fontScale.coerceIn(0.85f, 1.5f)
    val colWidths = remember(rows, mathContext, perCellMathContexts, renderMath, fontScale) {
        computeTableColumnWidthsDp(
            rows = rows,
            mathContext = mathContext,
            renderMath = renderMath,
            fontScale = fontScale,
            perCellMathContexts = perCellMathContexts,
        ).map { it.dp }
    }
    if (colWidths.isEmpty()) return
    val totalTableWidth = remember(colWidths) { colWidths.fold(0.dp) { acc, w -> acc + w } }
    val surfaceBg = overrideTextColor?.copy(alpha = 0.10f) ?: G.surface
    val borderColor = overrideTextColor?.copy(alpha = 0.28f) ?: G.border
    val headerBg = overrideTextColor?.copy(alpha = 0.18f) ?: G.surfaceSubtle
    val zebraBg = overrideTextColor?.copy(alpha = 0.06f) ?: G.surfaceSubtle.copy(alpha = if (G.dark) 0.28f else 0.36f)
    val dividerColor = overrideTextColor?.copy(alpha = 0.22f) ?: G.border
    val cellInk = overrideTextColor ?: G.ink
    val padH = if (compact) 9.dp else 12.dp
    val padV = if (compact) 6.dp else 9.dp
    val headerStyle = MaterialTheme.typography.labelMedium.copy(lineHeight = 18.sp)
    val bodyCellStyle = MaterialTheme.typography.bodySmall.copy(lineHeight = 19.sp)
    val headerRowCount = remember(rows) { rows.indexOfFirst { !it.isHeaderRow }.let { if (it < 0) rows.size else it } }
    val dataRowCount = (rows.size - headerRowCount).coerceAtLeast(0)
    val interactive = !compact && overrideTextColor == null && headerRowCount == 1 && dataRowCount >= 2
    var sortCol by remember(rows) { mutableIntStateOf(-1) }
    var sortAsc by remember(rows) { mutableStateOf(true) }
    var filterOpen by remember(rows) { mutableStateOf(false) }
    var filterQuery by remember(rows) { mutableStateOf("") }
    var copiedCsv by remember(rows) { mutableStateOf(false) }
    LaunchedEffect(copiedCsv) { if (copiedCsv) { delay(1300); copiedCsv = false } }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()

    val displayedIndices = remember(rows, interactive, sortCol, sortAsc, filterQuery, headerRowCount) {
        if (!interactive) rows.indices.toList()
        else {
            val headerIndices = (0 until headerRowCount).toList()
            val q = filterQuery.trim().lowercase()
            var dataIndices = (headerRowCount until rows.size).filter { rIdx ->
                q.isEmpty() || rows[rIdx].cells.any { extractRawText(it.node).lowercase().contains(q) }
            }
            if (sortCol >= 0) {
                dataIndices = dataIndices.sortedWith { a, b ->
                    val sa = rows[a].cells.getOrNull(sortCol)?.let { extractRawText(it.node).trim() }.orEmpty()
                    val sb = rows[b].cells.getOrNull(sortCol)?.let { extractRawText(it.node).trim() }.orEmpty()
                    val na = sa.replace(Regex("[^0-9.-]"), "").toDoubleOrNull()
                    val nb = sb.replace(Regex("[^0-9.-]"), "").toDoubleOrNull()
                    val cmp = if (na != null && nb != null) na.compareTo(nb) else sa.compareTo(sb, ignoreCase = true)
                    if (sortAsc) cmp else -cmp
                }
            }
            headerIndices + dataIndices
        }
    }

    Surface(shape = D.shape(12.dp), color = surfaceBg, border = BorderStroke(D.borderWidth, borderColor)) {
        Column(Modifier.fillMaxWidth()) {
            if (interactive) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(headerBg.copy(alpha = 0.65f))
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        "表格 · ${(displayedIndices.size - headerRowCount).coerceAtLeast(0)} 行 × ${colWidths.size} 列",
                        style = MaterialTheme.typography.labelSmall,
                        color = G.inkMuted,
                        modifier = Modifier.weight(1f),
                    )
                    if (dataRowCount > 4) {
                        CompactActionButton(if (filterOpen) "收起筛选" else "筛选", onClick = {
                            filterOpen = !filterOpen
                            if (!filterOpen) filterQuery = ""
                        })
                    }
                    CompactActionButton(if (copiedCsv) "已复制" else "复制 CSV", onClick = {
                        val csv = rows.joinToString("\n") { r ->
                            r.cells.joinToString(",") { c ->
                                val raw = extractRawText(c.node).trim()
                                if (',' in raw || '"' in raw || '\n' in raw) "\"${raw.replace("\"", "\"\"")}\"" else raw
                            }
                        }
                        scope.launch {
                            clipboard.setClipEntry(ClipData.newPlainText("table.csv", csv).toClipEntry())
                            copiedCsv = true
                        }
                    })
                }
                if (filterOpen) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 5.dp)) {
                        GaliaisTextField(
                            value = filterQuery,
                            onValueChange = { filterQuery = it },
                            placeholder = { Text("输入关键字筛选表格行…") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                HorizontalDivider(thickness = D.hairline, color = dividerColor)
            }
        Box(Modifier.horizontalScroll(rememberScrollState())) {
            val renderTableRow: @Composable (Int) -> Unit = { displayPos ->
                val index = displayedIndices[displayPos]
                val row = rows[index]
                val rowBg = when {
                    row.isHeaderRow -> headerBg
                    displayPos % 2 == 0 -> zebraBg
                    else -> Color.Transparent
                }
                Row(Modifier.width(totalTableWidth).background(rowBg)) {
                    row.cells.forEachIndexed { colIdx, cell ->
                        val cellWidth = colWidths.getOrElse(colIdx) { (128f * fontScale).dp }
                        val cellStyle = if (cell.isHeader) headerStyle else bodyCellStyle
                        val cellMath = perCellMathContexts?.getOrNull(index)?.getOrNull(colIdx) ?: mathContext
                        val headerMod = if (interactive && row.isHeaderRow) {
                            Modifier.clickable {
                                if (sortCol == colIdx) sortAsc = !sortAsc else { sortCol = colIdx; sortAsc = true }
                            }
                        } else Modifier
                        val sortMark = if (interactive && row.isHeaderRow && sortCol == colIdx) {
                            if (sortAsc) " ▲" else " ▼"
                        } else ""
                        Row(
                            modifier = Modifier.width(cellWidth).then(headerMod).padding(horizontal = padH, vertical = padV),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            MarkdownRichText(
                                text = inline(
                                    node = cell.node,
                                    overrideTextColor = overrideTextColor,
                                    mathContext = cellMath,
                                    baseFontSizeSp = cellStyle.fontSize.value,
                                ),
                                modifier = Modifier.weight(1f, fill = false),
                                style = cellStyle,
                                fontWeight = if (cell.isHeader) FontWeight.SemiBold else null,
                                textAlign = cell.alignment,
                                color = if (interactive && row.isHeaderRow && sortCol == colIdx) G.accent else cellInk,
                                overrideTextColor = overrideTextColor,
                            )
                            if (sortMark.isNotEmpty()) {
                                Text(sortMark, fontSize = 10.sp, color = G.accent)
                            }
                        }
                    }
                }
                if (displayPos < displayedIndices.lastIndex) {
                    HorizontalDivider(
                        modifier = Modifier.width(totalTableWidth),
                        thickness = D.hairline,
                        color = dividerColor,
                    )
                }
            }
            if (displayedIndices.size <= 25) {
                Column(Modifier.width(totalTableWidth)) {
                    displayedIndices.indices.forEach { renderTableRow(it) }
                }
            } else {
                LazyColumn(Modifier.width(totalTableWidth).heightIn(max = 420.dp)) {
                    items(displayedIndices.size, key = { displayedIndices[it] }, contentType = { if (rows[displayedIndices[it]].isHeaderRow) "header" else "row" }) { renderTableRow(it) }
                }
            }
        }
        }
    }
}

/** 深色 IDE 风格语法高亮代码块，带语言标签、可视化预览与复制反馈。 */
@Composable
fun CodeBlock(
    code: String,
    language: String?,
    modifier: Modifier = Modifier,
    onPreview: (() -> Unit)? = null,
    previewLabel: String = "预览",
    streaming: Boolean = false,
    streamStyle: String = STREAM_ANIM_SMOOTH_FADE,
    copyText: String = code,
    truncationNotice: String? = null,
    onViewFull: (() -> Unit)? = null,
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1500); copied = false } }
    val palette = D.code
    val syncHighlighted = remember(code, language, palette, streaming) {
        if (!streaming) {
            SyntaxHighlight.peekCached(code, language, palette)
                ?: if (code.length <= 6_000) SyntaxHighlight.highlight(code, language, palette, cacheResult = true) else null
        } else if (code.length <= 4_000) {
            SyntaxHighlight.highlight(code, language, palette, cacheResult = false)
        } else {
            null
        }
    }
    val highlighted = syncHighlighted ?: rememberRetainedBackgroundValue(
        AnnotatedString(code, SpanStyle(color = palette.ink)),
        Unit,
        code,
        language,
        palette,
        streaming,
    ) { SyntaxHighlight.highlight(code, language, palette, cacheResult = !streaming) }.value
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = D.codeShape,
        color = G.codeBg,
        border = BorderStroke(1.dp, if (streaming) G.accent.copy(alpha = 0.45f) else G.codeBorder),
    ) {
        Column {
            DisableSelection {
            Row(
                Modifier.fillMaxWidth().background(G.codeHeader).padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(GaliaisIcons.Code, contentDescription = null, tint = G.codeMuted, modifier = Modifier.size(13.dp))
                Text(
                    language?.lowercase() ?: "text",
                    fontFamily = Mono,
                    fontSize = 11.5.sp,
                    color = G.codeMuted,
                    maxLines = 1,
                    softWrap = false,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (streaming) {
                    Box(Modifier.size(width = 18.dp, height = 14.dp), contentAlignment = Alignment.Center) {
                        StreamingInlineCursor(style = streamStyle, inkColor = G.codeInk, accentColor = G.codeAccent)
                    }
                }
                if (onPreview != null) {
                    Row(
                        modifier = Modifier
                            .clip(D.shape(6.dp))
                            .background(G.codeAccent.copy(alpha = 0.16f))
                            .clickable(onClick = onPreview)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(GaliaisIcons.Sparkles, contentDescription = null, tint = G.codeAccent, modifier = Modifier.size(11.5.dp))
                        Text(previewLabel, fontSize = 11.sp, color = G.codeAccent, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
                    }
                }
                val copyTint = if (copied) G.codeSuccess else G.codeMuted
                Row(
                    modifier = Modifier.clip(D.shape(6.dp)).clickable(role = Role.Button) {
                        scope.launch {
                            clipboard.setClipEntry(ClipData.newPlainText("code", copyText).toClipEntry())
                            copied = true
                        }
                    }.padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(if (copied) GaliaisIcons.Check else GaliaisIcons.Copy, contentDescription = null, tint = copyTint, modifier = Modifier.size(12.dp))
                    Text(
                        if (copied) "已复制" else if (truncationNotice != null) "复制全文" else "复制",
                        fontSize = 11.5.sp,
                        color = copyTint,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            }
            CodeContent(highlighted)
            if (truncationNotice != null) {
                DisableSelection {
                val noticeColor = remember(palette) {
                    ColorEngine.ensureTextContrast(palette.muted, palette.header, preferDarker = !palette.dark)
                }
                Hairline()
                Row(
                    modifier = Modifier.fillMaxWidth().background(G.codeHeader)
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(truncationNotice, fontSize = 11.sp, color = noticeColor, modifier = Modifier.weight(1f))
                    if (onViewFull != null) {
                        Text(
                            "查看完整内容",
                            fontSize = 11.sp,
                            color = palette.ink,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(D.shape(6.dp))
                                .background(palette.border.copy(alpha = if (palette.dark) 0.55f else 0.45f))
                                .clickable(role = Role.Button, onClick = onViewFull)
                                .padding(horizontal = 9.dp, vertical = 3.5.dp),
                        )
                    }
                }
                }
            }
        }
    }
}

@Composable
private fun inline(
    node: Node,
    overrideTextColor: Color? = null,
    stripLeadingChars: Int = 0,
    stripLeadingBreakAfterStrip: Boolean = false,
    strikethrough: Boolean = false,
    omitImages: Boolean = false,
    mathContext: ProtectedMarkdown? = null,
    baseFontSizeSp: Float = 15f,
): AnnotatedString = inlineNodes(
    nodes = remember(node) { node.children() },
    overrideTextColor = overrideTextColor,
    stripLeadingChars = stripLeadingChars,
    stripLeadingBreakAfterStrip = stripLeadingBreakAfterStrip,
    strikethrough = strikethrough,
    omitImages = omitImages,
    mathContext = mathContext,
    baseFontSizeSp = baseFontSizeSp,
)

@Composable
private fun inlineNodes(
    nodes: List<Node>,
    overrideTextColor: Color? = null,
    stripLeadingChars: Int = 0,
    stripLeadingBreakAfterStrip: Boolean = false,
    strikethrough: Boolean = false,
    omitImages: Boolean = false,
    mathContext: ProtectedMarkdown? = null,
    baseFontSizeSp: Float = 15f,
): AnnotatedString {
    val renderMath = RPrefs.renderMathFormulas
    val fileLinkHandler = LocalFileLinkHandler.current
    val sessionLinkHandler = LocalSessionLinkHandler.current
    val sessionTitleResolver = LocalSessionTitleResolver.current
    val imagePreview = LocalMarkdownImagePreview.current
    val uriHandler = LocalUriHandler.current
    val dark = G.dark
    val surfaceBg = G.surface
    val codeBg = overrideTextColor?.copy(alpha = 0.14f) ?: G.inlineCodeBg
    val codeFg = overrideTextColor ?: G.inlineCodeFg
    val kbdBg = overrideTextColor?.copy(alpha = 0.22f) ?: if (dark) G.border.copy(alpha = 0.72f) else G.border.copy(alpha = 0.55f)
    val mathBg = overrideTextColor?.copy(alpha = 0.16f) ?: if (dark) G.claudeTint.copy(alpha = 0.25f) else G.claudeTint.copy(alpha = 0.45f)
    val mathFg = overrideTextColor ?: G.ink
    val markBg = overrideTextColor?.copy(alpha = 0.22f) ?: if (dark) G.warning.copy(alpha = 0.30f) else G.warningTint
    val markFg = overrideTextColor ?: G.ink
    val linkColor = overrideTextColor ?: G.link
    val linkStyle = D.linkStyle
    val mutedColor = G.inkMuted
    val subtleColor = G.inkSubtle
    return remember(
        nodes, codeBg, codeFg, kbdBg, mathBg, mathFg, markBg, markFg, linkColor, linkStyle,
        mutedColor, subtleColor, surfaceBg, dark, overrideTextColor, baseFontSizeSp,
        renderMath, mathContext, fileLinkHandler, sessionLinkHandler, sessionTitleResolver, imagePreview, uriHandler,
        stripLeadingChars, stripLeadingBreakAfterStrip, strikethrough, omitImages,
    ) {
        buildMarkdownInlineAnnotatedString(
            nodes = nodes,
            cfg = InlineRenderConfig(
                codeBg = codeBg,
                codeFg = codeFg,
                kbdBg = kbdBg,
                mathBg = mathBg,
                mathFg = mathFg,
                markBg = markBg,
                markFg = markFg,
                linkColor = linkColor,
                linkStyle = linkStyle,
                mutedColor = mutedColor,
                subtleColor = subtleColor,
                surfaceBg = surfaceBg,
                dark = dark,
                overrideTextColor = overrideTextColor,
                baseFontSizeSp = baseFontSizeSp,
                renderMath = renderMath,
                mathContext = mathContext,
                fileLinkHandler = fileLinkHandler,
                resolveSessionLabel = { url ->
                    val target = ConversationKey.parseSessionLink(url)
                    target?.let { "↗ " + it.sessionBadgeLabel(sessionTitleResolver?.invoke(it)) }
                },
                openUrl = { url ->
                    val targetSession = ConversationKey.parseSessionLink(url)
                    if (targetSession != null && sessionLinkHandler != null) {
                        sessionLinkHandler(targetSession)
                    } else {
                        runCatching { uriHandler.openUri(url) }
                    }
                },
                openImage = imagePreview?.let { open -> { dest, alt -> open(MessageImage(dest, name = alt)) } },
            ),
            stripLeadingChars = stripLeadingChars,
            stripLeadingBreakAfterStrip = stripLeadingBreakAfterStrip,
            strikethrough = strikethrough,
            omitImages = omitImages,
        )
    }
}
