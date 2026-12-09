package com.galiais.agent.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.node.BlockQuote
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.HardLineBreak
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image as MdImage
import org.commonmark.node.Link
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis

private val HTML_ENTITY_RE = Regex("""&(#x[0-9a-fA-F]+|#\d+|[a-zA-Z][a-zA-Z0-9]+);""")
private val HTML_TAG_RE = Regex("""^<\s*(/?)\s*([A-Za-z][A-Za-z0-9-]*)\b([\s\S]*?)(/?)\s*>$""")
private val HTML_ATTR_RE = Regex("""([A-Za-z_:][A-Za-z0-9_.:-]*)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+)))?""")
private val CSS_RGB_RE = Regex("""^rgba?\(\s*([0-9.]+)\s*[,\s]\s*([0-9.]+)\s*[,\s]\s*([0-9.]+)(?:\s*[,/]\s*([0-9.]+%?))?\s*\)$""", RegexOption.IGNORE_CASE)
private val BARE_URL_RE = Regex("""(?:https?://|solbraid://session/|sb://s/)[^\s<>"'`「」『』【】（）《》，。；：！？、]+""", RegexOption.IGNORE_CASE)
private val CALLOUT_PREFIX_RE = Regex("""^\s*\[!(NOTE|TIP|IMPORTANT|WARNING|CAUTION)][ \t]*""", RegexOption.IGNORE_CASE)

private fun isCommonMarkPunctChar(ch: Char): Boolean {
    if (ch in "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~") return true
    return when (Character.getType(ch).toByte()) {
        Character.CONNECTOR_PUNCTUATION,
        Character.DASH_PUNCTUATION,
        Character.START_PUNCTUATION,
        Character.END_PUNCTUATION,
        Character.INITIAL_QUOTE_PUNCTUATION,
        Character.FINAL_QUOTE_PUNCTUATION,
        Character.OTHER_PUNCTUATION,
        Character.CURRENCY_SYMBOL,
        Character.MATH_SYMBOL,
        Character.MODIFIER_SYMBOL,
        Character.OTHER_SYMBOL -> true
        else -> false
    }
}

/**
 * 修复 CommonMark 0.30 中日韩标点与加粗定界符邻接死锁（如 `一键**「预览任务进度」**即时`）：
 * 仅在围栏代码块、行内反引号与 HTML 标签之外，将因前后标点夹击而被 CommonMark 拒绝加粗的 `**...**` 转为 `<strong>...</strong>`。
 */
internal fun normalizeCjkEmphasisBoundaries(markdown: String): String {
    if (!markdown.contains("**")) return markdown
    val lines = markdown.split('\n')
    val out = StringBuilder(markdown.length + 32)
    var inFence = false
    var fenceChar = '`'
    var fenceLen = 0
    for ((lineIdx, line) in lines.withIndex()) {
        if (lineIdx > 0) out.append('\n')
        val trimmedStart = line.trimStart { it == ' ' }
        val leadingSpaces = line.length - trimmedStart.length
        if (leadingSpaces <= 3 && (trimmedStart.startsWith("```") || trimmedStart.startsWith("~~~"))) {
            val ch = trimmedStart[0]
            var run = 0
            while (run < trimmedStart.length && trimmedStart[run] == ch) run++
            if (!inFence) {
                inFence = true
                fenceChar = ch
                fenceLen = run
            } else if (ch == fenceChar && run >= fenceLen && trimmedStart.substring(run).isBlank()) {
                inFence = false
            }
            out.append(line)
            continue
        }
        if (inFence || !line.contains("**")) {
            out.append(line)
            continue
        }
        out.append(normalizeCjkBoldInLine(line))
    }
    return out.toString()
}

private fun normalizeCjkBoldInLine(line: String): String {
    val n = line.length
    val sb = StringBuilder(n + 16)
    var i = 0
    while (i < n) {
        val ch = line[i]
        if (ch == '\\' && i + 1 < n) {
            sb.append(ch).append(line[i + 1])
            i += 2
            continue
        }
        if (ch == '`') {
            var tickLen = 0
            while (i + tickLen < n && line[i + tickLen] == '`') tickLen++
            val endTick = findMatchingInlineTicks(line, i + tickLen, n, tickLen)
            if (endTick > 0) {
                sb.append(line, i, endTick)
                i = endTick
            } else {
                sb.append(line, i, i + tickLen)
                i += tickLen
            }
            continue
        }
        if (ch == '<') {
            val gt = line.indexOf('>', i + 1)
            if (gt > i + 1 && (line[i + 1].isLetter() || line[i + 1] == '/' || line[i + 1] == '!')) {
                sb.append(line, i, gt + 1)
                i = gt + 1
                continue
            }
        }
        if (ch == '*' && i + 1 < n && line[i + 1] == '*' && (i + 2 >= n || line[i + 2] != '*') && (i == 0 || line[i - 1] != '*')) {
            val closeIdx = findClosingDoubleStar(line, i + 2, n)
            if (closeIdx > i + 2) {
                val firstInner = line[i + 2]
                val lastInner = line[closeIdx - 1]
                if (!firstInner.isWhitespace() && !lastInner.isWhitespace()) {
                    val beforeOpen = if (i > 0) line[i - 1] else null
                    val afterClose = if (closeIdx + 2 < n) line[closeIdx + 2] else null
                    val openBlocked = beforeOpen != null && !beforeOpen.isWhitespace() && !isCommonMarkPunctChar(beforeOpen) && isCommonMarkPunctChar(firstInner)
                    val closeBlocked = afterClose != null && !afterClose.isWhitespace() && !isCommonMarkPunctChar(afterClose) && isCommonMarkPunctChar(lastInner)
                    if (openBlocked || closeBlocked) {
                        sb.append("<strong>").append(line, i + 2, closeIdx).append("</strong>")
                        i = closeIdx + 2
                        continue
                    }
                }
            }
        }
        sb.append(ch)
        i++
    }
    return sb.toString()
}

private fun findMatchingInlineTicks(s: String, from: Int, end: Int, tickLen: Int): Int {
    var k = from
    while (k < end) {
        if (s[k] == '`') {
            var run = 0
            while (k + run < end && s[k + run] == '`') run++
            if (run == tickLen) return k + run
            k += run
        } else {
            k++
        }
    }
    return -1
}

private fun findClosingDoubleStar(s: String, from: Int, end: Int): Int {
    var k = from
    while (k < end) {
        val ch = s[k]
        if (ch == '\\' && k + 1 < end) { k += 2; continue }
        if (ch == '`') {
            var tickLen = 0
            while (k + tickLen < end && s[k + tickLen] == '`') tickLen++
            val endTick = findMatchingInlineTicks(s, k + tickLen, end, tickLen)
            k = if (endTick > 0) endTick else k + tickLen
            continue
        }
        if (ch == '*' && k + 1 < end && s[k + 1] == '*' && (k + 2 >= end || s[k + 2] != '*') && s[k - 1] != '*') {
            return k
        }
        k++
    }
    return -1
}

private val NAMED_HTML_ENTITIES = mapOf(
    "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'",
    "nbsp" to "\u00A0", "ensp" to "\u2002", "emsp" to "\u2003", "thinsp" to "\u2009",
    "shy" to "\u00AD", "zwj" to "\u200D", "zwnj" to "\u200C",
    "mdash" to "—", "ndash" to "–", "hellip" to "…",
    "lsquo" to "‘", "rsquo" to "’", "ldquo" to "“", "rdquo" to "”", "laquo" to "«", "raquo" to "»",
    "bull" to "•", "middot" to "·", "copy" to "©", "reg" to "®", "trade" to "™",
    "deg" to "°", "plusmn" to "±", "times" to "×", "divide" to "÷",
    "ne" to "≠", "le" to "≤", "ge" to "≥", "approx" to "≈", "equiv" to "≡", "infin" to "∞",
    "larr" to "←", "rarr" to "→", "uarr" to "↑", "darr" to "↓", "harr" to "↔",
    "lArr" to "⇐", "rArr" to "⇒", "hArr" to "⇔",
    "check" to "✓", "cross" to "✗", "sect" to "§", "para" to "¶",
    "euro" to "€", "pound" to "£", "yen" to "¥", "cent" to "¢",
    "frac12" to "½", "frac14" to "¼", "frac34" to "¾",
    "vert" to "|", "sol" to "/", "bsol" to "\\", "colon" to ":", "num" to "#",
    "ast" to "*", "lowbar" to "_", "tilde" to "~", "grave" to "`",
    "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ", "epsilon" to "ε",
    "theta" to "θ", "lambda" to "λ", "mu" to "μ", "pi" to "π", "sigma" to "σ",
    "tau" to "τ", "phi" to "φ", "omega" to "ω",
    "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ", "Pi" to "Π",
    "Sigma" to "Σ", "Phi" to "Φ", "Omega" to "Ω",
)

private val CSS_NAMED_COLORS = mapOf(
    "black" to 0xFF000000L, "white" to 0xFFFFFFFFL, "red" to 0xFFD93025L, "crimson" to 0xFFDC143CL,
    "darkred" to 0xFF8B0000L, "firebrick" to 0xFFB22222L, "indianred" to 0xFFCD5C5CL,
    "tomato" to 0xFFFF6347L, "coral" to 0xFFFF7F50L, "salmon" to 0xFFFA8072L,
    "orangered" to 0xFFFF4500L, "orange" to 0xFFE67C00L, "darkorange" to 0xFFFF8C00L,
    "amber" to 0xFFD97706L, "gold" to 0xFFD4A017L, "goldenrod" to 0xFFDAA520L,
    "yellow" to 0xFFCA8A04L, "khaki" to 0xFFF0E68CL, "olive" to 0xFF808000L,
    "green" to 0xFF188038L, "darkgreen" to 0xFF006400L, "forestgreen" to 0xFF228B22L,
    "seagreen" to 0xFF2E8B57L, "mediumseagreen" to 0xFF3CB371L, "limegreen" to 0xFF32CD32L,
    "lime" to 0xFF16A34AL, "emerald" to 0xFF059669L, "lightgreen" to 0xFF90EE90L,
    "teal" to 0xFF008080L, "darkcyan" to 0xFF008B8BL, "cyan" to 0xFF0891B2L,
    "aqua" to 0xFF00BCD4L, "turquoise" to 0xFF40E0D0L, "skyblue" to 0xFF0284C7L,
    "deepskyblue" to 0xFF00BFFFL, "dodgerblue" to 0xFF1E90FFL, "cornflowerblue" to 0xFF6495EDL,
    "steelblue" to 0xFF4682B4L, "royalblue" to 0xFF4169E1L, "blue" to 0xFF1A73E8L,
    "darkblue" to 0xFF00008BL, "navy" to 0xFF000080L, "midnightblue" to 0xFF191970L,
    "lightblue" to 0xFFADD8E6L, "indigo" to 0xFF4F46E5L, "slateblue" to 0xFF6A5ACDL,
    "purple" to 0xFF7E22CEL, "rebeccapurple" to 0xFF663399L, "darkviolet" to 0xFF9400D3L,
    "violet" to 0xFF8B5CF6L, "orchid" to 0xFFDA70D6L, "plum" to 0xFFDDA0DDL,
    "magenta" to 0xFFD946EFL, "fuchsia" to 0xFFC026D3L, "darkmagenta" to 0xFF8B008BL,
    "mediumvioletred" to 0xFFC71585L, "pink" to 0xFFEC4899L, "lightpink" to 0xFFFFB6C1L,
    "brown" to 0xFFA52A2AL, "maroon" to 0xFF800000L, "sienna" to 0xFFA0522DL,
    "chocolate" to 0xFFD2691EL, "peru" to 0xFFCD853FL,
    "gray" to 0xFF6B7280L, "grey" to 0xFF6B7280L, "dimgray" to 0xFF696969L, "dimgrey" to 0xFF696969L,
    "slategray" to 0xFF64748BL, "slategrey" to 0xFF64748BL, "darkgray" to 0xFFA9A9A9L,
    "darkgrey" to 0xFFA9A9A9L, "silver" to 0xFFC0C0C0L, "lightgray" to 0xFFD3D3D3L, "lightgrey" to 0xFFD3D3D3L,
)

internal val INLINE_VOID_HTML_TAGS = setOf("br", "wbr", "hr")
internal val INLINE_PAIRED_HTML_TAGS = setOf(
    "b", "strong", "i", "em", "cite", "var", "dfn", "u", "ins", "s", "del", "strike",
    "code", "tt", "samp", "kbd", "sup", "sub", "mark", "small", "big", "abbr", "q",
    "span", "font", "a", "ul", "ol", "li", "p", "div", "center", "dl", "dt", "dd",
    "blockquote", "pre", "h1", "h2", "h3", "h4", "h5", "h6",
)

internal data class ParsedHtmlTag(
    val name: String,
    val isClosing: Boolean,
    val isSelfClosing: Boolean,
    val attrs: Map<String, String>,
)

internal data class CalloutHeader(
    val type: String,
    val stripPrefixChars: Int,
)

internal fun decodeHtmlEntities(text: String): String {
    if ('&' !in text) return text
    return HTML_ENTITY_RE.replace(text) { m ->
        val token = m.groupValues[1]
        when {
            token.startsWith("#x", ignoreCase = true) -> {
                val cp = token.substring(2).toIntOrNull(16)
                if (cp != null && cp in 1..0x10FFFF && !Character.isSurrogate(cp.toChar())) {
                    String(Character.toChars(cp))
                } else m.value
            }
            token.startsWith("#") -> {
                val cp = token.substring(1).toIntOrNull(10)
                if (cp != null && cp in 1..0x10FFFF && !Character.isSurrogate(cp.toChar())) {
                    String(Character.toChars(cp))
                } else m.value
            }
            else -> NAMED_HTML_ENTITIES[token] ?: m.value
        }
    }
}

internal fun isHtmlComment(raw: String): Boolean {
    val t = raw.trim()
    return t.startsWith("<!--") && t.endsWith("-->") && t.length >= 7
}

internal fun parseHtmlTag(raw: String): ParsedHtmlTag? {
    val m = HTML_TAG_RE.matchEntire(raw.trim()) ?: return null
    val isClosing = m.groupValues[1] == "/"
    val name = m.groupValues[2].lowercase()
    val attrRaw = m.groupValues[3]
    val isSelfClosing = m.groupValues[4] == "/"
    if (isClosing && attrRaw.isNotBlank()) return null
    val attrs = if (isClosing || attrRaw.isBlank()) {
        emptyMap()
    } else {
        buildMap {
            HTML_ATTR_RE.findAll(attrRaw).forEach { am ->
                val k = am.groupValues[1].lowercase()
                val v = when {
                    am.groups[2] != null -> decodeHtmlEntities(am.groupValues[2])
                    am.groups[3] != null -> decodeHtmlEntities(am.groupValues[3])
                    am.groups[4] != null -> decodeHtmlEntities(am.groupValues[4])
                    else -> ""
                }
                put(k, v)
            }
        }
    }
    return ParsedHtmlTag(name = name, isClosing = isClosing, isSelfClosing = isSelfClosing, attrs = attrs)
}

internal fun parseCssColor(raw: String): Color? {
    val s = raw.trim().lowercase()
    if (s.isEmpty()) return null
    if (s == "transparent") return Color.Transparent
    CSS_NAMED_COLORS[s]?.let { return Color(it) }
    if (s.startsWith("#")) {
        val hex = s.substring(1)
        return when (hex.length) {
            3 -> {
                val r = hex[0].digitToIntOrNull(16) ?: return null
                val g = hex[1].digitToIntOrNull(16) ?: return null
                val b = hex[2].digitToIntOrNull(16) ?: return null
                Color((0xFF shl 24) or ((r * 17) shl 16) or ((g * 17) shl 8) or (b * 17))
            }
            4 -> {
                val r = hex[0].digitToIntOrNull(16) ?: return null
                val g = hex[1].digitToIntOrNull(16) ?: return null
                val b = hex[2].digitToIntOrNull(16) ?: return null
                val a = hex[3].digitToIntOrNull(16) ?: return null
                Color(((a * 17) shl 24) or ((r * 17) shl 16) or ((g * 17) shl 8) or (b * 17))
            }
            6 -> hex.toLongOrNull(16)?.let { Color(0xFF000000L or it) }
            8 -> {
                val v = hex.toLongOrNull(16) ?: return null
                val rgb = (v ushr 8) and 0xFFFFFFL
                val a = v and 0xFFL
                Color((a shl 24) or rgb)
            }
            else -> null
        }
    }
    val rgb = CSS_RGB_RE.matchEntire(s) ?: return null
    val r = rgb.groupValues[1].toFloatOrNull()?.roundToIntClamped255() ?: return null
    val g = rgb.groupValues[2].toFloatOrNull()?.roundToIntClamped255() ?: return null
    val b = rgb.groupValues[3].toFloatOrNull()?.roundToIntClamped255() ?: return null
    val aStr = rgb.groupValues[4]
    val a = if (aStr.isEmpty()) {
        255
    } else if (aStr.endsWith("%")) {
        val pct = aStr.dropLast(1).toFloatOrNull() ?: return null
        (pct / 100f * 255f).roundToIntClamped255()
    } else {
        val f = aStr.toFloatOrNull() ?: return null
        (if (f <= 1f) f * 255f else f).roundToIntClamped255()
    }
    return Color((a shl 24) or (r shl 16) or (g shl 8) or b)
}

private fun Float.roundToIntClamped255(): Int = kotlin.math.round(this).toInt().coerceIn(0, 255)

internal fun parseHtmlAlignment(attrs: Map<String, String>): TextAlign? {
    val direct = attrs["align"]?.trim()?.lowercase()
    val fromStyle = attrs["style"]?.split(';')?.firstNotNullOfOrNull { decl ->
        val idx = decl.indexOf(':')
        if (idx <= 0) null
        else if (decl.substring(0, idx).trim().equals("text-align", ignoreCase = true)) {
            decl.substring(idx + 1).trim().lowercase()
        } else null
    }
    return when (fromStyle ?: direct) {
        "center" -> TextAlign.Center
        "right", "end" -> TextAlign.End
        "left", "start" -> TextAlign.Start
        else -> null
    }
}

internal fun parseCssInlineStyle(
    styleAttr: String?,
    fontColorAttr: String?,
    surfaceBg: Color,
    dark: Boolean,
    overrideTextColor: Color?,
): SpanStyle? {
    var fgColor: Color? = fontColorAttr?.let(::parseCssColor)
    var bgColor: Color? = null
    var weight: FontWeight? = null
    var fontStyle: FontStyle? = null
    var underline = false
    var strike = false
    var mono = false

    if (!styleAttr.isNullOrBlank()) {
        for (decl in styleAttr.split(';')) {
            val colon = decl.indexOf(':')
            if (colon <= 0) continue
            val key = decl.substring(0, colon).trim().lowercase()
            val value = decl.substring(colon + 1).trim().removeSuffix("!important").trim()
            when (key) {
                "color" -> parseCssColor(value)?.let { fgColor = it }
                "background", "background-color" -> {
                    val token = value.split(Regex("\\s+")).firstNotNullOfOrNull(::parseCssColor)
                    if (token != null) bgColor = token
                }
                "font-weight" -> {
                    val lower = value.lowercase()
                    weight = when {
                        lower == "bold" || lower == "bolder" || (lower.toIntOrNull() ?: 0) >= 600 -> FontWeight.SemiBold
                        lower == "500" -> FontWeight.Medium
                        lower == "normal" || lower == "400" -> FontWeight.Normal
                        else -> weight
                    }
                }
                "font-style" -> {
                    val lower = value.lowercase()
                    if (lower == "italic" || lower == "oblique") fontStyle = FontStyle.Italic
                    else if (lower == "normal") fontStyle = FontStyle.Normal
                }
                "text-decoration", "text-decoration-line" -> {
                    val lower = value.lowercase()
                    if ("underline" in lower) underline = true
                    if ("line-through" in lower) strike = true
                }
                "font-family" -> {
                    val lower = value.lowercase()
                    if ("mono" in lower || "courier" in lower || "consolas" in lower || "menlo" in lower) mono = true
                }
            }
        }
    }

    val adjustedBg = bgColor?.let { bg ->
        if (bg == Color.Transparent) Color.Unspecified
        else if (bg.alpha > 0.35f && fgColor == null) bg.copy(alpha = if (dark) 0.28f else 0.22f)
        else bg
    }
    val adjustedFg = fgColor?.let { fg ->
        if (fg == Color.Transparent) Color.Unspecified
        else if (overrideTextColor != null) fg
        else {
            val targetBg = adjustedBg?.takeIf { it != Color.Unspecified && it.alpha >= 0.85f } ?: surfaceBg
            val contrasted = ColorEngine.ensureTextContrast(fg.copy(alpha = 1f), targetBg, minRatio = 4.2, preferDarker = !dark)
            if (fg.alpha < 1f) contrasted.copy(alpha = fg.alpha) else contrasted
        }
    }
    val decoration = when {
        underline && strike -> TextDecoration.combine(listOf(TextDecoration.Underline, TextDecoration.LineThrough))
        underline -> TextDecoration.Underline
        strike -> TextDecoration.LineThrough
        else -> null
    }
    if (adjustedFg == null && adjustedBg == null && weight == null && fontStyle == null && decoration == null && !mono) {
        return null
    }
    return SpanStyle(
        color = adjustedFg ?: Color.Unspecified,
        background = adjustedBg ?: Color.Unspecified,
        fontWeight = weight,
        fontStyle = fontStyle,
        textDecoration = decoration,
        fontFamily = if (mono) Mono else null,
    )
}

internal fun extractCalloutHeader(quote: BlockQuote): CalloutHeader? {
    val firstPara = quote.firstChild as? Paragraph ?: return null
    val firstText = firstPara.firstChild as? org.commonmark.node.Text ?: return null
    val lit = firstText.literal ?: return null
    val m = CALLOUT_PREFIX_RE.find(lit) ?: return null
    return CalloutHeader(type = m.groupValues[1].uppercase(), stripPrefixChars = m.range.last + 1)
}

internal data class InlineRenderConfig(
    val codeBg: Color,
    val codeFg: Color,
    val kbdBg: Color,
    val mathBg: Color,
    val mathFg: Color,
    val markBg: Color,
    val markFg: Color,
    val linkColor: Color,
    val linkStyle: String = "underline",
    val mutedColor: Color,
    val subtleColor: Color,
    val surfaceBg: Color,
    val dark: Boolean,
    val overrideTextColor: Color? = null,
    val baseFontSizeSp: Float = 15f,
    val renderMath: Boolean = true,
    val mathContext: ProtectedMarkdown? = null,
    val fileLinkHandler: ((path: String, lineSpec: String?) -> Unit)? = null,
    val resolveSessionLabel: ((url: String) -> String?)? = null,
    val openUrl: ((url: String) -> Unit)? = null,
    val openImage: ((destination: String, alt: String) -> Unit)? = null,
)

private fun Node.astChildren(): List<Node> = generateSequence(firstChild) { it.next }.toList()

internal fun rawPlainTextFromNode(node: Node): String {
    val sb = StringBuilder()
    fun walk(n: Node) {
        when (n) {
            is org.commonmark.node.Text -> sb.append(n.literal)
            is Code -> sb.append(n.literal)
            is SoftLineBreak, is HardLineBreak -> sb.append('\n')
            else -> n.astChildren().forEach(::walk)
        }
    }
    walk(node)
    return sb.toString()
}

private fun trimBareUrlMatch(raw: String): String {
    var end = raw.length
    while (end > 0) {
        val ch = raw[end - 1]
        when (ch) {
            '.', ',', ';', ':', '!', '?' -> end--
            ')' -> {
                val sub = raw.substring(0, end)
                if (sub.count { it == ')' } > sub.count { it == '(' }) end-- else break
            }
            ']' -> {
                val sub = raw.substring(0, end)
                if (sub.count { it == ']' } > sub.count { it == '[' }) end-- else break
            }
            '}' -> {
                val sub = raw.substring(0, end)
                if (sub.count { it == '}' } > sub.count { it == '{' }) end-- else break
            }
            else -> break
        }
    }
    return raw.substring(0, end)
}

private fun collectClosingHtmlTagCounts(nodes: List<Node>): MutableMap<String, Int> {
    val counts = HashMap<String, Int>()
    fun walk(n: Node) {
        if (n is HtmlInline) {
            val tag = parseHtmlTag(n.literal)
            if (tag != null && tag.isClosing) {
                counts[tag.name] = (counts[tag.name] ?: 0) + 1
            }
        }
        var c = n.firstChild
        while (c != null) {
            walk(c)
            c = c.next
        }
    }
    nodes.forEach(::walk)
    return counts
}

private fun isAcceptedPairedOpenTag(
    tag: ParsedHtmlTag,
    remainingCloseCounts: Map<String, Int>,
    inList: Boolean,
): Boolean {
    if (tag.name !in INLINE_PAIRED_HTML_TAGS) return false
    if ((remainingCloseCounts[tag.name] ?: 0) > 0) return true
    if (tag.name == "li" && inList) return true
    if (tag.name == "a" && ("href" in tag.attrs || "name" in tag.attrs || "id" in tag.attrs)) return true
    if ((tag.name == "span" || tag.name == "font") && ("style" in tag.attrs || "color" in tag.attrs || "class" in tag.attrs)) return true
    if (tag.isSelfClosing && tag.name in setOf("a", "span", "div", "p")) return true
    return false
}

private fun linkSpanStyleFor(cfg: InlineRenderConfig, mediumWeight: Boolean = false): SpanStyle {
    val decoration = if (cfg.linkStyle == "underline") TextDecoration.Underline else TextDecoration.None
    val weight = if (mediumWeight || cfg.linkStyle != "underline") FontWeight.Medium else null
    return SpanStyle(color = cfg.linkColor, textDecoration = decoration, fontWeight = weight)
}

private data class ActiveHtmlFrame(
    val tag: String,
    val spanStyle: SpanStyle? = null,
    val linkHref: String? = null,
    val linkStartOffset: Int = -1,
    val pillKind: String? = null,
    val pillStartOffset: Int = -1,
    val isCodeLike: Boolean = false,
    val appendOnClose: String? = null,
    val listOrdered: Boolean? = null,
    var listCounter: Int = 0,
    val blockBreakOnClose: Int = 0,
)

private fun AnnotatedString.Builder.appendTextWithBareUrls(
    text: String,
    cfg: InlineRenderConfig,
    insideLink: Boolean,
    insideCode: Boolean,
) {
    if (insideLink || insideCode || (!text.contains("http://") && !text.contains("https://") && !text.contains("solbraid://session/", ignoreCase = true) && !text.contains("sb://s/", ignoreCase = true))) {
        append(text)
        return
    }
    var cursor = 0
    for (m in BARE_URL_RE.findAll(text)) {
        val url = trimBareUrlMatch(m.value)
        if (url.length <= 8) continue
        if (m.range.first > cursor) append(text.substring(cursor, m.range.first))
        val sessionBadge = if (url.startsWith("solbraid://session/", true) || url.startsWith("sb://s/", true)) {
            cfg.resolveSessionLabel?.invoke(url)
        } else null
        val displayLabel = if (sessionBadge != null) "\u00A0$sessionBadge\u00A0" else url
        val spanStyle = if (sessionBadge != null) {
            SpanStyle(
                color = cfg.linkColor,
                fontWeight = FontWeight.Medium,
            )
        } else {
            linkSpanStyleFor(cfg)
        }
        val pillStart = length
        val openUrl = cfg.openUrl
        if (openUrl != null) {
            withLink(
                LinkAnnotation.Url(
                    url = url,
                    styles = TextLinkStyles(spanStyle),
                    linkInteractionListener = { openUrl(url) },
                ),
            ) { append(displayLabel) }
        } else {
            withStyle(spanStyle) { append(displayLabel) }
        }
        if (sessionBadge != null) {
            addStringAnnotation(INLINE_PILL_TAG, INLINE_PILL_SESSION, pillStart, length)
        } else if (cfg.linkStyle == "pill") {
            addStringAnnotation(INLINE_PILL_TAG, INLINE_PILL_LINK, pillStart, length)
        }
        cursor = m.range.first + url.length
    }
    if (cursor < text.length) append(text.substring(cursor))
}

private fun AnnotatedString.Builder.appendTextWithMathAndLinks(
    text: String,
    cfg: InlineRenderConfig,
    insideLink: Boolean,
    insideCode: Boolean,
) {
    if (text.isEmpty()) return
    val mathCtx = cfg.mathContext
    if (cfg.renderMath && mathCtx != null && mathCtx.mathItems.isNotEmpty() && text.contains(mathCtx.tokenPrefix)) {
        var cursor = 0
        val prefix = mathCtx.tokenPrefix
        while (cursor < text.length) {
            val start = text.indexOf(prefix, cursor)
            if (start < 0) break
            val end = text.indexOf(MATH_TOKEN_SUFFIX, start + prefix.length)
            if (end < 0) break
            if (start > cursor) {
                appendTextWithBareUrls(text.substring(cursor, start), cfg, insideLink, insideCode)
            }
            val payload = text.substring(start + prefix.length, end)
            val idx = payload.drop(1).toIntOrNull()
            val item = idx?.let { mathCtx.mathItems.getOrNull(it) }
            if (item != null) {
                val pretty = InlineMathFormatter.toPrettyUnicode(item.tex)
                val pillStart = length
                withStyle(
                    SpanStyle(
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Serif,
                        fontStyle = FontStyle.Italic,
                        color = cfg.mathFg,
                    ),
                ) {
                    append("\u00A0$pretty\u00A0")
                }
                addStringAnnotation(INLINE_PILL_TAG, INLINE_PILL_MATH, pillStart, length)
            } else {
                append(text.substring(start, end + 1))
            }
            cursor = end + 1
        }
        if (cursor < text.length) {
            appendTextWithBareUrls(text.substring(cursor), cfg, insideLink, insideCode)
        }
        return
    }
    if (cfg.renderMath && !insideCode && (text.contains('$') || text.contains("\\("))) {
        InlineMathFormatter.appendWithMath(this, text, cfg.mathFg, cfg.mathBg)
    } else {
        appendTextWithBareUrls(text, cfg, insideLink, insideCode)
    }
}

private fun AnnotatedString.Builder.applyHtmlLinkRange(
    href: String,
    start: Int,
    end: Int,
    cfg: InlineRenderConfig,
) {
    if (end <= start || href.isBlank()) return
    val lower = href.lowercase()
    val fileTarget = parseFileLinkTarget(href)
    val openUrl = cfg.openUrl
    val webStyle = linkSpanStyleFor(cfg, mediumWeight = false)
    val fileStyle = linkSpanStyleFor(cfg, mediumWeight = true)
    when {
        (lower.startsWith("https://") || lower.startsWith("http://") || lower.startsWith("mailto:") || lower.startsWith("solbraid://session/") || lower.startsWith("sb://s/")) && openUrl != null -> {
            addLink(
                LinkAnnotation.Url(
                    url = href,
                    styles = TextLinkStyles(webStyle),
                    linkInteractionListener = { openUrl(href) },
                ),
                start,
                end,
            )
        }
        fileTarget != null && cfg.fileLinkHandler != null -> {
            val handler = cfg.fileLinkHandler
            addLink(
                LinkAnnotation.Clickable(
                    tag = "file:$href",
                    styles = TextLinkStyles(fileStyle),
                    linkInteractionListener = { handler(fileTarget.first, fileTarget.second) },
                ),
                start,
                end,
            )
        }
        else -> addStyle(webStyle, start, end)
    }
    if (cfg.linkStyle == "pill") {
        addStringAnnotation(INLINE_PILL_TAG, INLINE_PILL_LINK, start, end)
    }
}

internal fun buildMarkdownInlineAnnotatedString(
    nodes: List<Node>,
    cfg: InlineRenderConfig,
    stripLeadingChars: Int = 0,
    stripLeadingBreakAfterStrip: Boolean = false,
    strikethrough: Boolean = false,
    omitImages: Boolean = false,
    softBreakAsNewline: Boolean = true,
): AnnotatedString {
    val closingCounts = collectClosingHtmlTagCounts(nodes)
    val baseSp = cfg.baseFontSizeSp.coerceIn(10f, 28f)
    val inlineCodeSp: TextUnit = (baseSp * 0.86f).coerceIn(10.5f, 18f).sp
    val inlineCodePadSp: TextUnit = (inlineCodeSp.value * 0.52f).coerceIn(6f, 10f).sp
    val kbdSp: TextUnit = (baseSp * 0.80f).coerceIn(10f, 16f).sp
    val scriptSp: TextUnit = (baseSp * 0.74f).coerceIn(9f, 15f).sp
    val smallSp: TextUnit = (baseSp * 0.84f).coerceIn(10f, 16f).sp
    val bigSp: TextUnit = (baseSp * 1.14f).coerceIn(13f, 24f).sp

    return buildAnnotatedString {
        var remainingStrip = stripLeadingChars
        var awaitingPostStripBreak = stripLeadingChars > 0 && stripLeadingBreakAfterStrip
        var pendingBlockBreak = 0
        var skipNextSoftLineBreak = false
        var trimLeadingSpaceAfterBreak = false
        val htmlStack = ArrayList<ActiveHtmlFrame>(4)
        var commonmarkLinkDepth = 0

        fun inHtmlListOutsideItem(): Boolean {
            val top = htmlStack.lastOrNull() ?: return false
            return top.listOrdered != null
        }

        fun insideAnyLink(): Boolean = commonmarkLinkDepth > 0 || htmlStack.any { !it.linkHref.isNullOrBlank() }
        fun insideAnyCode(): Boolean = htmlStack.any { it.isCodeLike }

        fun trailingNewlines(): Int {
            val s = toString()
            var n = 0
            var i = s.length - 1
            while (i >= 0 && s[i] == '\n') { n++; i-- }
            return n
        }

        fun flushPendingBreak() {
            if (pendingBlockBreak <= 0) return
            if (length > 0) {
                val needed = (pendingBlockBreak - trailingNewlines()).coerceAtLeast(0)
                repeat(needed) { append('\n') }
            }
            pendingBlockBreak = 0
        }

        fun withActiveHtmlStyles(block: AnnotatedString.Builder.() -> Unit) {
            var pushed = 0
            for (i in 0 until htmlStack.size) {
                val st = htmlStack[i].spanStyle ?: continue
                pushStyle(st)
                pushed++
            }
            try {
                block()
            } finally {
                repeat(pushed) { pop() }
            }
        }

        fun closeTopFrame() {
            if (htmlStack.isEmpty()) return
            val frame = htmlStack.removeAt(htmlStack.lastIndex)
            frame.appendOnClose?.let { suffix ->
                val st = if (frame.pillKind == INLINE_PILL_CODE || frame.pillKind == INLINE_PILL_KBD) {
                    SpanStyle(fontSize = inlineCodePadSp)
                } else frame.spanStyle
                if (st != null) withStyle(st) { append(suffix) } else append(suffix)
            }
            if (!frame.pillKind.isNullOrBlank() && frame.pillStartOffset >= 0 && length > frame.pillStartOffset) {
                addStringAnnotation(INLINE_PILL_TAG, frame.pillKind, frame.pillStartOffset, length)
            }
            if (!frame.linkHref.isNullOrBlank() && frame.linkStartOffset >= 0) {
                applyHtmlLinkRange(frame.linkHref, frame.linkStartOffset, length, cfg)
            }
            if (frame.blockBreakOnClose > 0 && length > 0) {
                pendingBlockBreak = maxOf(pendingBlockBreak, frame.blockBreakOnClose)
                skipNextSoftLineBreak = true
            }
        }

        fun handleHtmlInline(rawLiteral: String) {
            if (isHtmlComment(rawLiteral)) return
            val tag = parseHtmlTag(rawLiteral)
            if (tag == null) {
                flushPendingBreak()
                awaitingPostStripBreak = false
                skipNextSoftLineBreak = false
                withActiveHtmlStyles { append(rawLiteral) }
                return
            }
            if (tag.isClosing) {
                closingCounts[tag.name] = ((closingCounts[tag.name] ?: 1) - 1).coerceAtLeast(0)
                // 兼容常见误写 `</br>`（与浏览器 HTML5 解析规范一致）
                if (tag.name == "br") {
                    pendingBlockBreak = 0
                    awaitingPostStripBreak = false
                    append('\n')
                    skipNextSoftLineBreak = true
                    trimLeadingSpaceAfterBreak = true
                    return
                }
                val matchIdx = htmlStack.indexOfLast { it.tag == tag.name }
                if (matchIdx >= 0) {
                    while (htmlStack.size > matchIdx) closeTopFrame()
                    return
                }
                if (tag.name in INLINE_PAIRED_HTML_TAGS) return
                flushPendingBreak()
                withActiveHtmlStyles { append(rawLiteral) }
                return
            }

            when (tag.name) {
                "br" -> {
                    pendingBlockBreak = 0
                    awaitingPostStripBreak = false
                    append('\n')
                    skipNextSoftLineBreak = true
                    trimLeadingSpaceAfterBreak = true
                    return
                }
                "wbr" -> {
                    append('\u200B')
                    return
                }
                "hr" -> {
                    pendingBlockBreak = 0
                    awaitingPostStripBreak = false
                    if (length > 0 && trailingNewlines() == 0) append('\n')
                    withStyle(SpanStyle(color = cfg.subtleColor)) { append("────────") }
                    append('\n')
                    skipNextSoftLineBreak = true
                    trimLeadingSpaceAfterBreak = true
                    return
                }
                "input" -> {
                    if (tag.attrs["type"]?.equals("checkbox", ignoreCase = true) == true) {
                        flushPendingBreak()
                        awaitingPostStripBreak = false
                        skipNextSoftLineBreak = false
                        withActiveHtmlStyles { append(if ("checked" in tag.attrs) "☑ " else "☐ ") }
                    } else {
                        flushPendingBreak()
                        awaitingPostStripBreak = false
                        skipNextSoftLineBreak = false
                        withActiveHtmlStyles { append(rawLiteral) }
                    }
                    return
                }
                "img" -> {
                    val src = tag.attrs["src"]?.trim().orEmpty()
                    val altAttr = tag.attrs["alt"]?.trim().orEmpty()
                    if (src.isEmpty() && "alt" !in tag.attrs) {
                        flushPendingBreak()
                        withActiveHtmlStyles { append(rawLiteral) }
                        return
                    }
                    if (omitImages) return
                    flushPendingBreak()
                    awaitingPostStripBreak = false
                    skipNextSoftLineBreak = false
                    val alt = altAttr.ifBlank { tag.attrs["title"]?.trim().orEmpty() }.ifBlank { "图片" }
                    val openImg = cfg.openImage
                    if (src.isNotBlank() && !insideAnyLink() && openImg != null) {
                        withLink(
                            LinkAnnotation.Clickable(
                                tag = "image:$src",
                                styles = TextLinkStyles(SpanStyle(color = cfg.linkColor, textDecoration = TextDecoration.Underline)),
                                linkInteractionListener = { openImg(src, alt) },
                            ),
                        ) { append("[$alt]") }
                    } else {
                        withStyle(SpanStyle(color = cfg.linkColor)) { append("[$alt]") }
                    }
                    return
                }
            }

            val inList = htmlStack.any { it.listOrdered != null }
            if (!isAcceptedPairedOpenTag(tag, closingCounts, inList)) {
                flushPendingBreak()
                awaitingPostStripBreak = false
                skipNextSoftLineBreak = false
                withActiveHtmlStyles { append(rawLiteral) }
                return
            }
            if (tag.isSelfClosing && tag.name in setOf("a", "span", "div", "p")) return

            when (tag.name) {
                "b", "strong" -> htmlStack.add(ActiveHtmlFrame(tag.name, SpanStyle(fontWeight = FontWeight.SemiBold)))
                "i", "em", "cite", "var", "dfn" -> htmlStack.add(ActiveHtmlFrame(tag.name, SpanStyle(fontStyle = FontStyle.Italic)))
                "u", "ins" -> htmlStack.add(ActiveHtmlFrame(tag.name, SpanStyle(textDecoration = TextDecoration.Underline)))
                "s", "del", "strike" -> htmlStack.add(ActiveHtmlFrame(tag.name, SpanStyle(textDecoration = TextDecoration.LineThrough)))
                "code", "tt", "samp" -> {
                    flushPendingBreak()
                    awaitingPostStripBreak = false
                    skipNextSoftLineBreak = false
                    val pillStart = length
                    val st = SpanStyle(fontFamily = Mono, color = cfg.codeFg, fontSize = inlineCodeSp)
                    withStyle(SpanStyle(fontSize = inlineCodePadSp)) { append('\u00A0') }
                    htmlStack.add(
                        ActiveHtmlFrame(
                            tag = tag.name,
                            spanStyle = st,
                            pillKind = INLINE_PILL_CODE,
                            pillStartOffset = pillStart,
                            isCodeLike = true,
                            appendOnClose = "\u00A0",
                        ),
                    )
                }
                "kbd" -> {
                    flushPendingBreak()
                    awaitingPostStripBreak = false
                    skipNextSoftLineBreak = false
                    val pillStart = length
                    val st = SpanStyle(fontFamily = Mono, color = cfg.codeFg, fontSize = kbdSp, fontWeight = FontWeight.Medium)
                    withStyle(SpanStyle(fontSize = inlineCodePadSp)) { append('\u00A0') }
                    htmlStack.add(
                        ActiveHtmlFrame(
                            tag = tag.name,
                            spanStyle = st,
                            pillKind = INLINE_PILL_KBD,
                            pillStartOffset = pillStart,
                            isCodeLike = true,
                            appendOnClose = "\u00A0",
                        ),
                    )
                }
                "sup" -> htmlStack.add(ActiveHtmlFrame(tag.name, SpanStyle(baselineShift = BaselineShift(0.32f), fontSize = scriptSp)))
                "sub" -> htmlStack.add(ActiveHtmlFrame(tag.name, SpanStyle(baselineShift = BaselineShift(-0.22f), fontSize = scriptSp)))
                "mark" -> htmlStack.add(
                    ActiveHtmlFrame(
                        tag = tag.name,
                        spanStyle = SpanStyle(color = cfg.markFg),
                        pillKind = INLINE_PILL_MARK,
                        pillStartOffset = length,
                    ),
                )
                "small" -> htmlStack.add(ActiveHtmlFrame(tag.name, SpanStyle(fontSize = smallSp, color = cfg.overrideTextColor?.copy(alpha = 0.82f) ?: cfg.mutedColor)))
                "big" -> htmlStack.add(ActiveHtmlFrame(tag.name, SpanStyle(fontSize = bigSp)))
                "abbr" -> htmlStack.add(ActiveHtmlFrame(tag.name, if ("title" in tag.attrs) SpanStyle(textDecoration = TextDecoration.Underline) else null))
                "q" -> {
                    flushPendingBreak()
                    awaitingPostStripBreak = false
                    skipNextSoftLineBreak = false
                    withActiveHtmlStyles { append('“') }
                    htmlStack.add(ActiveHtmlFrame(tag.name, appendOnClose = "”"))
                }
                "span", "font" -> {
                    val css = parseCssInlineStyle(tag.attrs["style"], tag.attrs["color"], cfg.surfaceBg, cfg.dark, cfg.overrideTextColor)
                    htmlStack.add(ActiveHtmlFrame(tag.name, css))
                }
                "a" -> {
                    val href = tag.attrs["href"]?.trim().takeUnless { it.isNullOrBlank() }
                    htmlStack.add(ActiveHtmlFrame(tag.name, linkHref = href, linkStartOffset = if (href != null) length else -1))
                }
                "ul" -> {
                    if (length > 0) pendingBlockBreak = maxOf(pendingBlockBreak, 1)
                    htmlStack.add(ActiveHtmlFrame(tag.name, listOrdered = false, listCounter = 0, blockBreakOnClose = 1))
                }
                "ol" -> {
                    if (length > 0) pendingBlockBreak = maxOf(pendingBlockBreak, 1)
                    val startVal = (tag.attrs["start"]?.toIntOrNull() ?: 1) - 1
                    htmlStack.add(ActiveHtmlFrame(tag.name, listOrdered = true, listCounter = startVal, blockBreakOnClose = 1))
                }
                "li" -> {
                    if (htmlStack.lastOrNull()?.tag == "li") closeTopFrame()
                    if (length > 0 && trailingNewlines() == 0) {
                        pendingBlockBreak = maxOf(pendingBlockBreak, 1)
                    }
                    flushPendingBreak()
                    awaitingPostStripBreak = false
                    skipNextSoftLineBreak = false
                    val listDepth = htmlStack.count { it.listOrdered != null }
                    val indent = if (listDepth > 1) "  ".repeat(listDepth - 1) else ""
                    val parentList = htmlStack.lastOrNull { it.listOrdered != null }
                    val bullet = if (parentList?.listOrdered == true) {
                        parentList.listCounter += 1
                        "$indent${parentList.listCounter}. "
                    } else {
                        "$indent• "
                    }
                    withStyle(SpanStyle(color = cfg.overrideTextColor?.copy(alpha = 0.72f) ?: cfg.subtleColor, fontWeight = FontWeight.Medium)) {
                        append(bullet)
                    }
                    htmlStack.add(ActiveHtmlFrame(tag.name, blockBreakOnClose = 1))
                }
                "p", "blockquote" -> {
                    if (length > 0) pendingBlockBreak = maxOf(pendingBlockBreak, 2)
                    val st = if (tag.name == "blockquote") SpanStyle(color = cfg.overrideTextColor?.copy(alpha = 0.78f) ?: cfg.mutedColor, fontStyle = FontStyle.Italic) else parseCssInlineStyle(tag.attrs["style"], null, cfg.surfaceBg, cfg.dark, cfg.overrideTextColor)
                    htmlStack.add(ActiveHtmlFrame(tag.name, st, blockBreakOnClose = 2))
                }
                "div", "center", "dl", "dt", "dd", "pre", "h1", "h2", "h3", "h4", "h5", "h6" -> {
                    if (length > 0) pendingBlockBreak = maxOf(pendingBlockBreak, 1)
                    val base = when {
                        tag.name.startsWith("h") || tag.name == "dt" -> SpanStyle(fontWeight = FontWeight.SemiBold)
                        tag.name == "pre" -> SpanStyle(fontFamily = Mono, background = cfg.codeBg, color = cfg.codeFg, fontSize = inlineCodeSp)
                        else -> parseCssInlineStyle(tag.attrs["style"], null, cfg.surfaceBg, cfg.dark, cfg.overrideTextColor)
                    }
                    if (tag.name == "dd") {
                        flushPendingBreak()
                        append("  ")
                    }
                    htmlStack.add(ActiveHtmlFrame(tag.name, base, isCodeLike = tag.name == "pre", blockBreakOnClose = 1))
                }
                else -> htmlStack.add(ActiveHtmlFrame(tag.name))
            }
        }

        fun appendBody(current: Node) {
            when (current) {
                is org.commonmark.node.Text -> {
                    val rawLit = current.literal
                    var lit = if (remainingStrip > 0) {
                        val drop = minOf(remainingStrip, rawLit.length)
                        remainingStrip -= drop
                        rawLit.substring(drop)
                    } else rawLit
                    if (lit.isEmpty()) return
                    if (inHtmlListOutsideItem() && lit.isBlank()) return
                    val insideCode = insideAnyCode()
                    if (trimLeadingSpaceAfterBreak && !insideCode) {
                        lit = lit.trimStart { it == ' ' || it == '\t' }
                        if (lit.isEmpty()) return
                    }
                    flushPendingBreak()
                    awaitingPostStripBreak = false
                    skipNextSoftLineBreak = false
                    trimLeadingSpaceAfterBreak = false
                    val insideLink = insideAnyLink()
                    withActiveHtmlStyles {
                        appendTextWithMathAndLinks(lit, cfg, insideLink = insideLink, insideCode = insideCode)
                    }
                }
                is Code -> {
                    flushPendingBreak()
                    awaitingPostStripBreak = false
                    skipNextSoftLineBreak = false
                    trimLeadingSpaceAfterBreak = false
                    withActiveHtmlStyles {
                        val pillStart = length
                        val codeColor = if (insideAnyLink()) cfg.linkColor else cfg.codeFg
                        withStyle(SpanStyle(fontSize = inlineCodePadSp)) { append('\u00A0') }
                        withStyle(SpanStyle(fontFamily = Mono, color = codeColor, fontSize = inlineCodeSp)) {
                            append(current.literal)
                        }
                        withStyle(SpanStyle(fontSize = inlineCodePadSp)) { append('\u00A0') }
                        addStringAnnotation(INLINE_PILL_TAG, INLINE_PILL_CODE, pillStart, length)
                    }
                }
                is Emphasis -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { current.astChildren().forEach(::appendBody) }
                is StrongEmphasis -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { current.astChildren().forEach(::appendBody) }
                is Strikethrough -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { current.astChildren().forEach(::appendBody) }
                is Link -> {
                    flushPendingBreak()
                    awaitingPostStripBreak = false
                    skipNextSoftLineBreak = false
                    val url = current.destination.orEmpty()
                    val lowerUrl = url.lowercase()
                    val fileTarget = parseFileLinkTarget(url)
                    commonmarkLinkDepth++
                    val webStyle = linkSpanStyleFor(cfg, mediumWeight = false)
                    val fileStyle = linkSpanStyleFor(cfg, mediumWeight = true)
                    val linkStart = length
                    try {
                        when {
                            url == STREAM_PENDING_WEB_LINK_URL -> {
                                withStyle(webStyle) {
                                    current.astChildren().forEach(::appendBody)
                                }
                            }
                            url == STREAM_PENDING_FILE_LINK_URL -> {
                                withStyle(fileStyle) {
                                    current.astChildren().forEach(::appendBody)
                                }
                            }
                            (lowerUrl.startsWith("https://") || lowerUrl.startsWith("http://") || lowerUrl.startsWith("mailto:") || lowerUrl.startsWith("solbraid://session/") || lowerUrl.startsWith("sb://s/")) && cfg.openUrl != null -> {
                                val openUrl = cfg.openUrl
                                withLink(
                                    LinkAnnotation.Url(
                                        url = url,
                                        styles = TextLinkStyles(webStyle),
                                        linkInteractionListener = { openUrl(url) },
                                    ),
                                ) { current.astChildren().forEach(::appendBody) }
                            }
                            fileTarget != null && cfg.fileLinkHandler != null -> {
                                val handler = cfg.fileLinkHandler
                                withLink(
                                    LinkAnnotation.Clickable(
                                        tag = "file:$url",
                                        styles = TextLinkStyles(fileStyle),
                                        linkInteractionListener = { handler(fileTarget.first, fileTarget.second) },
                                    ),
                                ) { current.astChildren().forEach(::appendBody) }
                            }
                            fileTarget != null -> withStyle(fileStyle) { current.astChildren().forEach(::appendBody) }
                            else -> withStyle(webStyle) { current.astChildren().forEach(::appendBody) }
                        }
                        if (cfg.linkStyle == "pill" && length > linkStart) {
                            addStringAnnotation(INLINE_PILL_TAG, INLINE_PILL_LINK, linkStart, length)
                        }
                    } finally {
                        commonmarkLinkDepth--
                    }
                }
                is SoftLineBreak -> {
                    if (awaitingPostStripBreak && remainingStrip == 0) {
                        awaitingPostStripBreak = false
                    } else if (skipNextSoftLineBreak) {
                        skipNextSoftLineBreak = false
                    } else if (pendingBlockBreak > 0 || inHtmlListOutsideItem()) {
                        // 由 pendingBlockBreak 统一处理换行，避免列表或段落间多出空行
                    } else {
                        append(if (softBreakAsNewline) "\n" else " ")
                    }
                }
                is HardLineBreak -> {
                    if (awaitingPostStripBreak && remainingStrip == 0) {
                        awaitingPostStripBreak = false
                    } else {
                        pendingBlockBreak = 0
                        skipNextSoftLineBreak = false
                        append('\n')
                    }
                }
                is HtmlInline -> handleHtmlInline(current.literal)
                is MdImage -> {
                    val alt = rawPlainTextFromNode(current).ifBlank { current.title.orEmpty() }.ifBlank { "图片" }
                    if (current.destination == STREAM_PENDING_IMAGE_URL) {
                        flushPendingBreak()
                        awaitingPostStripBreak = false
                        withStyle(SpanStyle(color = cfg.linkColor)) { append("[$alt]") }
                    } else if (omitImages) {
                        return
                    } else {
                        flushPendingBreak()
                        awaitingPostStripBreak = false
                        val openImg = cfg.openImage
                        if (openImg != null && !insideAnyLink()) {
                            withLink(
                                LinkAnnotation.Clickable(
                                    tag = "image:${current.destination}",
                                    styles = TextLinkStyles(SpanStyle(color = cfg.linkColor, textDecoration = TextDecoration.Underline)),
                                    linkInteractionListener = { openImg(current.destination.orEmpty(), alt) },
                                ),
                            ) { append("[$alt]") }
                        } else {
                            withStyle(SpanStyle(color = cfg.linkColor)) { append("[$alt]") }
                        }
                    }
                }
                else -> current.astChildren().forEach(::appendBody)
            }
        }

        if (strikethrough) {
            withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                nodes.forEach(::appendBody)
            }
        } else {
            nodes.forEach(::appendBody)
        }
        while (htmlStack.isNotEmpty()) closeTopFrame()
    }
}

internal data class RenderedTableCell(
    val node: Node,
    val isHeader: Boolean,
    val alignment: TextAlign,
)

internal data class RenderedTableRow(
    val cells: List<RenderedTableCell>,
    val isHeaderRow: Boolean,
)

private val TABLE_MEASURE_CONFIG = InlineRenderConfig(
    codeBg = Color.Transparent,
    codeFg = Color.Black,
    kbdBg = Color.Transparent,
    mathBg = Color.Transparent,
    mathFg = Color.Black,
    markBg = Color.Transparent,
    markFg = Color.Black,
    linkColor = Color.Black,
    mutedColor = Color.Black,
    subtleColor = Color.Black,
    surfaceBg = Color.White,
    dark = false,
    overrideTextColor = Color.Black,
)

internal fun visualCharWidth(ch: Char): Int {
    val c = ch.code
    return when {
        c in 0x1100..0x115F ||
            c in 0x2E80..0x303E ||
            c in 0x3041..0x33FF ||
            c in 0x3400..0x4DBF ||
            c in 0x4E00..0xA4CF ||
            c in 0xAC00..0xD7AF ||
            c in 0xF900..0xFAFF ||
            c in 0xFE10..0xFE6F ||
            c in 0xFF00..0xFF60 ||
            c in 0xFFE0..0xFFE6 ||
            Character.isHighSurrogate(ch) -> 2
        Character.isLowSurrogate(ch) -> 0
        else -> 1
    }
}

internal fun extractTableCellVisibleText(
    cellNode: Node,
    mathContext: ProtectedMarkdown? = null,
    renderMath: Boolean = true,
): String = buildMarkdownInlineAnnotatedString(
    nodes = cellNode.astChildren(),
    cfg = TABLE_MEASURE_CONFIG.copy(renderMath = renderMath, mathContext = mathContext),
).text

internal fun computeTableColumnWidthsDp(
    rows: List<RenderedTableRow>,
    mathContext: ProtectedMarkdown? = null,
    renderMath: Boolean = true,
    fontScale: Float = 1f,
    perCellMathContexts: List<List<ProtectedMarkdown>>? = null,
): List<Float> {
    val maxLens = mutableListOf<Int>()
    rows.take(120).forEachIndexed { rowIdx, row ->
        row.cells.forEachIndexed { colIdx, cell ->
            val cellMath = perCellMathContexts?.getOrNull(rowIdx)?.getOrNull(colIdx) ?: mathContext
            val rendered = extractTableCellVisibleText(cell.node, cellMath, renderMath)
            val maxLineVisual = rendered.lineSequence().maxOfOrNull { line ->
                line.trim().take(160).sumOf(::visualCharWidth)
            } ?: 0
            while (maxLens.size <= colIdx) maxLens += 0
            if (maxLineVisual > maxLens[colIdx]) maxLens[colIdx] = maxLineVisual
        }
    }
    // 超过 120 行的超大表格仍确保列数完整覆盖，避免右侧溢出
    if (rows.size > 120) {
        val totalCols = rows.maxOfOrNull { it.cells.size } ?: 0
        while (maxLens.size < totalCols) maxLens += 12
    }
    val clampedScale = fontScale.coerceIn(0.85f, 1.5f)
    return maxLens.map { len ->
        ((len * 7.4f * clampedScale) + 28f).coerceIn(72f * clampedScale, 260f * clampedScale)
    }
}
