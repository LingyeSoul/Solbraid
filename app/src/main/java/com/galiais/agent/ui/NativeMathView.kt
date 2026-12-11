package com.galiais.agent.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 原生零 WebView 复杂 LaTeX 数学公式排版组件（120Hz Compose 盒模型 + Canvas 矢量分数线/根号/伸缩定界符）。
 * 相比纯 Unicode 拼接，完整支持真堆叠分式、根号上横线、上下标并行对齐、巨型求和/积分上下限与矩阵环境。
 */
@Composable
internal fun NativeDisplayMathView(
    tex: String,
    textColor: Color,
    baseFontSizeSp: Float = 16f,
    modifier: Modifier = Modifier,
) {
    val ast = remember(tex) {
        MathTexParser.parse(tex).takeIf(MathTexParser::isSafe) ?: MathNode.TextAtom(tex.take(4096))
    }
    Box(
        modifier = modifier
            .horizontalScroll(rememberScrollState())
            .padding(vertical = 3.dp, horizontal = 2.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        MathNodeView(node = ast, color = textColor, fontSizeSp = baseFontSizeSp)
    }
}

@Composable
private fun MathNodeView(
    node: MathNode,
    color: Color,
    fontSizeSp: Float,
) {
    val clampedSp = fontSizeSp.coerceIn(9.5f, 26f)
    when (node) {
        is MathNode.Row -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                node.items.forEach { child ->
                    MathNodeView(child, color, clampedSp)
                }
            }
        }
        is MathNode.TextAtom -> {
            if (node.text.isEmpty()) return
            val padH = if (node.isOperator) 2.5.dp else 0.dp
            Text(
                text = node.text,
                color = color,
                fontSize = clampedSp.sp,
                lineHeight = (clampedSp * 1.24f).sp,
                fontFamily = FontFamily.Serif,
                fontStyle = if (node.italic) FontStyle.Italic else FontStyle.Normal,
                fontWeight = if (node.bold) FontWeight.Bold else FontWeight.Normal,
                maxLines = 1,
                softWrap = false,
                modifier = if (node.isOperator) Modifier.padding(horizontal = padH) else Modifier,
            )
        }
        is MathNode.Space -> {
            if (node.widthEm > 0f) {
                Spacer(Modifier.width((clampedSp * node.widthEm * 0.62f).dp))
            }
        }
        is MathNode.Fraction -> {
            val childSp = (clampedSp * 0.84f).coerceAtLeast(10f)
            Column(
                modifier = Modifier
                    .padding(horizontal = 3.dp)
                    .width(IntrinsicSize.Max),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(Modifier.padding(horizontal = 2.dp, vertical = 1.dp), contentAlignment = Alignment.Center) {
                    MathNodeView(node.numerator, color, childSp)
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(1.25.dp)
                        .drawBehind {
                            drawLine(
                                color = color.copy(alpha = 0.88f),
                                start = Offset(0f, size.height / 2f),
                                end = Offset(size.width, size.height / 2f),
                                strokeWidth = 1.15.dp.toPx(),
                                cap = StrokeCap.Round,
                            )
                        },
                )
                Box(Modifier.padding(horizontal = 2.dp, vertical = 1.dp), contentAlignment = Alignment.Center) {
                    MathNodeView(node.denominator, color, childSp)
                }
            }
        }
        is MathNode.Sqrt -> {
            val idxSp = (clampedSp * 0.62f).coerceAtLeast(9f)
            Row(
                modifier = Modifier
                    .padding(horizontal = 2.dp)
                    .height(IntrinsicSize.Min),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .width(if (node.index != null) 14.dp else 10.dp),
                ) {
                    if (node.index != null) {
                        Box(Modifier.align(Alignment.TopStart).padding(end = 2.dp)) {
                            MathNodeView(node.index, color, idxSp)
                        }
                    }
                    Canvas(Modifier.fillMaxWidth().fillMaxHeight()) {
                        val strokePx = 1.25.dp.toPx()
                        val path = Path().apply {
                            moveTo(size.width * 0.08f, size.height * 0.62f)
                            lineTo(size.width * 0.34f, size.height * 0.56f)
                            lineTo(size.width * 0.56f, size.height * 0.92f)
                            lineTo(size.width, strokePx)
                        }
                        drawPath(
                            path = path,
                            color = color,
                            style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .drawBehind {
                            val strokePx = 1.15.dp.toPx()
                            drawLine(
                                color = color,
                                start = Offset(0f, strokePx),
                                end = Offset(size.width, strokePx),
                                strokeWidth = strokePx,
                                cap = StrokeCap.Round,
                            )
                        }
                        .padding(start = 2.dp, end = 3.dp, top = 3.dp, bottom = 1.dp),
                ) {
                    MathNodeView(node.radicand, color, clampedSp)
                }
            }
        }
        is MathNode.Script -> {
            val scriptSp = (clampedSp * 0.68f).coerceAtLeast(9.5f)
            Row(verticalAlignment = Alignment.CenterVertically) {
                MathNodeView(node.base, color, clampedSp)
                Column(
                    modifier = Modifier.padding(start = 0.5.dp, end = 1.dp),
                    verticalArrangement = Arrangement.spacedBy(if (node.sup != null && node.sub != null) 0.dp else 4.dp),
                    horizontalAlignment = Alignment.Start,
                ) {
                    if (node.sup != null) {
                        Box(Modifier.padding(bottom = if (node.sub == null) (clampedSp * 0.32f).dp else 0.dp)) {
                            MathNodeView(node.sup, color, scriptSp)
                        }
                    }
                    if (node.sub != null) {
                        Box(Modifier.padding(top = if (node.sup == null) (clampedSp * 0.32f).dp else 0.dp)) {
                            MathNodeView(node.sub, color, scriptSp)
                        }
                    }
                }
            }
        }
        is MathNode.BigOp -> {
            val limitSp = (clampedSp * 0.66f).coerceAtLeast(9.5f)
            val isWordOp = node.symbol.firstOrNull()?.isLetter() == true
            val symSp = if (isWordOp) clampedSp else (clampedSp * 1.38f)
            Column(
                modifier = Modifier.padding(horizontal = 3.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (node.upper != null) {
                    MathNodeView(node.upper, color, limitSp)
                }
                Text(
                    text = node.symbol,
                    color = color,
                    fontSize = symSp.sp,
                    lineHeight = (symSp * 1.05f).sp,
                    fontFamily = FontFamily.Serif,
                    maxLines = 1,
                    softWrap = false,
                )
                if (node.lower != null) {
                    MathNodeView(node.lower, color, limitSp)
                }
            }
        }
        is MathNode.Accent -> {
            val accentSp = (clampedSp * 0.72f).coerceAtLeast(9.5f)
            when (node.kind) {
                AccentKind.OVERLINE, AccentKind.BAR -> {
                    Box(
                        modifier = Modifier
                            .drawBehind {
                                val y = 1.5.dp.toPx()
                                drawLine(color, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.1.dp.toPx(), cap = StrokeCap.Round)
                            }
                            .padding(top = 3.dp),
                    ) {
                        MathNodeView(node.base, color, clampedSp)
                    }
                }
                AccentKind.UNDERLINE -> {
                    Box(
                        modifier = Modifier
                            .drawBehind {
                                val y = size.height - 1.dp.toPx()
                                drawLine(color, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.1.dp.toPx(), cap = StrokeCap.Round)
                            }
                            .padding(bottom = 2.5.dp),
                    ) {
                        MathNodeView(node.base, color, clampedSp)
                    }
                }
                AccentKind.CANCEL -> {
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 2.dp)
                            .drawWithContent {
                                drawContent()
                                drawLine(
                                    color = color.copy(alpha = 0.85f),
                                    start = Offset(0f, size.height - 1.dp.toPx()),
                                    end = Offset(size.width, 1.dp.toPx()),
                                    strokeWidth = 1.15.dp.toPx(),
                                    cap = StrokeCap.Round,
                                )
                            },
                    ) {
                        MathNodeView(node.base, color, clampedSp)
                    }
                }
                else -> {
                    val mark = when (node.kind) {
                        AccentKind.HAT -> "ˆ"
                        AccentKind.VEC -> "→"
                        AccentKind.TILDE -> "˜"
                        AccentKind.DOT -> "˙"
                        AccentKind.DDOT -> "¨"
                        AccentKind.BAR, AccentKind.OVERLINE, AccentKind.UNDERLINE, AccentKind.CANCEL -> ""
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(mark, color = color, fontSize = accentSp.sp, lineHeight = (accentSp * 0.8f).sp, fontFamily = FontFamily.Serif)
                        MathNodeView(node.base, color, clampedSp)
                    }
                }
            }
        }
        is MathNode.Delimited -> {
            Row(
                modifier = Modifier.height(IntrinsicSize.Min),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (node.left.isNotEmpty()) StretchedMathDelimiter(node.left, color)
                Box(Modifier.padding(horizontal = 2.dp)) {
                    MathNodeView(node.body, color, clampedSp)
                }
                if (node.right.isNotEmpty()) StretchedMathDelimiter(node.right, color)
            }
        }
        is MathNode.Boxed -> {
            Box(
                modifier = Modifier
                    .padding(horizontal = 2.dp, vertical = 1.dp)
                    .drawBehind {
                        val sw = 1.1.dp.toPx()
                        drawRect(
                            color = color.copy(alpha = 0.85f),
                            style = Stroke(width = sw),
                        )
                    }
                    .padding(horizontal = 5.dp, vertical = 3.dp),
                contentAlignment = Alignment.Center,
            ) {
                MathNodeView(node.body, color, clampedSp)
            }
        }
        is MathNode.Stacked -> {
            val subSp = (clampedSp * 0.68f).coerceAtLeast(9.5f)
            Column(
                modifier = Modifier.padding(horizontal = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (node.over != null) MathNodeView(node.over, color, subSp)
                MathNodeView(node.base, color, clampedSp)
                if (node.under != null) MathNodeView(node.under, color, subSp)
            }
        }
        is MathNode.Matrix -> {
            val cellSp = (clampedSp * 0.90f).coerceAtLeast(10.5f)
            val colCount = node.rows.maxOfOrNull { it.size } ?: 0
            Row(
                modifier = Modifier
                    .padding(horizontal = 2.dp)
                    .height(IntrinsicSize.Min),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (node.leftDelim.isNotEmpty()) StretchedMathDelimiter(node.leftDelim, color)
                Column(
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    node.rows.forEach { rowCells ->
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            for (c in 0 until colCount) {
                                Box(contentAlignment = Alignment.Center) {
                                    rowCells.getOrNull(c)?.let { cell ->
                                        MathNodeView(cell, color, cellSp)
                                    }
                                }
                            }
                        }
                    }
                }
                if (node.rightDelim.isNotEmpty()) StretchedMathDelimiter(node.rightDelim, color)
            }
        }
    }
}

/** 根据包裹内容高度自适应拉伸的数学定界符 `( ) [ ] { } | ‖`。 */
@Composable
private fun StretchedMathDelimiter(symbol: String, color: Color) {
    Canvas(
        modifier = Modifier
            .fillMaxHeight()
            .width(if (symbol == "|" || symbol == "‖") 6.dp else 8.dp)
            .padding(vertical = 1.dp),
    ) {
        val w = size.width
        val h = size.height
        val sw = 1.3.dp.toPx()
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (symbol) {
            "(" -> {
                val p = Path().apply {
                    moveTo(w * 0.82f, sw)
                    quadraticTo(w * 0.12f, h * 0.5f, w * 0.82f, h - sw)
                }
                drawPath(p, color, style = stroke)
            }
            ")" -> {
                val p = Path().apply {
                    moveTo(w * 0.18f, sw)
                    quadraticTo(w * 0.88f, h * 0.5f, w * 0.18f, h - sw)
                }
                drawPath(p, color, style = stroke)
            }
            "[" -> {
                val p = Path().apply {
                    moveTo(w * 0.82f, sw)
                    lineTo(w * 0.25f, sw)
                    lineTo(w * 0.25f, h - sw)
                    lineTo(w * 0.82f, h - sw)
                }
                drawPath(p, color, style = stroke)
            }
            "]" -> {
                val p = Path().apply {
                    moveTo(w * 0.18f, sw)
                    lineTo(w * 0.75f, sw)
                    lineTo(w * 0.75f, h - sw)
                    lineTo(w * 0.18f, h - sw)
                }
                drawPath(p, color, style = stroke)
            }
            "{" -> {
                val p = Path().apply {
                    moveTo(w * 0.82f, sw)
                    quadraticTo(w * 0.42f, sw, w * 0.42f, h * 0.25f)
                    lineTo(w * 0.42f, h * 0.42f)
                    quadraticTo(w * 0.42f, h * 0.50f, w * 0.12f, h * 0.50f)
                    quadraticTo(w * 0.42f, h * 0.50f, w * 0.42f, h * 0.58f)
                    lineTo(w * 0.42f, h * 0.75f)
                    quadraticTo(w * 0.42f, h - sw, w * 0.82f, h - sw)
                }
                drawPath(p, color, style = stroke)
            }
            "}" -> {
                val p = Path().apply {
                    moveTo(w * 0.18f, sw)
                    quadraticTo(w * 0.58f, sw, w * 0.58f, h * 0.25f)
                    lineTo(w * 0.58f, h * 0.42f)
                    quadraticTo(w * 0.58f, h * 0.50f, w * 0.88f, h * 0.50f)
                    quadraticTo(w * 0.58f, h * 0.50f, w * 0.58f, h * 0.58f)
                    lineTo(w * 0.58f, h * 0.75f)
                    quadraticTo(w * 0.58f, h - sw, w * 0.18f, h - sw)
                }
                drawPath(p, color, style = stroke)
            }
            "|" -> drawLine(color, Offset(w * 0.5f, sw), Offset(w * 0.5f, h - sw), strokeWidth = sw, cap = StrokeCap.Round)
            "‖" -> {
                drawLine(color, Offset(w * 0.3f, sw), Offset(w * 0.3f, h - sw), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(color, Offset(w * 0.7f, sw), Offset(w * 0.7f, h - sw), strokeWidth = sw, cap = StrokeCap.Round)
            }
            else -> drawLine(color, Offset(w * 0.5f, sw), Offset(w * 0.5f, h - sw), strokeWidth = sw, cap = StrokeCap.Round)
        }
    }
}
