package com.galiais.agent.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint
import android.graphics.Path as AndroidPath
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.galiais.agent.engine.ImageAttachment
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

private enum class AnnotTool(val label: String) {
    RECT("框选"),
    ARROW("箭头"),
    BRUSH("画笔"),
    PIN("编号"),
}

/** 所有坐标均归一化到 0f..1f，保证任意屏幕缩放与原图高分辨率导出 1:1 对齐。 */
private sealed interface ImageMark {
    val color: Color
    data class RectMark(val start: Offset, val end: Offset, override val color: Color) : ImageMark
    data class ArrowMark(val start: Offset, val end: Offset, override val color: Color) : ImageMark
    data class BrushMark(val points: List<Offset>, override val color: Color) : ImageMark
    data class PinMark(val pos: Offset, val number: Int, override val color: Color) : ImageMark
}

private fun renderAnnotatedBitmap(source: Bitmap, marks: List<ImageMark>): Bitmap {
    val out = source.copy(Bitmap.Config.ARGB_8888, true)
    val canvas = AndroidCanvas(out)
    val w = out.width.toFloat()
    val h = out.height.toFloat()
    val strokePx = (min(w, h) * 0.0075f).coerceIn(4f, 16f)

    for (m in marks) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = m.color.toArgb()
            strokeWidth = strokePx
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        when (m) {
            is ImageMark.RectMark -> {
                val l = minOf(m.start.x, m.end.x) * w
                val t = minOf(m.start.y, m.end.y) * h
                val r = maxOf(m.start.x, m.end.x) * w
                val b = maxOf(m.start.y, m.end.y) * h
                canvas.drawRect(l, t, r, b, paint)
            }
            is ImageMark.ArrowMark -> {
                val x1 = m.start.x * w; val y1 = m.start.y * h
                val x2 = m.end.x * w; val y2 = m.end.y * h
                canvas.drawLine(x1, y1, x2, y2, paint)
                val angle = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
                val headLen = strokePx * 4.2f
                val a1 = angle - Math.PI / 6.0
                val a2 = angle + Math.PI / 6.0
                canvas.drawLine(x2, y2, (x2 - headLen * cos(a1)).toFloat(), (y2 - headLen * sin(a1)).toFloat(), paint)
                canvas.drawLine(x2, y2, (x2 - headLen * cos(a2)).toFloat(), (y2 - headLen * sin(a2)).toFloat(), paint)
            }
            is ImageMark.BrushMark -> {
                if (m.points.size >= 2) {
                    val path = AndroidPath()
                    path.moveTo(m.points[0].x * w, m.points[0].y * h)
                    for (i in 1 until m.points.size) path.lineTo(m.points[i].x * w, m.points[i].y * h)
                    canvas.drawPath(path, paint)
                }
            }
            is ImageMark.PinMark -> {
                val cx = m.pos.x * w; val cy = m.pos.y * h
                val r = strokePx * 2.6f
                val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = m.color.toArgb(); style = Paint.Style.FILL }
                val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE; style = Paint.Style.STROKE; strokeWidth = strokePx * 0.6f }
                val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = android.graphics.Color.WHITE
                    textSize = r * 1.15f
                    textAlign = Paint.Align.CENTER
                    isFakeBoldText = true
                }
                canvas.drawCircle(cx, cy, r, fill)
                canvas.drawCircle(cx, cy, r, ring)
                canvas.drawText(m.number.toString(), cx, cy + r * 0.4f, txt)
            }
        }
    }
    return out
}

/** 截图/图片原生圈画标注器：支持矩形框选、指向箭头、画笔涂鸦与编号图钉，导出标注图直发给视觉模型。 */
@Composable
fun ImageAnnotatorDialog(
    attachment: ImageAttachment,
    onSave: (ImageAttachment) -> Unit,
    onDismiss: () -> Unit,
) {
    val sourceBitmap = remember(attachment.base64) {
        runCatching {
            val raw = Base64.getMimeDecoder().decode(attachment.base64)
            BitmapFactory.decodeByteArray(raw, 0, raw.size)
        }.getOrNull()
    }
    val palette = listOf(Color(0xFFEF4444), Color(0xFFF59E0B), Color(0xFF2563EB), Color(0xFF10B981))
    var tool by remember { mutableStateOf(AnnotTool.RECT) }
    var colorIdx by remember { mutableIntStateOf(0) }
    val marks = remember { mutableStateListOf<ImageMark>() }
    var activeMark by remember { mutableStateOf<ImageMark?>(null) }
    var canvasSize by remember { mutableStateOf(IntSize(1, 1)) }

    fun norm(pt: Offset): Offset = Offset(
        (pt.x / canvasSize.width.coerceAtLeast(1)).coerceIn(0f, 1f),
        (pt.y / canvasSize.height.coerceAtLeast(1)).coerceIn(0f, 1f),
    )

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        SyncFullscreenDialogWindow(G.canvas)
        Surface(Modifier.fillMaxSize(), color = G.canvas) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("标注图片", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = G.ink, modifier = Modifier.weight(1f))
                    SecondaryPillButton("撤销", enabled = marks.isNotEmpty(), onClick = { if (marks.isNotEmpty()) marks.removeAt(marks.lastIndex) })
                    SecondaryPillButton("取消", onClick = onDismiss)
                    PrimaryPillButton("完成", enabled = sourceBitmap != null, onClick = {
                        val bmp = sourceBitmap ?: return@PrimaryPillButton
                        val rendered = if (marks.isEmpty()) bmp else renderAnnotatedBitmap(bmp, marks)
                        val out = ByteArrayOutputStream()
                        rendered.compress(Bitmap.CompressFormat.JPEG, 90, out)
                        val bytes = out.toByteArray()
                        val b64 = Base64.getEncoder().encodeToString(bytes)
                        onSave(attachment.copy(mimeType = "image/jpeg", base64 = b64, bytes = bytes.size))
                    })
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AnnotTool.entries.forEach { t ->
                        SelectableChip(text = t.label, selected = tool == t, onClick = { tool = t })
                    }
                    Box(Modifier.weight(1f))
                    palette.forEachIndexed { idx, col ->
                        Box(
                            Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(col)
                                .border(if (colorIdx == idx) 2.5.dp else 1.dp, if (colorIdx == idx) G.ink else G.border, CircleShape)
                                .clickable { colorIdx = idx },
                        )
                    }
                }
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (sourceBitmap == null) {
                        Text("无法解码图片内容", color = G.danger, style = MaterialTheme.typography.bodySmall)
                    } else {
                        val aspect = (sourceBitmap.width.toFloat() / sourceBitmap.height.coerceAtLeast(1)).coerceIn(0.35f, 2.5f)
                        val curColor = palette[colorIdx]
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .aspectRatio(aspect, matchHeightConstraintsFirst = aspect < 1f)
                                .clip(D.shape(12.dp))
                                .border(1.dp, G.border, D.shape(12.dp))
                                .onSizeChanged { canvasSize = it }
                                .pointerInput(tool, colorIdx) {
                                    detectTapGestures { offset ->
                                        if (tool == AnnotTool.PIN) {
                                            val nextNum = marks.count { it is ImageMark.PinMark } + 1
                                            marks += ImageMark.PinMark(norm(offset), nextNum, curColor)
                                        }
                                    }
                                }
                                .pointerInput(tool, colorIdx) {
                                    detectDragGestures(
                                        onDragStart = { start ->
                                            val n = norm(start)
                                            activeMark = when (tool) {
                                                AnnotTool.RECT -> ImageMark.RectMark(n, n, curColor)
                                                AnnotTool.ARROW -> ImageMark.ArrowMark(n, n, curColor)
                                                AnnotTool.BRUSH -> ImageMark.BrushMark(listOf(n), curColor)
                                                AnnotTool.PIN -> null
                                            }
                                        },
                                        onDrag = { change, _ ->
                                            change.consume()
                                            val cur = norm(change.position)
                                            activeMark = when (val m = activeMark) {
                                                is ImageMark.RectMark -> m.copy(end = cur)
                                                is ImageMark.ArrowMark -> m.copy(end = cur)
                                                is ImageMark.BrushMark -> m.copy(points = m.points + cur)
                                                else -> m
                                            }
                                        },
                                        onDragEnd = {
                                            activeMark?.let { marks += it }
                                            activeMark = null
                                        },
                                        onDragCancel = { activeMark = null },
                                    )
                                },
                        ) {
                            Image(
                                bitmap = remember(sourceBitmap) { sourceBitmap.asImageBitmap() },
                                contentDescription = "待标注图片",
                                contentScale = ContentScale.FillBounds,
                                modifier = Modifier.fillMaxSize(),
                            )
                            Canvas(Modifier.fillMaxSize()) {
                                val sw = 3.dp.toPx()
                                val all = if (activeMark != null) marks + activeMark!! else marks
                                all.forEach { m ->
                                    when (m) {
                                        is ImageMark.RectMark -> {
                                            val l = minOf(m.start.x, m.end.x) * size.width
                                            val t = minOf(m.start.y, m.end.y) * size.height
                                            val w = kotlin.math.abs(m.end.x - m.start.x) * size.width
                                            val h = kotlin.math.abs(m.end.y - m.start.y) * size.height
                                            drawRect(m.color, Offset(l, t), Size(w, h), style = Stroke(sw))
                                        }
                                        is ImageMark.ArrowMark -> {
                                            val p1 = Offset(m.start.x * size.width, m.start.y * size.height)
                                            val p2 = Offset(m.end.x * size.width, m.end.y * size.height)
                                            drawLine(m.color, p1, p2, strokeWidth = sw, cap = StrokeCap.Round)
                                            val ang = atan2((p2.y - p1.y).toDouble(), (p2.x - p1.x).toDouble())
                                            val hl = 12.dp.toPx()
                                            drawLine(m.color, p2, Offset((p2.x - hl * cos(ang - Math.PI / 6)).toFloat(), (p2.y - hl * sin(ang - Math.PI / 6)).toFloat()), sw, StrokeCap.Round)
                                            drawLine(m.color, p2, Offset((p2.x - hl * cos(ang + Math.PI / 6)).toFloat(), (p2.y - hl * sin(ang + Math.PI / 6)).toFloat()), sw, StrokeCap.Round)
                                        }
                                        is ImageMark.BrushMark -> if (m.points.size >= 2) {
                                            val path = Path().apply {
                                                moveTo(m.points[0].x * size.width, m.points[0].y * size.height)
                                                for (i in 1 until m.points.size) lineTo(m.points[i].x * size.width, m.points[i].y * size.height)
                                            }
                                            drawPath(path, m.color, style = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
                                        }
                                        is ImageMark.PinMark -> {
                                            val c = Offset(m.pos.x * size.width, m.pos.y * size.height)
                                            drawCircle(Color.White, radius = 12.dp.toPx(), center = c)
                                            drawCircle(m.color, radius = 10.dp.toPx(), center = c)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 交互式两图前后滑动对比弹窗（用于对比 UI 修改前后截图）。 */
@Composable
fun ImageCompareDialog(
    first: ImageAttachment,
    second: ImageAttachment,
    onDismiss: () -> Unit,
) {
    val bmp1 = remember(first.base64) {
        runCatching { val b = Base64.getMimeDecoder().decode(first.base64); BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap() }.getOrNull()
    }
    val bmp2 = remember(second.base64) {
        runCatching { val b = Base64.getMimeDecoder().decode(second.base64); BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap() }.getOrNull()
    }
    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("图片前后对比", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = G.ink, modifier = Modifier.weight(1f))
                SecondaryPillButton("关闭", onClick = onDismiss)
            }
            if (bmp1 != null && bmp2 != null) {
                BeforeAfterImageSlider(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 240.dp, max = 440.dp).aspectRatio(1f).clip(D.shape(12.dp)),
                    beforeLabel = first.name.take(14),
                    afterLabel = second.name.take(14),
                    beforeContent = { Image(bmp1, contentDescription = first.name, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize()) },
                    afterContent = { Image(bmp2, contentDescription = second.name, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize()) },
                )
            } else {
                Text("无法加载待对比图片。", style = MaterialTheme.typography.bodySmall, color = G.danger)
            }
        }
    }
}
