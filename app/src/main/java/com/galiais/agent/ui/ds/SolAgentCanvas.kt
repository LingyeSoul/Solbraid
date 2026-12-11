package com.galiais.agent.ui.ds

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.StatusGlyph
import com.galiais.agent.ui.rememberSolbraidHaptics
import kotlin.math.roundToInt

/**
 * Solbraid 扩展包 B（Part 2）：多 Agent 拓扑与时间轴画布组件。
 * 吸收 affectUI `Agent Branches / Agent Checkpoints / Trace Waterfall` 与 Beautiful UI `16 Flowchart`。
 */

@Immutable
data class SolBranchNode(
    val id: String,
    val label: String,
    val lane: Int = 0,
    val parentId: String? = null,
    val mergeToId: String? = null,
    val status: SolStatusKind = SolStatusKind.Completed,
    val isCheckpoint: Boolean = false,
    val meta: String = "",
)

@Immutable
data class SolBranchLayoutItem(
    val node: SolBranchNode,
    val rowIndex: Int,
    val laneIndex: Int,
    val laneCount: Int,
)

/** 纯函数将多 Agent 分叉节点归一化为稠密泳道坐标，保证越界/负数 lane 安全不崩溃。 */
fun layoutSolBranchGraph(nodes: List<SolBranchNode>): List<SolBranchLayoutItem> {
    if (nodes.isEmpty()) return emptyList()
    val distinctLanes = nodes.map { it.lane.coerceAtLeast(0) }.distinct().sorted()
    val laneMap = distinctLanes.withIndex().associate { (idx, raw) -> raw to idx }
    val laneCount = distinctLanes.size.coerceAtLeast(1)
    return nodes.mapIndexed { rowIndex, node ->
        SolBranchLayoutItem(
            node = node,
            rowIndex = rowIndex,
            laneIndex = laneMap[node.lane.coerceAtLeast(0)] ?: 0,
            laneCount = laneCount,
        )
    }
}

@Immutable
data class SolTraceSpan(
    val id: String,
    val label: String,
    val startMs: Long,
    val durationMs: Long,
    val depth: Int = 0,
    val status: SolStatusKind = SolStatusKind.Completed,
    val category: String = "",
)

@Immutable
data class SolWaterfallBar(
    val span: SolTraceSpan,
    val startFraction: Float,
    val widthFraction: Float,
)

/** 纯函数计算瀑布流时间条的归一化起点与最小可见宽度。 */
fun computeSolWaterfallBars(
    spans: List<SolTraceSpan>,
    minWidthFraction: Float = 0.03f,
): List<SolWaterfallBar> {
    if (spans.isEmpty()) return emptyList()
    val minStart = spans.minOf { it.startMs }
    val maxEnd = spans.maxOf { it.startMs + it.durationMs.coerceAtLeast(0L) }
    val totalMs = (maxEnd - minStart).coerceAtLeast(1L).toFloat()
    val safeMinW = minWidthFraction.coerceIn(0.01f, 0.25f)
    return spans.map { span ->
        val rawStart = ((span.startMs - minStart).toFloat() / totalMs).coerceIn(0f, 1f - safeMinW)
        val maxW = (1f - rawStart).coerceAtLeast(0f)
        val loW = minOf(safeMinW, maxW)
        val rawWidth = (span.durationMs.coerceAtLeast(0L).toFloat() / totalMs).coerceIn(loW, maxW)
        SolWaterfallBar(span = span, startFraction = rawStart, widthFraction = rawWidth)
    }
}

@Immutable
data class SolFlowNode(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val x: Float,
    val y: Float,
    val status: SolStatusKind = SolStatusKind.Completed,
)

@Immutable
data class SolFlowEdge(
    val fromId: String,
    val toId: String,
    val label: String = "",
)

@Immutable
data class SolCanvasViewport(
    val scale: Float = 1f,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
)

/** 纯函数将画布缩放与平移偏移钳位在可读范围内，避免用户拖丢工作流。 */
fun clampSolCanvasViewport(
    viewport: SolCanvasViewport,
    minScale: Float = 0.5f,
    maxScale: Float = 2.2f,
    maxPanPx: Float = 1_200f,
): SolCanvasViewport {
    val safeMin = if (minScale.isFinite()) minScale else 0.5f
    val safeMax = if (maxScale.isFinite()) maxScale else 2.2f
    val loScale = minOf(safeMin, safeMax)
    val hiScale = maxOf(safeMin, safeMax)
    val panBound = if (maxPanPx.isFinite()) maxPanPx.coerceAtLeast(0f) else 1_200f
    val rawScale = if (viewport.scale.isFinite()) viewport.scale else 1f
    val rawOx = if (viewport.offsetX.isFinite()) viewport.offsetX else 0f
    val rawOy = if (viewport.offsetY.isFinite()) viewport.offsetY else 0f
    return SolCanvasViewport(
        scale = rawScale.coerceIn(loScale, hiScale),
        offsetX = rawOx.coerceIn(-panBound, panBound),
        offsetY = rawOy.coerceIn(-panBound, panBound),
    )
}

/**
 * 多 Agent 分叉汇合与检查点轨迹图（对标 affectUI `Agent Branches / Agent Checkpoints`）：
 * 左侧 Canvas 绘制分泳道曲线与分叉/汇合线，右侧显示防挤压单行节点信息与检查点快捷回退按钮。
 */
@Composable
fun SolAgentBranchGraph(
    nodes: List<SolBranchNode>,
    modifier: Modifier = Modifier,
    onSelectNode: ((SolBranchNode) -> Unit)? = null,
    onRewindCheckpoint: ((SolBranchNode) -> Unit)? = null,
) {
    val g = G
    val d = D
    val layoutItems = remember(nodes) { layoutSolBranchGraph(nodes) }
    if (layoutItems.isEmpty()) {
        SolEmptyState(title = "暂无分支执行轨迹", icon = GaliaisIcons.GitBranch, modifier = modifier)
        return
    }
    val itemById = remember(layoutItems) { layoutItems.associateBy { it.node.id } }
    val rowHeight = 46.dp
    val laneWidth = 18.dp
    val railWidth = (layoutItems.first().laneCount * 18 + 14).coerceIn(32, 120).dp
    val palette = g.chartSeries.ifEmpty { listOf(g.accent) }

    Box(modifier = modifier.fillMaxWidth()) {
        Canvas(
            modifier = Modifier
                .width(railWidth)
                .height(rowHeight * layoutItems.size),
        ) {
            val rowPx = rowHeight.toPx()
            val lanePx = laneWidth.toPx()
            val xOf = { laneIdx: Int -> 12.dp.toPx() + laneIdx * lanePx }
            val yOf = { rowIdx: Int -> rowIdx * rowPx + rowPx / 2f }

            layoutItems.forEach { item ->
                val childColor = palette[item.laneIndex % palette.size]
                val cx = xOf(item.laneIndex)
                val cy = yOf(item.rowIndex)
                item.node.parentId?.let { pid ->
                    itemById[pid]?.let { parent ->
                        val px = xOf(parent.laneIndex)
                        val py = yOf(parent.rowIndex)
                        val path = Path().apply {
                            moveTo(px, py)
                            cubicTo(px, (py + cy) / 2f, cx, (py + cy) / 2f, cx, cy)
                        }
                        drawPath(path, color = childColor.copy(alpha = 0.72f), style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
                    }
                }
                item.node.mergeToId?.let { mid ->
                    itemById[mid]?.let { target ->
                        val mx = xOf(target.laneIndex)
                        val my = yOf(target.rowIndex)
                        val path = Path().apply {
                            moveTo(cx, cy)
                            cubicTo(cx, (cy + my) / 2f, mx, (cy + my) / 2f, mx, my)
                        }
                        drawPath(path, color = childColor.copy(alpha = 0.55f), style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round))
                    }
                }
            }

            layoutItems.forEach { item ->
                val laneColor = palette[item.laneIndex % palette.size]
                val cx = xOf(item.laneIndex)
                val cy = yOf(item.rowIndex)
                val r = if (item.node.isCheckpoint) 5.5.dp.toPx() else 4.2.dp.toPx()
                drawCircle(color = g.canvas, radius = r + 2.dp.toPx(), center = Offset(cx, cy))
                drawCircle(color = laneColor, radius = r, center = Offset(cx, cy))
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = railWidth),
        ) {
            layoutItems.forEach { item ->
                val node = item.node
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(rowHeight)
                        .clip(d.shape(9.dp))
                        .let { if (onSelectNode != null) it.clickable(role = Role.Button) { onSelectNode(node) } else it }
                        .padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SolSpacing.Xs),
                ) {
                    StatusGlyph(
                        visual = solStatusVisual(node.status),
                        color = rememberSolToneColors(solStatusTone(node.status), SolButtonVariant.Solid).container,
                        size = 13.dp,
                    )
                    SolSingleLineText(
                        text = node.label,
                        color = g.ink,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (node.isCheckpoint) FontWeight.SemiBold else FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                    )
                    if (node.meta.isNotBlank()) {
                        SolSingleLineText(
                            text = node.meta,
                            color = g.inkSubtle,
                            style = MaterialTheme.typography.labelSmall,
                            tabularNumbers = true,
                        )
                    }
                    if (node.isCheckpoint && onRewindCheckpoint != null) {
                        SolChip(
                            text = "回退",
                            onClick = { onRewindCheckpoint(node) },
                            tone = SolTone.Accent,
                            size = SolSize.Xs,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 多 Agent / 工具调用耗时瀑布流（对标 affectUI `Trace Waterfall`）：
 * 支持深度缩进、归一化时间轴定位条、状态着色与 `tnum` 耗时统计。
 */
@Composable
fun SolTraceWaterfall(
    spans: List<SolTraceSpan>,
    modifier: Modifier = Modifier,
    onSelectSpan: ((SolTraceSpan) -> Unit)? = null,
) {
    val g = G
    val d = D
    val bars = remember(spans) { computeSolWaterfallBars(spans) }
    if (bars.isEmpty()) {
        SolEmptyState(title = "暂无执行耗时追踪", icon = GaliaisIcons.Activity, modifier = modifier)
        return
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(d.space(SolSpacing.Xs)),
    ) {
        bars.forEach { bar ->
            val span = bar.span
            val tone = solStatusTone(span.status)
            val fillColor = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Solid).container
            val indentDp = (span.depth.coerceIn(0, 4) * 10).dp
            val durationLabel = if (span.durationMs < 1_000L) "${span.durationMs}ms" else formatSolElapsedShort(span.durationMs)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(d.shape(9.dp))
                    .background(g.surfaceSubtle.copy(alpha = if (g.dark) 0.45f else 0.55f))
                    .let { if (onSelectSpan != null) it.clickable(role = Role.Button) { onSelectSpan(span) } else it }
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = indentDp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SolSpacing.Xs),
                ) {
                    StatusGlyph(visual = solStatusVisual(span.status), color = fillColor, size = 12.dp)
                    SolSingleLineText(
                        text = span.label,
                        color = g.ink,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                    )
                    if (span.category.isNotBlank()) {
                        SolBadge(text = span.category, tone = SolTone.Neutral)
                    }
                    SolSingleLineText(
                        text = durationLabel,
                        color = g.inkMuted,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        tabularNumbers = true,
                    )
                }
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp),
                ) {
                    drawRoundRect(
                        color = g.border.copy(alpha = 0.45f),
                        cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
                    )
                    drawRoundRect(
                        color = fillColor,
                        topLeft = Offset(this.size.width * bar.startFraction, 0f),
                        size = Size(this.size.width * bar.widthFraction, this.size.height),
                        cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
                    )
                }
            }
        }
    }
}

/** 纯函数计算缩放平移画布下某节点锚点的屏幕像素坐标（统一 dp * density * scale + panPx）。 */
fun computeSolFlowEdgePoint(
    nodeDp: Float,
    offsetDp: Float,
    density: Float,
    scale: Float,
    panPx: Float,
): Float = (nodeDp + offsetDp) * density * scale + panPx

/**
 * 可缩放平移的工作流节点画布（对标 Beautiful UI `16 Flowchart`）：
 * 点阵背景 + 三次贝塞尔有向连线 + 双指缩放/单指平移 + 一键视角复位。
 */
@Composable
fun SolFlowchartCanvas(
    nodes: List<SolFlowNode>,
    edges: List<SolFlowEdge>,
    modifier: Modifier = Modifier,
    heightDp: Int = 260,
    onSelectNode: ((SolFlowNode) -> Unit)? = null,
) {
    val g = G
    val d = D
    val density = LocalDensity.current.density
    val haptics = rememberSolbraidHaptics()
    var scale by remember { mutableFloatStateOf(1f) }
    var offsetX by remember { mutableFloatStateOf(0f) }
    var offsetY by remember { mutableFloatStateOf(0f) }
    val nodeMap = remember(nodes) { nodes.associateBy { it.id } }
    val shape = d.cardShape

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(heightDp.dp)
            .clip(shape)
            .background(g.surfaceSubtle.copy(alpha = if (g.dark) 0.55f else 0.65f))
            .border(d.borderWidth, g.border, shape)
            .clipToBounds()
            .pointerInput(Unit) {
                detectTransformGestures { _, pan, zoom, _ ->
                    val next = clampSolCanvasViewport(
                        SolCanvasViewport(
                            scale = scale * zoom,
                            offsetX = offsetX + pan.x,
                            offsetY = offsetY + pan.y,
                        ),
                    )
                    scale = next.scale
                    offsetX = next.offsetX
                    offsetY = next.offsetY
                }
            },
    ) {
        Canvas(Modifier.matchParentSize()) {
            val step = 20.dp.toPx()
            val dotColor = g.borderStrong.copy(alpha = 0.35f)
            var gx = (offsetX % step + step) % step
            while (gx < this.size.width) {
                var gy = (offsetY % step + step) % step
                while (gy < this.size.height) {
                    drawCircle(color = dotColor, radius = 1.dp.toPx(), center = Offset(gx, gy))
                    gy += step
                }
                gx += step
            }

            edges.forEach { edge ->
                val from = nodeMap[edge.fromId] ?: return@forEach
                val to = nodeMap[edge.toId] ?: return@forEach
                val sx = computeSolFlowEdgePoint(from.x, 136f, density, scale, offsetX)
                val sy = computeSolFlowEdgePoint(from.y, 28f, density, scale, offsetY)
                val ex = computeSolFlowEdgePoint(to.x, 0f, density, scale, offsetX)
                val ey = computeSolFlowEdgePoint(to.y, 28f, density, scale, offsetY)
                val midX = (sx + ex) / 2f
                val path = Path().apply {
                    moveTo(sx, sy)
                    cubicTo(midX, sy, midX, ey, ex, ey)
                }
                drawPath(path, color = g.accent.copy(alpha = 0.68f), style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round))
                drawCircle(color = g.accent, radius = 3.dp.toPx(), center = Offset(ex, ey))
            }
        }

        nodes.forEach { node ->
            val tone = solStatusTone(node.status)
            val accent = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Solid).container
            val cardShape = d.shape(10.dp)
            Row(
                modifier = Modifier
                    .offset {
                        IntOffset(
                            (node.x * density * scale + offsetX).roundToInt(),
                            (node.y * density * scale + offsetY).roundToInt(),
                        )
                    }
                    .graphicsLayer {
                        transformOrigin = TransformOrigin(0f, 0f)
                        scaleX = scale
                        scaleY = scale
                    }
                    .width(136.dp)
                    .defaultMinSize(minHeight = 56.dp)
                    .clip(cardShape)
                    .background(g.surface)
                    .border(d.borderWidth, accent.copy(alpha = 0.55f), cardShape)
                    .let { if (onSelectNode != null) it.clickable(role = Role.Button) { haptics.clockTick(); onSelectNode(node) } else it }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatusGlyph(visual = solStatusVisual(node.status), color = accent, size = 14.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SolSingleLineText(
                        text = node.title,
                        color = g.ink,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (node.subtitle.isNotBlank()) {
                        SolSingleLineText(
                            text = node.subtitle,
                            color = g.inkMuted,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
        }

        if (scale != 1f || offsetX != 0f || offsetY != 0f) {
            SolButton(
                text = "重置视角",
                onClick = { scale = 1f; offsetX = 0f; offsetY = 0f },
                variant = SolButtonVariant.Tonal,
                tone = SolTone.Neutral,
                size = SolSize.Xs,
                leadingIcon = GaliaisIcons.Refresh,
                modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp),
            )
        }
    }
}
