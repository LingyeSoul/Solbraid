package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

@Immutable
data class NativeChartSeries(
    val name: String,
    val values: List<Double>,
    val color: Color? = null,
)

@Immutable
data class NativePieSlice(
    val id: String,
    val label: String,
    val value: Double,
    val color: Color? = null,
    val detail: String = "",
)

@Composable
internal fun nativeChartPalette(): List<Color> = listOf(
    G.accent,
    G.success,
    G.claude,
    G.codex,
    G.warning,
    G.artifact,
    G.danger,
)

internal fun formatChartCompactValue(v: Double, unit: String = ""): String {
    if (!v.isFinite()) return "0$unit"
    val abs = kotlin.math.abs(v)
    val base = when {
        abs >= 1_000_000.0 -> {
            val s = String.format("%.1f", v / 1_000_000.0)
            s.removeSuffix(".0") + "M"
        }
        abs >= 1_000.0 -> {
            val s = String.format("%.1f", v / 1_000.0)
            s.removeSuffix(".0") + "k"
        }
        abs >= 100.0 || v % 1.0 == 0.0 -> v.roundToInt().toString()
        abs >= 1.0 -> String.format("%.2f", v).trimEnd('0').trimEnd('.')
        else -> String.format("%.3f", v).trimEnd('0').trimEnd('.')
    }
    return "$base$unit"
}

/** 原生交互式折线/面积图：支持触摸拖动十字准线、多系列图例开关与渐变填充。 */
@Composable
fun NativeLineAreaChart(
    labels: List<String>,
    series: List<NativeChartSeries>,
    modifier: Modifier = Modifier,
    unit: String = "",
    filled: Boolean = true,
    height: Dp = 172.dp,
    onSelectIndex: ((Int) -> Unit)? = null,
) {
    val palette = nativeChartPalette()
    var hidden by remember(series) { mutableStateOf(emptySet<Int>()) }
    var selectedIdx by remember(labels.size) { mutableIntStateOf((labels.lastIndex).coerceAtLeast(0)) }
    val active = series.mapIndexedNotNull { idx, s -> if (idx in hidden) null else (idx to s) }
    val count = maxOf(labels.size, series.maxOfOrNull { it.values.size } ?: 0)
    if (count == 0 || series.isEmpty()) return

    val allVals = active.flatMap { it.second.values }.filter { it.isFinite() }
    val minV = minOf(0.0, allVals.minOrNull() ?: 0.0)
    val maxV = maxOf(minV + 1e-6, allVals.maxOrNull() ?: 1.0)
    val gridColor = G.border
    val surfaceColor = G.surface

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (selectedIdx in 0 until count) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    labels.getOrNull(selectedIdx).orEmpty().ifBlank { "#${selectedIdx + 1}" },
                    fontFamily = Mono,
                    fontSize = 11.sp,
                    color = G.inkMuted,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    active.forEach { (idx, s) ->
                        val c = s.color ?: palette[idx % palette.size]
                        val v = s.values.getOrNull(selectedIdx) ?: 0.0
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Box(Modifier.size(7.dp).clip(CircleShape).background(c))
                            Text(
                                "${if (series.size > 1) "${s.name} " else ""}${formatChartCompactValue(v, unit)}",
                                fontFamily = Mono,
                                fontSize = 11.sp,
                                color = G.ink,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
            }
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(height)
                .pointerInput(count) {
                    detectTapGestures { pos ->
                        if (count <= 1) { selectedIdx = 0; onSelectIndex?.invoke(0); return@detectTapGestures }
                        val idx = ((pos.x / size.width.coerceAtLeast(1)) * (count - 1)).roundToInt().coerceIn(0, count - 1)
                        selectedIdx = idx
                        onSelectIndex?.invoke(idx)
                    }
                }
                .pointerInput(count) {
                    detectHorizontalDragGestures { change, _ ->
                        change.consume()
                        if (count <= 1) return@detectHorizontalDragGestures
                        val idx = ((change.position.x / size.width.coerceAtLeast(1)) * (count - 1)).roundToInt().coerceIn(0, count - 1)
                        if (idx != selectedIdx) {
                            selectedIdx = idx
                            onSelectIndex?.invoke(idx)
                        }
                    }
                },
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val padTop = 10.dp.toPx()
                val padBottom = 8.dp.toPx()
                val padH = 6.dp.toPx()
                val plotW = (size.width - padH * 2).coerceAtLeast(1f)
                val plotH = (size.height - padTop - padBottom).coerceAtLeast(1f)
                val range = (maxV - minV).coerceAtLeast(1e-6)
                fun xOf(i: Int) = if (count <= 1) padH + plotW / 2f else padH + plotW * (i.toFloat() / (count - 1))
                fun yOf(v: Double) = padTop + plotH * (1f - ((v - minV) / range).toFloat().coerceIn(0f, 1f))

                for (step in 0..3) {
                    val y = padTop + plotH * (step / 3f)
                    drawLine(gridColor.copy(alpha = 0.55f), Offset(padH, y), Offset(size.width - padH, y), strokeWidth = 1.dp.toPx())
                }
                if (selectedIdx in 0 until count) {
                    val sx = xOf(selectedIdx)
                    drawLine(gridColor, Offset(sx, padTop), Offset(sx, padTop + plotH), strokeWidth = 1.2.dp.toPx())
                }
                active.forEach { (idx, s) ->
                    val c = s.color ?: palette[idx % palette.size]
                    val pts = s.values.mapIndexed { i, v -> Offset(xOf(i), yOf(v)) }
                    if (pts.isEmpty()) return@forEach
                    val linePath = Path().apply {
                        moveTo(pts[0].x, pts[0].y)
                        for (i in 1 until pts.size) {
                            val prev = pts[i - 1]
                            val cur = pts[i]
                            val midX = (prev.x + cur.x) / 2f
                            cubicTo(midX, prev.y, midX, cur.y, cur.x, cur.y)
                        }
                    }
                    if (filled && pts.size >= 2) {
                        val areaPath = Path().apply {
                            addPath(linePath)
                            lineTo(pts.last().x, padTop + plotH)
                            lineTo(pts.first().x, padTop + plotH)
                            close()
                        }
                        drawPath(
                            areaPath,
                            brush = Brush.verticalGradient(listOf(c.copy(alpha = 0.24f), c.copy(alpha = 0.02f)), padTop, padTop + plotH),
                        )
                    }
                    drawPath(linePath, color = c, style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                    pts.getOrNull(selectedIdx)?.let { p ->
                        drawCircle(surfaceColor, radius = 5.dp.toPx(), center = p)
                        drawCircle(c, radius = 3.5.dp.toPx(), center = p)
                    }
                }
            }
        }
        if (labels.size >= 2) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(labels.first(), fontFamily = Mono, fontSize = 10.sp, color = G.inkSubtle, maxLines = 1)
                if (labels.size >= 3) {
                    Text(labels[labels.size / 2], fontFamily = Mono, fontSize = 10.sp, color = G.inkSubtle, maxLines = 1)
                }
                Text(labels.last(), fontFamily = Mono, fontSize = 10.sp, color = G.inkSubtle, maxLines = 1)
            }
        }
        if (series.size > 1) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                series.forEachIndexed { idx, s ->
                    val activeSeries = idx !in hidden
                    val c = s.color ?: palette[idx % palette.size]
                    SelectableChip(
                        text = s.name,
                        selected = activeSeries,
                        onClick = { hidden = if (activeSeries) hidden + idx else hidden - idx },
                    )
                }
            }
        }
    }
}

/** 原生交互式柱状图（支持分组/堆叠与点选高亮明细）。 */
@Composable
fun NativeBarChart(
    labels: List<String>,
    series: List<NativeChartSeries>,
    modifier: Modifier = Modifier,
    unit: String = "",
    stacked: Boolean = false,
    height: Dp = 164.dp,
    onSelectIndex: ((Int) -> Unit)? = null,
) {
    val palette = nativeChartPalette()
    val count = maxOf(labels.size, series.maxOfOrNull { it.values.size } ?: 0)
    if (count == 0 || series.isEmpty()) return
    var selectedIdx by remember(count) { mutableIntStateOf(count - 1) }
    val maxVal = if (stacked) {
        (0 until count).maxOfOrNull { i -> series.sumOf { (it.values.getOrNull(i) ?: 0.0).coerceAtLeast(0.0) } }?.coerceAtLeast(1e-6) ?: 1.0
    } else {
        series.flatMap { it.values }.maxOfOrNull { it.coerceAtLeast(0.0) }?.coerceAtLeast(1e-6) ?: 1.0
    }
    val gridColor = G.border

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (selectedIdx in 0 until count) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(labels.getOrNull(selectedIdx) ?: "#${selectedIdx + 1}", fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted, fontWeight = FontWeight.SemiBold)
                FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    series.forEachIndexed { idx, s ->
                        val c = s.color ?: palette[idx % palette.size]
                        val v = s.values.getOrNull(selectedIdx) ?: 0.0
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Box(Modifier.size(7.dp).clip(CircleShape).background(c))
                            Text("${if (series.size > 1) "${s.name} " else ""}${formatChartCompactValue(v, unit)}", fontFamily = Mono, fontSize = 11.sp, color = G.ink)
                        }
                    }
                }
            }
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(height)
                .pointerInput(count) {
                    detectTapGestures { pos ->
                        val idx = ((pos.x / size.width.coerceAtLeast(1)) * count).toInt().coerceIn(0, count - 1)
                        selectedIdx = idx
                        onSelectIndex?.invoke(idx)
                    }
                },
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val padV = 8.dp.toPx()
                val plotH = (size.height - padV * 2).coerceAtLeast(1f)
                val slotW = size.width / count.toFloat()
                for (step in 0..3) {
                    val y = padV + plotH * (step / 3f)
                    drawLine(gridColor.copy(alpha = 0.5f), Offset(0f, y), Offset(size.width, y), strokeWidth = 1.dp.toPx())
                }
                for (i in 0 until count) {
                    val alpha = if (i == selectedIdx) 1f else 0.72f
                    val groupW = (slotW * 0.72f).coerceAtLeast(4f)
                    val left = i * slotW + (slotW - groupW) / 2f
                    if (stacked) {
                        var bottomY = padV + plotH
                        series.forEachIndexed { si, s ->
                            val v = (s.values.getOrNull(i) ?: 0.0).coerceAtLeast(0.0)
                            val bh = (v / maxVal).toFloat() * plotH
                            if (bh > 0.5f) {
                                val c = (s.color ?: palette[si % palette.size]).copy(alpha = alpha)
                                drawRoundRect(c, Offset(left, bottomY - bh), Size(groupW, bh), CornerRadius(3.dp.toPx(), 3.dp.toPx()))
                                bottomY -= bh
                            }
                        }
                    } else {
                        val gap = 2.dp.toPx()
                        val barW = ((groupW - gap * (series.size - 1)) / series.size).coerceAtLeast(3f)
                        series.forEachIndexed { si, s ->
                            val v = (s.values.getOrNull(i) ?: 0.0).coerceAtLeast(0.0)
                            val bh = ((v / maxVal).toFloat() * plotH).coerceAtLeast(2f)
                            val c = (s.color ?: palette[si % palette.size]).copy(alpha = alpha)
                            drawRoundRect(c, Offset(left + si * (barW + gap), padV + plotH - bh), Size(barW, bh), CornerRadius(3.dp.toPx(), 3.dp.toPx()))
                        }
                    }
                }
            }
        }
        if (labels.isNotEmpty()) {
            val step = (labels.size / 6).coerceAtLeast(1)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                labels.filterIndexed { i, _ -> i % step == 0 || i == labels.lastIndex }.take(7).forEach { lbl ->
                    Text(lbl.take(8), fontFamily = Mono, fontSize = 10.sp, color = G.inkSubtle, maxLines = 1)
                }
            }
        }
    }
}

/** 原生交互式环形占比图（支持点选分片高亮并查看明细）。 */
@Composable
fun NativeDonutChart(
    slices: List<NativePieSlice>,
    modifier: Modifier = Modifier,
    unit: String = "",
    centerLabel: String = "总计",
    size: Dp = 132.dp,
    onSelectSlice: ((NativePieSlice) -> Unit)? = null,
) {
    val palette = nativeChartPalette()
    val valid = slices.filter { it.value > 0.0 }
    if (valid.isEmpty()) return
    val total = valid.sumOf { it.value }.coerceAtLeast(1e-9)
    var selectedId by remember(valid) { mutableStateOf<String?>(null) }
    val selected = valid.firstOrNull { it.id == selectedId }
    val trackColor = G.surfaceSubtle

    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier
                .size(size)
                .pointerInput(valid) {
                    detectTapGestures { pos ->
                        val cx = this@pointerInput.size.width / 2f
                        val cy = this@pointerInput.size.height / 2f
                        val dist = hypot(pos.x - cx, pos.y - cy)
                        if (dist < this@pointerInput.size.width * 0.22f) { selectedId = null; return@detectTapGestures }
                        var deg = Math.toDegrees(atan2((pos.y - cy).toDouble(), (pos.x - cx).toDouble())) + 90.0
                        if (deg < 0) deg += 360.0
                        var acc = 0.0
                        for (s in valid) {
                            val sweep = (s.value / total) * 360.0
                            if (deg >= acc && deg <= acc + sweep) {
                                selectedId = if (selectedId == s.id) null else s.id
                                onSelectSlice?.invoke(s)
                                break
                            }
                            acc += sweep
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val stroke = 18.dp.toPx()
                val pad = stroke / 2f + 4.dp.toPx()
                val arcSize = Size(this.size.width - pad * 2, this.size.height - pad * 2)
                drawArc(trackColor, 0f, 360f, false, Offset(pad, pad), arcSize, style = Stroke(stroke))
                var startAngle = -90f
                valid.forEachIndexed { idx, s ->
                    val sweep = ((s.value / total) * 360.0).toFloat()
                    val isSel = selectedId == s.id
                    val c = (s.color ?: palette[idx % palette.size]).copy(alpha = if (selectedId == null || isSel) 1f else 0.35f)
                    drawArc(
                        color = c,
                        startAngle = startAngle,
                        sweepAngle = (sweep - if (valid.size > 1) 1.5f else 0f).coerceAtLeast(1f),
                        useCenter = false,
                        topLeft = Offset(pad, pad),
                        size = arcSize,
                        style = Stroke(width = if (isSel) stroke + 3.dp.toPx() else stroke, cap = StrokeCap.Butt),
                    )
                    startAngle += sweep
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    if (selected != null) "${((selected.value / total) * 100).roundToInt()}%" else formatChartCompactValue(total, unit),
                    fontFamily = Mono,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = G.ink,
                    maxLines = 1,
                )
                Text(
                    selected?.label?.take(8) ?: centerLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = G.inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            valid.take(6).forEachIndexed { idx, s ->
                val c = s.color ?: palette[idx % palette.size]
                val pct = (s.value / total) * 100.0
                val isSel = selectedId == s.id
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(D.shape(6.dp))
                        .background(if (isSel) G.accentContainer.copy(alpha = 0.55f) else Color.Transparent)
                        .clickable {
                            selectedId = if (isSel) null else s.id
                            onSelectSlice?.invoke(s)
                        }
                        .padding(horizontal = 4.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(c))
                    Text(s.label, style = MaterialTheme.typography.labelSmall, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text("${String.format("%.0f", pct)}%", fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted)
                }
            }
        }
    }
}

/** 原生轻量火花线（用于 KPI、延迟走势与 Linux 实时 CPU/内存监控）。 */
@Composable
fun NativeSparkline(
    values: List<Double>,
    modifier: Modifier = Modifier,
    color: Color = G.accent,
    height: Dp = 32.dp,
) {
    if (values.size < 2) return
    val minV = values.minOrNull() ?: 0.0
    val maxV = (values.maxOrNull() ?: 1.0).coerceAtLeast(minV + 1e-6)
    Canvas(modifier.fillMaxWidth().height(height)) {
        val pad = 2.dp.toPx()
        val plotW = (size.width - pad * 2).coerceAtLeast(1f)
        val plotH = (size.height - pad * 2).coerceAtLeast(1f)
        val range = (maxV - minV).coerceAtLeast(1e-6)
        val pts = values.mapIndexed { i, v ->
            Offset(
                pad + plotW * (i.toFloat() / (values.size - 1)),
                pad + plotH * (1f - ((v - minV) / range).toFloat().coerceIn(0f, 1f)),
            )
        }
        val path = Path().apply {
            moveTo(pts[0].x, pts[0].y)
            for (i in 1 until pts.size) lineTo(pts[i].x, pts[i].y)
        }
        val fill = Path().apply {
            addPath(path)
            lineTo(pts.last().x, pad + plotH)
            lineTo(pts.first().x, pad + plotH)
            close()
        }
        drawPath(fill, Brush.verticalGradient(listOf(color.copy(alpha = 0.22f), Color.Transparent)))
        drawPath(path, color = color, style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawCircle(color, radius = 2.5.dp.toPx(), center = pts.last())
    }
}

/** 原生半圆弧仪表盘（配额 / CPU / 内存 / 缓存命中率）。 */
@Composable
fun NativeGaugeChart(
    value: Float,
    label: String,
    valueText: String,
    modifier: Modifier = Modifier,
    color: Color = G.accent,
    size: Dp = 96.dp,
) {
    val frac = value.coerceIn(0f, 1f)
    val track = G.surfaceSubtle
    Box(modifier.size(width = size, height = size * 0.68f), contentAlignment = Alignment.BottomCenter) {
        Canvas(Modifier.fillMaxSize()) {
            val stroke = 9.dp.toPx()
            val d = kotlin.math.min(this.size.width - stroke, (this.size.height - stroke / 2f) * 2f).coerceAtLeast(16f)
            val topLeft = Offset((this.size.width - d) / 2f, stroke / 2f)
            val arcSize = Size(d, d)
            drawArc(track, 180f, 180f, false, topLeft, arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
            drawArc(color, 180f, 180f * frac, false, topLeft, arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(bottom = 2.dp)) {
            Text(valueText, fontFamily = Mono, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = G.ink, maxLines = 1)
            Text(label, style = MaterialTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}


@Immutable
data class NativeDagNode(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val status: String = "pending",
    val layer: Int = -1,
    val badge: String = "",
)

@Immutable
data class NativeDagEdge(
    val fromId: String,
    val toId: String,
    val label: String = "",
)

/** 为有向图计算拓扑分层（安全处理环路与显式层号）。 */
internal fun computeDagLayers(
    nodes: List<NativeDagNode>,
    edges: List<NativeDagEdge>,
): Map<String, Int> {
    if (nodes.isEmpty()) return emptyMap()
    val validIds = nodes.mapTo(LinkedHashSet()) { it.id }
    val explicit = nodes.filter { it.layer >= 0 }.associate { it.id to it.layer }
    val indegree = validIds.associateWith { 0 }.toMutableMap()
    val adj = validIds.associateWith { mutableListOf<String>() }
    edges.forEach { e ->
        if (e.fromId != e.toId && e.fromId in validIds && e.toId in validIds) {
            adj[e.fromId]?.add(e.toId)
            indegree[e.toId] = (indegree[e.toId] ?: 0) + 1
        }
    }
    val layers = mutableMapOf<String, Int>()
    val queue = ArrayDeque<String>()
    nodes.forEach { n ->
        if ((indegree[n.id] ?: 0) == 0) {
            layers[n.id] = explicit[n.id] ?: 0
            queue.add(n.id)
        }
    }
    var visited = 0
    while (queue.isNotEmpty() && visited < nodes.size * 4) {
        val cur = queue.removeFirst()
        visited++
        val curLayer = layers[cur] ?: 0
        for (nxt in adj[cur].orEmpty()) {
            val candidate = explicit[nxt] ?: (curLayer + 1)
            layers[nxt] = maxOf(layers[nxt] ?: 0, candidate)
            val rem = (indegree[nxt] ?: 1) - 1
            indegree[nxt] = rem
            if (rem == 0) queue.add(nxt)
        }
    }
    var fallbackLayer = (layers.values.maxOrNull() ?: -1) + 1
    nodes.forEach { n ->
        if (n.id !in layers) {
            layers[n.id] = explicit[n.id] ?: fallbackLayer++
        }
    }
    return layers
}

/** 原生交互式 DAG 依赖拓扑图：自动分层、贝塞尔有向连线、状态色标、点击节点交互。 */
@Composable
fun NativeDagGraphView(
    nodes: List<NativeDagNode>,
    edges: List<NativeDagEdge>,
    modifier: Modifier = Modifier,
    selectedNodeId: String? = null,
    onNodeClick: ((NativeDagNode) -> Unit)? = null,
) {
    if (nodes.isEmpty()) return
    val layerMap = remember(nodes, edges) { computeDagLayers(nodes, edges) }
    val columns = remember(nodes, layerMap) {
        nodes.groupBy { layerMap[it.id] ?: 0 }.toSortedMap().values.toList()
    }
    val nodeW = 132.dp
    val nodeH = 58.dp
    val colGap = 40.dp
    val rowGap = 14.dp
    val pad = 12.dp
    val maxRows = columns.maxOfOrNull { it.size } ?: 1
    val totalW = pad * 2 + nodeW * columns.size + colGap * (columns.size - 1).coerceAtLeast(0)
    val totalH = pad * 2 + nodeH * maxRows + rowGap * (maxRows - 1).coerceAtLeast(0)
    val density = LocalDensity.current
    val positions = remember(columns, density) {
        val map = mutableMapOf<String, Offset>()
        val nw = with(density) { nodeW.toPx() }
        val nh = with(density) { nodeH.toPx() }
        val cg = with(density) { colGap.toPx() }
        val rg = with(density) { rowGap.toPx() }
        val pd = with(density) { pad.toPx() }
        val totalHeightPx = with(density) { totalH.toPx() }
        columns.forEachIndexed { colIdx, colNodes ->
            val colH = colNodes.size * nh + (colNodes.size - 1).coerceAtLeast(0) * rg
            val startY = ((totalHeightPx - colH) / 2f).coerceAtLeast(pd)
            colNodes.forEachIndexed { rowIdx, node ->
                val x = pd + colIdx * (nw + cg)
                val y = startY + rowIdx * (nh + rg)
                map[node.id] = Offset(x, y)
            }
        }
        map
    }
    val edgeColor = G.borderStrong
    val activeEdgeColor = G.accent

    Box(modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
        Box(Modifier.width(totalW).height(totalH)) {
            Canvas(Modifier.fillMaxSize()) {
                val nw = nodeW.toPx()
                val nh = nodeH.toPx()
                edges.forEach { edge ->
                    val from = positions[edge.fromId] ?: return@forEach
                    val to = positions[edge.toId] ?: return@forEach
                    val p0 = Offset(from.x + nw, from.y + nh / 2f)
                    val p3 = Offset(to.x, to.y + nh / 2f)
                    val dx = ((p3.x - p0.x) * 0.5f).coerceAtLeast(18.dp.toPx())
                    val isHi = selectedNodeId != null && (edge.fromId == selectedNodeId || edge.toId == selectedNodeId)
                    val c = if (isHi) activeEdgeColor else edgeColor
                    val path = Path().apply {
                        moveTo(p0.x, p0.y)
                        cubicTo(p0.x + dx, p0.y, p3.x - dx, p3.y, p3.x - 4.dp.toPx(), p3.y)
                    }
                    drawPath(path, color = c, style = Stroke(width = if (isHi) 2.2.dp.toPx() else 1.4.dp.toPx(), cap = StrokeCap.Round))
                    val arrow = Path().apply {
                        moveTo(p3.x, p3.y)
                        lineTo(p3.x - 6.dp.toPx(), p3.y - 3.5.dp.toPx())
                        lineTo(p3.x - 6.dp.toPx(), p3.y + 3.5.dp.toPx())
                        close()
                    }
                    drawPath(arrow, color = c)
                }
            }
            nodes.forEach { node ->
                val pos = positions[node.id] ?: return@forEach
                val isSel = selectedNodeId == node.id
                val statusColor = when (node.status.lowercase()) {
                    "done", "completed", "passed", "success", "ok" -> G.success
                    "running", "active", "in_progress", "working" -> G.accent
                    "failed", "error", "blocked", "rejected" -> G.danger
                    "review", "warning", "pending_review" -> G.warning
                    else -> G.inkSubtle
                }
                Surface(
                    shape = D.shape(10.dp),
                    color = if (isSel) G.accentContainer else G.surface,
                    border = BorderStroke(if (isSel) 1.5.dp else 1.dp, if (isSel) G.accent else statusColor.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .offset { IntOffset(pos.x.roundToInt(), pos.y.roundToInt()) }
                        .size(nodeW, nodeH)
                        .clip(D.shape(10.dp))
                        .clickable(enabled = onNodeClick != null) { onNodeClick?.invoke(node) },
                ) {
                    Row(Modifier.fillMaxSize()) {
                        Box(Modifier.width(4.dp).fillMaxHeight().background(statusColor))
                        Column(
                            Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    node.title,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = G.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (node.badge.isNotBlank()) {
                                    Text(node.badge, fontFamily = Mono, fontSize = 9.sp, color = statusColor, maxLines = 1)
                                }
                            }
                            if (node.subtitle.isNotBlank()) {
                                Text(
                                    node.subtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = G.inkMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Immutable
data class NativeSwimlaneItem(
    val id: String,
    val lane: String,
    val label: String,
    val startMs: Long,
    val endMs: Long,
    val color: Color? = null,
    val status: String = "",
)

/** 原生并行甘特/泳道时间轴（多 Agent 编排 / 构建阶段 / SDUI timeline）。 */
@Composable
fun NativeSwimlaneTimeline(
    items: List<NativeSwimlaneItem>,
    modifier: Modifier = Modifier,
    onItemClick: ((NativeSwimlaneItem) -> Unit)? = null,
) {
    if (items.isEmpty()) return
    val palette = nativeChartPalette()
    val minStart = items.minOf { it.startMs }
    val maxEnd = items.maxOf { maxOf(it.endMs, it.startMs + 1L) }
    val span = (maxEnd - minStart).coerceAtLeast(1L).toFloat()
    val lanes = remember(items) { items.groupBy { it.lane.ifBlank { "默认泳道" } } }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        lanes.entries.forEachIndexed { laneIdx, (laneName, laneItems) ->
            val laneColor = palette[laneIdx % palette.size]
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(laneName, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = G.inkMuted)
                laneItems.forEach { item ->
                    val startFrac = ((item.startMs - minStart) / span).coerceIn(0f, 0.96f)
                    val endFrac = ((maxOf(item.endMs, item.startMs + 1L) - minStart) / span).coerceIn(startFrac + 0.04f, 1f)
                    val durMs = (item.endMs - item.startMs).coerceAtLeast(0L)
                    val durLabel = when {
                        durMs >= 60_000L -> "${durMs / 60_000L}m${(durMs % 60_000L) / 1000L}s"
                        durMs >= 1_000L -> String.format("%.1fs", durMs / 1000.0)
                        else -> "${durMs}ms"
                    }
                    val barColor = item.color ?: when (item.status.lowercase()) {
                        "done", "completed", "passed" -> G.success
                        "failed", "error" -> G.danger
                        "running", "active" -> G.accent
                        else -> laneColor
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(D.shape(8.dp))
                            .clickable(enabled = onItemClick != null) { onItemClick?.invoke(item) }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            Modifier
                                .weight(1f)
                                .height(22.dp)
                                .clip(D.shape(6.dp))
                                .background(G.surfaceSubtle),
                        ) {
                            Canvas(Modifier.fillMaxSize()) {
                                val x = size.width * startFrac
                                val w = (size.width * (endFrac - startFrac)).coerceAtLeast(10.dp.toPx())
                                drawRoundRect(
                                    color = barColor.copy(alpha = 0.85f),
                                    topLeft = Offset(x, 2.dp.toPx()),
                                    size = Size(w.coerceAtMost(size.width - x), size.height - 4.dp.toPx()),
                                    cornerRadius = CornerRadius(5.dp.toPx(), 5.dp.toPx()),
                                )
                            }
                            Text(
                                item.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = G.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.align(Alignment.CenterStart).padding(horizontal = 8.dp),
                            )
                        }
                        Text(durLabel, fontFamily = Mono, fontSize = 10.sp, color = G.inkMuted, modifier = Modifier.widthIn(min = 40.dp))
                    }
                }
            }
        }
    }
}

/** 交互式图片/视图前后对比滑杆（左右拖动分割线实时对比两层内容）。 */
@Composable
fun BeforeAfterImageSlider(
    modifier: Modifier = Modifier,
    beforeLabel: String = "修改前",
    afterLabel: String = "修改后",
    initialFraction: Float = 0.5f,
    beforeContent: @Composable BoxScope.() -> Unit,
    afterContent: @Composable BoxScope.() -> Unit,
) {
    var fraction by remember { mutableFloatStateOf(initialFraction.coerceIn(0.05f, 0.95f)) }
    var boxWidth by remember { mutableFloatStateOf(1f) }
    val handleColor = G.accent

    Box(
        modifier
            .clipToBounds()
            .onSizeChanged { boxWidth = it.width.toFloat().coerceAtLeast(1f) }
            .pointerInput(Unit) {
                detectHorizontalDragGestures { change, dragAmount ->
                    change.consume()
                    fraction = (fraction + dragAmount / boxWidth).coerceIn(0.05f, 0.95f)
                }
            }
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    fraction = (offset.x / boxWidth).coerceIn(0.05f, 0.95f)
                }
            },
    ) {
        Box(Modifier.fillMaxSize(), content = afterContent)
        Box(
            Modifier
                .fillMaxSize()
                .drawWithContent {
                    clipRect(left = 0f, top = 0f, right = size.width * fraction, bottom = size.height) {
                        this@drawWithContent.drawContent()
                    }
                },
            content = beforeContent,
        )
        Canvas(Modifier.fillMaxSize()) {
            val x = size.width * fraction
            drawLine(Color.White, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2.dp.toPx())
            drawCircle(Color.White, radius = 13.dp.toPx(), center = Offset(x, size.height / 2f))
            drawCircle(handleColor, radius = 10.dp.toPx(), center = Offset(x, size.height / 2f))
        }
        Surface(
            shape = CircleShape,
            color = Color.Black.copy(alpha = 0.58f),
            modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
        ) {
            Text(beforeLabel, style = MaterialTheme.typography.labelSmall, color = Color.White, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
        }
        Surface(
            shape = CircleShape,
            color = Color.Black.copy(alpha = 0.58f),
            modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
        ) {
            Text(afterLabel, style = MaterialTheme.typography.labelSmall, color = Color.White, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
        }
    }
}

/** 原生双指缩放/平移/双击复位容器（用于 SVG、图表、架构图与图片预览）。 */
@Composable
fun InteractiveZoomPanBox(
    modifier: Modifier = Modifier,
    minScale: Float = 1f,
    maxScale: Float = 4f,
    content: @Composable BoxScope.() -> Unit,
) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }

    Box(
        modifier
            .clipToBounds()
            .onSizeChanged { boxSize = it }
            .pointerInput(minScale, maxScale) {
                detectTapGestures(
                    onDoubleTap = {
                        if (scale > 1.05f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2f.coerceAtMost(maxScale)
                        }
                    },
                )
            }
            .pointerInput(minScale, maxScale) {
                detectTransformGestures { _, pan, zoom, _ ->
                    val nextScale = (scale * zoom).coerceIn(minScale, maxScale)
                    if (nextScale <= 1.01f) {
                        scale = 1f
                        offset = Offset.Zero
                    } else {
                        val maxX = (boxSize.width * (nextScale - 1f)) / 2f
                        val maxY = (boxSize.height * (nextScale - 1f)) / 2f
                        scale = nextScale
                        offset = Offset(
                            (offset.x + pan.x).coerceIn(-maxX, maxX),
                            (offset.y + pan.y).coerceIn(-maxY, maxY),
                        )
                    }
                }
            },
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
            content = content,
        )
        if (scale > 1.03f) {
            Surface(
                shape = CircleShape,
                color = G.surface.copy(alpha = 0.92f),
                border = BorderStroke(1.dp, G.border),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .clip(CircleShape)
                    .clickable {
                        scale = 1f
                        offset = Offset.Zero
                    },
            ) {
                Text(
                    "${(scale * 100).roundToInt()}% · 复位",
                    fontFamily = Mono,
                    fontSize = 10.sp,
                    color = G.ink,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }
    }
}
