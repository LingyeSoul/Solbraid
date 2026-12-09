package com.galiais.agent.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp

internal const val INLINE_PILL_TAG = "solbraid_inline_pill"
internal const val INLINE_PILL_CODE = "code"
internal const val INLINE_PILL_KBD = "kbd"
internal const val INLINE_PILL_MATH = "math"
internal const val INLINE_PILL_MARK = "mark"
internal const val INLINE_PILL_SESSION = "session"
internal const val INLINE_PILL_LINK = "link"

internal data class VerticalPillBounds(
    val top: Float,
    val bottom: Float,
)

/**
 * 计算单行行内胶囊的上下像素边界：
 * 围绕基线与字形实际高度紧致包裹，同时在行盒顶部与底部强制保留安全间隙，
 * 从几何上杜绝相邻两行的行内代码/标签胶囊上下粘连相碰。
 */
internal fun computeInlinePillVerticalBounds(
    lineTop: Float,
    lineBottom: Float,
    baseline: Float,
    codeTextPx: Float,
    minGapHalfPx: Float,
): VerticalPillBounds {
    val lineH = (lineBottom - lineTop).coerceAtLeast(2f)
    val clearance = maxOf(minGapHalfPx, lineH * 0.135f).coerceAtMost(lineH * 0.24f)
    val safeTop = lineTop + clearance
    val safeBottom = (lineBottom - clearance).coerceAtLeast(safeTop + 2f)
    val idealTop = baseline - codeTextPx * 0.96f
    val idealBottom = baseline + codeTextPx * 0.30f
    val top = idealTop.coerceIn(safeTop, (safeBottom - 2f).coerceAtLeast(safeTop))
    val bottom = idealBottom.coerceIn((top + 2f).coerceAtMost(safeBottom), safeBottom)
    return VerticalPillBounds(top = top, bottom = bottom)
}

internal fun TextStyle.withInlinePillLineHeight(): TextStyle {
    val fs = if (fontSize.isSpecified && fontSize.value > 0f) fontSize.value else 15f
    val targetLh = (fs * 1.66f).coerceAtLeast(fs + 8.5f)
    val curLh = if (lineHeight.isSpecified) lineHeight.value else 0f
    val resolvedLh = maxOf(curLh, targetLh).sp
    return copy(
        lineHeight = resolvedLh,
        lineHeightStyle = LineHeightStyle(
            alignment = LineHeightStyle.Alignment.Center,
            trim = LineHeightStyle.Trim.None,
        ),
    )
}

internal data class InlinePillDrawSpec(
    val codeStyle: String,
    val codeBg: Color,
    val codeBorder: Color,
    val kbdBg: Color,
    val kbdBorder: Color,
    val mathBg: Color,
    val markBg: Color,
    val linkBg: Color,
    val linkBorder: Color,
    val cornerRadiusDp: Float,
    val dark: Boolean,
    val codeFontSizeSp: Float,
    val shadowColor: Color,
    val surfacePaper: Color,
)

@Composable
internal fun rememberInlinePillDrawSpec(
    baseFontSizeSp: Float,
    overrideTextColor: Color? = null,
): InlinePillDrawSpec {
    val g = G
    val d = D
    val codeFontSp = (baseFontSizeSp.coerceIn(10f, 28f) * 0.86f).coerceIn(10.5f, 18f)
    val cornerDp = (5.5f * d.corner).coerceIn(2.5f, 8.5f)
    val dark = g.dark
    val codeBg = overrideTextColor?.copy(alpha = 0.14f) ?: g.inlineCodeBg
    val codeBorder = overrideTextColor?.copy(alpha = 0.24f) ?: g.inlineCodeBorder
    val kbdBg = overrideTextColor?.copy(alpha = 0.20f) ?: if (dark) g.surfaceElevated else g.surfaceSubtle
    val kbdBorder = overrideTextColor?.copy(alpha = 0.34f) ?: g.borderStrong
    val mathBg = overrideTextColor?.copy(alpha = 0.15f) ?: if (dark) g.claudeTint.copy(alpha = 0.30f) else g.claudeTint.copy(alpha = 0.52f)
    val markBg = overrideTextColor?.copy(alpha = 0.22f) ?: if (dark) g.warning.copy(alpha = 0.28f) else g.warningTint
    val linkColor = overrideTextColor ?: g.link
    val linkBg = linkColor.copy(alpha = if (dark) 0.18f else 0.11f)
    val linkBorder = linkColor.copy(alpha = if (dark) 0.32f else 0.22f)
    val shadowColor = if (dark) Color.Black.copy(alpha = 0.32f) else g.ink.copy(alpha = 0.10f)
    val surfacePaper = if (dark) lerp(g.surface, g.surfaceElevated, 0.85f) else lerp(Color.White, codeBg, 0.38f)
    return remember(
        d.inlineCodeStyle, codeBg, codeBorder, kbdBg, kbdBorder, mathBg, markBg,
        linkBg, linkBorder, cornerDp, dark, codeFontSp, shadowColor, surfacePaper,
    ) {
        InlinePillDrawSpec(
            codeStyle = d.inlineCodeStyle,
            codeBg = codeBg,
            codeBorder = codeBorder,
            kbdBg = kbdBg,
            kbdBorder = kbdBorder,
            mathBg = mathBg,
            markBg = markBg,
            linkBg = linkBg,
            linkBorder = linkBorder,
            cornerRadiusDp = cornerDp,
            dark = dark,
            codeFontSizeSp = codeFontSp,
            shadowColor = shadowColor,
            surfacePaper = surfacePaper,
        )
    }
}

/**
 * 在 Text 绘制阶段于字形下方渲染圆角、不粘连的行内代码/按键/公式/高亮/链接胶囊。
 * 同时供静态 [MarkdownRichText] 与流式 [StreamingTailText] 复用，确保流式结束零跳变。
 */
internal fun DrawScope.drawInlinePills(
    layout: TextLayoutResult,
    annotated: AnnotatedString,
    spec: InlinePillDrawSpec,
) {
    val contentLen = minOf(annotated.length, layout.layoutInput.text.length)
    if (contentLen <= 0 || layout.lineCount <= 0) return
    val ranges = annotated.getStringAnnotations(INLINE_PILL_TAG, 0, contentLen)
    if (ranges.isEmpty()) return

    val codeRanges = ranges.filter { it.item == INLINE_PILL_CODE }
    val textStr = annotated.text
    val cornerPx = spec.cornerRadiusDp.dp.toPx()
    val corner = CornerRadius(cornerPx, cornerPx)
    val codeTextPx = spec.codeFontSizeSp.sp.toPx()
    val minGapHalfPx = 2.6.dp.toPx()
    val wrapPadH = 2.5.dp.toPx()
    val subtleStroke = Stroke(width = 0.65.dp.toPx())
    val mediumStroke = Stroke(width = 0.95.dp.toPx())
    val shadowOffsetY = 1.0.dp.toPx()
    val kbdEdgeOffsetY = 1.1.dp.toPx()

    for (range in ranges) {
        val kind = range.item
        if (kind == INLINE_PILL_CODE && spec.codeStyle == "plain_text") continue
        val rStart = range.start.coerceIn(0, contentLen)
        val rEnd = range.end.coerceIn(rStart, contentLen)
        if (rStart >= rEnd) continue
        if (kind == INLINE_PILL_LINK && codeRanges.any { it.start < rEnd && it.end > rStart }) continue

        val firstLine = layout.getLineForOffset(rStart).coerceIn(0, layout.lineCount - 1)
        val lastLine = layout.getLineForOffset((rEnd - 1).coerceAtLeast(rStart)).coerceIn(firstLine, layout.lineCount - 1)

        for (line in firstLine..lastLine) {
            var segStart = maxOf(rStart, layout.getLineStart(line))
            var segEnd = minOf(rEnd, layout.getLineEnd(line, visibleEnd = true))
            while (segStart < segEnd && (textStr[segStart] == ' ' || textStr[segStart] == '\n' || textStr[segStart] == '\r')) {
                segStart++
            }
            while (segEnd > segStart && (textStr[segEnd - 1] == ' ' || textStr[segEnd - 1] == '\n' || textStr[segEnd - 1] == '\r')) {
                segEnd--
            }
            if (segStart >= segEnd || segStart >= contentLen) continue

            val startBox = layout.getBoundingBox(segStart)
            val endBox = layout.getBoundingBox((segEnd - 1).coerceIn(segStart, contentLen - 1))
            val startsWithPad = textStr[segStart] == '\u00A0'
            val endsWithPad = textStr[segEnd - 1] == '\u00A0'
            val leftPad = if (startsWithPad) 0f else wrapPadH
            val rightPad = if (endsWithPad) 0f else wrapPadH
            val left = (minOf(startBox.left, endBox.left) - leftPad).coerceAtLeast(0f)
            val right = (maxOf(startBox.right, endBox.right) + rightPad).coerceAtMost(size.width)
            val width = right - left
            if (width <= 1f) continue

            val vBounds = computeInlinePillVerticalBounds(
                lineTop = layout.getLineTop(line),
                lineBottom = layout.getLineBottom(line),
                baseline = layout.getLineBaseline(line),
                codeTextPx = codeTextPx,
                minGapHalfPx = minGapHalfPx,
            )
            val height = (vBounds.bottom - vBounds.top).coerceAtLeast(2f)
            val topLeft = Offset(left, vBounds.top)
            val rectSize = Size(width, height)

            when (kind) {
                INLINE_PILL_CODE -> when (spec.codeStyle) {
                    "soft_shadow" -> {
                        drawRoundRect(
                            color = spec.shadowColor,
                            topLeft = Offset(left, vBounds.top + shadowOffsetY),
                            size = rectSize,
                            cornerRadius = corner,
                        )
                        drawRoundRect(
                            color = spec.surfacePaper,
                            topLeft = topLeft,
                            size = rectSize,
                            cornerRadius = corner,
                        )
                        drawRoundRect(
                            color = spec.codeBorder,
                            topLeft = topLeft,
                            size = rectSize,
                            cornerRadius = corner,
                            style = subtleStroke,
                        )
                    }
                    "outlined" -> {
                        drawRoundRect(
                            color = spec.codeBg.copy(alpha = if (spec.dark) 0.28f else 0.34f),
                            topLeft = topLeft,
                            size = rectSize,
                            cornerRadius = corner,
                        )
                        drawRoundRect(
                            color = spec.codeBorder,
                            topLeft = topLeft,
                            size = rectSize,
                            cornerRadius = corner,
                            style = mediumStroke,
                        )
                    }
                    else -> {
                        // tinted_pill（默认柔和胶囊）
                        drawRoundRect(
                            color = spec.codeBg,
                            topLeft = topLeft,
                            size = rectSize,
                            cornerRadius = corner,
                        )
                        drawRoundRect(
                            color = spec.codeBorder.copy(alpha = if (spec.dark) 0.55f else 0.62f),
                            topLeft = topLeft,
                            size = rectSize,
                            cornerRadius = corner,
                            style = subtleStroke,
                        )
                    }
                }
                INLINE_PILL_KBD -> {
                    drawRoundRect(
                        color = spec.kbdBorder.copy(alpha = 0.68f),
                        topLeft = Offset(left, vBounds.top + kbdEdgeOffsetY),
                        size = rectSize,
                        cornerRadius = corner,
                    )
                    drawRoundRect(
                        color = spec.kbdBg,
                        topLeft = topLeft,
                        size = rectSize,
                        cornerRadius = corner,
                    )
                    drawRoundRect(
                        color = spec.kbdBorder,
                        topLeft = topLeft,
                        size = rectSize,
                        cornerRadius = corner,
                        style = subtleStroke,
                    )
                }
                INLINE_PILL_MATH -> {
                    drawRoundRect(
                        color = spec.mathBg,
                        topLeft = topLeft,
                        size = rectSize,
                        cornerRadius = corner,
                    )
                }
                INLINE_PILL_MARK -> {
                    drawRoundRect(
                        color = spec.markBg,
                        topLeft = topLeft,
                        size = rectSize,
                        cornerRadius = corner,
                    )
                }
                INLINE_PILL_SESSION, INLINE_PILL_LINK -> {
                    drawRoundRect(
                        color = spec.linkBg,
                        topLeft = topLeft,
                        size = rectSize,
                        cornerRadius = corner,
                    )
                    drawRoundRect(
                        color = spec.linkBorder,
                        topLeft = topLeft,
                        size = rectSize,
                        cornerRadius = corner,
                        style = subtleStroke,
                    )
                }
            }
        }
    }
}

/** 支持圆角防粘连行内代码胶囊与可定制链接样式的 Markdown 文本组件。 */
@Composable
internal fun MarkdownRichText(
    text: AnnotatedString,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    fontWeight: FontWeight? = null,
    textAlign: TextAlign? = null,
    overrideTextColor: Color? = null,
) {
    val adjustedStyle = remember(style) { style.withInlinePillLineHeight() }
    val baseSp = if (adjustedStyle.fontSize.isSpecified && adjustedStyle.fontSize.value > 0f) adjustedStyle.fontSize.value else 15f
    val pillSpec = rememberInlinePillDrawSpec(baseFontSizeSp = baseSp, overrideTextColor = overrideTextColor)
    var layoutResult by remember(text, adjustedStyle) { mutableStateOf<TextLayoutResult?>(null) }
    val hasPills = remember(text) { text.getStringAnnotations(INLINE_PILL_TAG, 0, text.length).isNotEmpty() }

    Text(
        text = text,
        style = adjustedStyle,
        color = color,
        fontWeight = fontWeight,
        textAlign = textAlign,
        onTextLayout = { layoutResult = it },
        modifier = if (hasPills) {
            modifier.drawBehind {
                layoutResult?.let { drawInlinePills(it, text, pillSpec) }
            }
        } else {
            modifier
        },
    )
}
