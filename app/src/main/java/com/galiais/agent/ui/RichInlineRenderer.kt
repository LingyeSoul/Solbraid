package com.galiais.agent.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.view.MotionEvent
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import com.galiais.agent.ui.ds.SolMotionTokens
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.galiais.agent.engine.ArtifactKind
import com.galiais.agent.engine.ChatArtifact
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

internal val LocalArtifactDraft = androidx.compose.runtime.compositionLocalOf<((String) -> Unit)?> { null }

internal fun validArtifactAction(type: String?, payload: String?): Boolean =
    type in setOf("prompt", "copy", "notify") && payload != null && payload.length in 1..8000 && payload.isNotBlank()

// This opaque-origin subframe gets its own CSP. srcdoc would inherit the trusted viewer's script policy.
internal fun artifactSandboxResponse() = WebResourceResponse(
    "text/html", "utf-8", 200, "OK",
    mapOf("Content-Security-Policy" to "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data: blob:; font-src data:; base-uri 'none'; form-action 'none'"),
    """<!doctype html><meta charset="utf-8"><script>
        addEventListener("message", function init(event) {
            if (event.source !== parent || event.data?.type !== "solbraid:init") return;
            removeEventListener("message", init);
            document.open();
            document.write(event.data.html);
            document.close();
        });
    </script>""".byteInputStream(),
)

private const val INLINE_ARTIFACT_HOST = "artifact.solbraid.local"

/** 转义 U+2028 / U+2029，确保 JSON 字符串安全嵌入 WebView `evaluateJavascript` 表达式。 */
internal fun escapeJsPayloadLiteral(json: String): String =
    json.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")

/** 离线轻量行内 LaTeX 数学排版器：将 `$...$` / `\(...\)` 转换为高可读性 Unicode 数学排版，零 WebView 开销。 */
internal object InlineMathFormatter {
    private val symbols = mapOf(
        "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ", "epsilon" to "ϵ", "varepsilon" to "ε",
        "zeta" to "ζ", "eta" to "η", "theta" to "θ", "vartheta" to "ϑ", "iota" to "ι", "kappa" to "κ",
        "lambda" to "λ", "mu" to "μ", "nu" to "ν", "xi" to "ξ", "pi" to "π", "rho" to "ρ",
        "sigma" to "σ", "tau" to "τ", "upsilon" to "υ", "phi" to "ϕ", "varphi" to "φ", "chi" to "χ",
        "psi" to "ψ", "omega" to "ω",
        "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ", "Xi" to "Ξ", "Pi" to "Π",
        "Sigma" to "Σ", "Phi" to "Φ", "Psi" to "Ψ", "Omega" to "Ω",
        "infty" to "∞", "partial" to "∂", "nabla" to "∇", "forall" to "∀", "exists" to "∃",
        "emptyset" to "∅", "varnothing" to "∅", "in" to "∈", "notin" to "∉", "subset" to "⊂",
        "supset" to "⊃", "subseteq" to "⊆", "supseteq" to "⊇", "cup" to "∪", "cap" to "∩",
        "pm" to "±", "mp" to "∓", "times" to "×", "div" to "÷", "cdot" to "·", "circ" to "∘",
        "oplus" to "⊕", "otimes" to "⊗", "leq" to "≤", "le" to "≤", "geq" to "≥", "ge" to "≥",
        "neq" to "≠", "ne" to "≠", "approx" to "≈", "equiv" to "≡", "sim" to "∼", "propto" to "∝",
        "ll" to "≪", "gg" to "≫", "to" to "→", "rightarrow" to "→", "leftarrow" to "←",
        "leftrightarrow" to "↔", "mapsto" to "↦", "Rightarrow" to "⇒", "Leftarrow" to "⇐",
        "Leftrightarrow" to "⇔", "iff" to "⟺", "implies" to "⟹", "land" to "∧", "lor" to "∨",
        "neg" to "¬", "perp" to "⊥", "parallel" to "∥", "angle" to "∠", "hbar" to "ℏ", "ell" to "ℓ",
        "dots" to "…", "ldots" to "…", "cdots" to "⋯", "sum" to "∑", "prod" to "∏", "int" to "∫",
        "iint" to "∬", "oint" to "∮", "langle" to "⟨", "rangle" to "⟩", "lceil" to "⌈", "rceil" to "⌉",
        "lfloor" to "⌊", "rfloor" to "⌋", "quad" to " ", "qquad" to "  ", "," to " ", ";" to " ", "!" to "",
        ":" to " ", ">" to " ", "enspace" to " ", "thinspace" to " ", "space" to " ",
        "\\" to "\n", "{" to "{", "}" to "}", "%" to "%", "&" to "&", "$" to "$", "_" to "_", "|" to "‖",
        "cong" to "≅", "therefore" to "∴", "because" to "∵", "degree" to "°", "star" to "★",
        "dagger" to "†", "prime" to "′", "Re" to "ℜ", "Im" to "ℑ", "aleph" to "ℵ", "gets" to "←",
        "uparrow" to "↑", "downarrow" to "↓", "Uparrow" to "⇑", "Downarrow" to "⇓",
        "rightleftharpoons" to "⇌", "bmod" to " mod ",
    )
    private val bb = mapOf(
        'R' to "ℝ", 'N' to "ℕ", 'Z' to "ℤ", 'Q' to "ℚ", 'C' to "ℂ", 'E' to "𝔼", 'P' to "ℙ", 'F' to "𝔽", 'H' to "ℍ",
    )
    private val supMap = mapOf(
        '0' to '⁰', '1' to '¹', '2' to '²', '3' to '³', '4' to '⁴', '5' to '⁵', '6' to '⁶', '7' to '⁷', '8' to '⁸', '9' to '⁹',
        '+' to '⁺', '-' to '⁻', '=' to '⁼', '(' to '⁽', ')' to '⁾', 'n' to 'ⁿ', 'i' to 'ⁱ', 'T' to 'ᵀ', 'k' to 'ᵏ', 'x' to 'ˣ',
    )
    private val subMap = mapOf(
        '0' to '₀', '1' to '₁', '2' to '₂', '3' to '₃', '4' to '₄', '5' to '₅', '6' to '₆', '7' to '₇', '8' to '₈', '9' to '₉',
        '+' to '₊', '-' to '₋', '=' to '₌', '(' to '₍', ')' to '₎', 'a' to 'ₐ', 'e' to 'ₑ', 'i' to 'ᵢ', 'j' to 'ⱼ',
        'k' to 'ₖ', 'm' to 'ₘ', 'n' to 'ₙ', 'o' to 'ₒ', 'p' to 'ₚ', 'r' to 'ᵣ', 's' to 'ₛ', 't' to 'ₜ', 'u' to 'ᵤ', 'v' to 'ᵥ', 'x' to 'ₓ',
    )
    // 匹配行内公式：$...$（避开货币金额如 $100、$10/月、$5元）或 \(...\)
    private val inlineMathRe = Regex("""\\\(([^)\n][^\\\n]*?(?:\\[^)][^\\\n]*?)*?)\\\)|(?<![\\$])\$(?!\s)(?!\d+(?:[.,]\d+)?(?:\s|$|[.,;?!%kKmMbB元万亿/]))([^$\n]+?)(?<!\s)\$(?!\d)""")

    private fun readGroup(s: String, start: Int): Pair<String, Int> {
        var i = start
        while (i < s.length && s[i].isWhitespace()) i++
        if (i >= s.length) return "" to i
        if (s[i] == '{') {
            var depth = 1
            var j = i + 1
            while (j < s.length && depth > 0) {
                if (s[j] == '\\' && j + 1 < s.length) { j += 2; continue }
                if (s[j] == '{') depth++ else if (s[j] == '}') depth--
                j++
            }
            return s.substring(i + 1, (j - 1).coerceAtLeast(i + 1)) to j
        }
        if (s[i] == '\\') {
            var j = i + 1
            if (j < s.length && s[j].isLetter()) while (j < s.length && s[j].isLetter()) j++
            else if (j < s.length) j++
            return s.substring(i, j) to j
        }
        return s[i].toString() to (i + 1)
    }

    fun toPrettyUnicode(tex: String): String {
        val sb = StringBuilder()
        var i = 0
        val s = tex.trim()
        while (i < s.length) {
            when (val ch = s[i]) {
                '{', '}' -> i++
                '^', '_' -> {
                    val (grp, next) = readGroup(s, i + 1)
                    val rendered = toPrettyUnicode(grp)
                    val table = if (ch == '^') supMap else subMap
                    if (rendered.isNotEmpty() && rendered.all { it in table }) {
                        rendered.forEach { sb.append(table[it]) }
                    } else if (rendered.isNotEmpty()) {
                        sb.append(ch).append(if (rendered.length > 1) "($rendered)" else rendered)
                    }
                    i = next
                }
                '\\' -> {
                    var j = i + 1
                    val cmd = if (j < s.length && s[j].isLetter()) {
                        while (j < s.length && s[j].isLetter()) j++
                        s.substring(i + 1, j)
                    } else if (j < s.length) {
                        j++
                        s.substring(i + 1, j)
                    } else ""
                    i = j
                    when (cmd) {
                        "frac", "dfrac", "tfrac", "cfrac" -> {
                            val (a, n1) = readGroup(s, i)
                            val (b, n2) = readGroup(s, n1)
                            val pa = toPrettyUnicode(a)
                            val pb = toPrettyUnicode(b)
                            sb.append(if (pa.length > 2) "($pa)" else pa).append('/').append(if (pb.length > 2) "($pb)" else pb)
                            i = n2
                        }
                        "sqrt" -> {
                            var deg: String? = null
                            var p = i
                            while (p < s.length && s[p].isWhitespace()) p++
                            if (p < s.length && s[p] == '[') {
                                val close = s.indexOf(']', p + 1)
                                if (close > p + 1) {
                                    deg = toPrettyUnicode(s.substring(p + 1, close))
                                    i = close + 1
                                }
                            }
                            val (body, n1) = readGroup(s, i)
                            val pb = toPrettyUnicode(body)
                            val radical = when (deg) {
                                null, "2" -> "√"
                                "3" -> "∛"
                                "4" -> "∜"
                                else -> deg.map { supMap[it] ?: it }.joinToString("") + "√"
                            }
                            sb.append(radical).append(if (pb.length > 1) "($pb)" else pb)
                            i = n1
                        }
                        "begin", "end" -> {
                            val (env, n1) = readGroup(s, i)
                            val isMatrix = env.endsWith("matrix")
                            if (cmd == "begin" && isMatrix) sb.append("[ ")
                            else if (cmd == "end" && isMatrix) sb.append(" ]")
                            else if (cmd == "begin" && env == "cases") sb.append("{ ")
                            i = n1
                        }
                        "pmod" -> {
                            val (body, n1) = readGroup(s, i)
                            sb.append(" (mod ").append(toPrettyUnicode(body)).append(')')
                            i = n1
                        }
                        "mathbb" -> {
                            val (body, n1) = readGroup(s, i)
                            body.forEach { sb.append(bb[it] ?: it) }
                            i = n1
                        }
                        "text", "textrm", "mathrm", "mathbf", "boldsymbol", "mathcal", "operatorname", "boxed" -> {
                            val (body, n1) = readGroup(s, i)
                            sb.append(if (cmd == "text" || cmd == "textrm") body else toPrettyUnicode(body))
                            i = n1
                        }
                        "hat" -> { val (b, n1) = readGroup(s, i); sb.append(toPrettyUnicode(b)).append('\u0302'); i = n1 }
                        "bar", "overline" -> { val (b, n1) = readGroup(s, i); sb.append(toPrettyUnicode(b)).append('\u0304'); i = n1 }
                        "vec" -> { val (b, n1) = readGroup(s, i); sb.append(toPrettyUnicode(b)).append('\u20D7'); i = n1 }
                        "tilde" -> { val (b, n1) = readGroup(s, i); sb.append(toPrettyUnicode(b)).append('\u0303'); i = n1 }
                        "left", "right", "displaystyle", "limits", "nolimits", "big", "Big", "bigg", "Bigg" -> Unit
                        else -> sb.append(symbols[cmd] ?: cmd)
                    }
                }
                else -> { sb.append(if (ch == '-') '−' else ch); i++ }
            }
        }
        return sb.toString()
    }

    fun appendWithMath(builder: AnnotatedString.Builder, rawText: String, mathFg: Color, mathBg: Color) {
        var cursor = 0
        for (m in inlineMathRe.findAll(rawText)) {
            if (m.range.first > cursor) builder.append(rawText.substring(cursor, m.range.first))
            val tex = m.groupValues[1].ifEmpty { m.groupValues[2] }
            val pretty = toPrettyUnicode(tex)
            val start = builder.length
            builder.withStyle(
                SpanStyle(
                    fontFamily = FontFamily.Serif,
                    fontStyle = FontStyle.Italic,
                    color = mathFg,
                ),
            ) {
                append("\u00A0$pretty\u00A0")
            }
            if (mathBg.alpha > 0f) {
                builder.addStringAnnotation(INLINE_PILL_TAG, INLINE_PILL_MATH, start, builder.length)
            }
            cursor = m.range.last + 1
        }
        if (cursor < rawText.length) builder.append(rawText.substring(cursor))
    }
}

/** 聊天内嵌实时离线可视化组件卡片（数学公式 / Mermaid / SVG / 交互图表 / HTML / React 组件）。 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun InlineVisualArtifactCard(
    artifact: ChatArtifact,
    onOpenStudio: ((ChatArtifact) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (artifact.kind == ArtifactKind.SDUI) {
        InlineSduiWidgetCard(artifact = artifact, onOpenStudio = onOpenStudio, modifier = modifier)
        return
    }
    val dark = G.dark
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var draftSuggestion by remember(artifact.id) { mutableStateOf<String?>(null) }
    val promptSender = LocalArtifactDraft.current
    val notifier = LocalChatNotifier.current
    val latestPromptSender by rememberUpdatedState(promptSender)
    val latestNotifier by rememberUpdatedState(notifier)
    val recovery = remember(artifact.id, artifact.content) { PreviewRecovery() }
    val latestRecovery by rememberUpdatedState(recovery)
    var showSource by remember(artifact.id) { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1300); copied = false } }

    val minH = when (artifact.kind) {
        ArtifactKind.MATH -> 54
        ArtifactKind.LATEX -> 64
        ArtifactKind.CHART, ArtifactKind.MERMAID, ArtifactKind.SVG -> 150
        else -> 180
    }
    val maxH = when (artifact.kind) {
        ArtifactKind.MATH -> 220
        ArtifactKind.LATEX -> 280
        ArtifactKind.HTML, ArtifactKind.REACT -> 420
        else -> 320
    }
    var contentHeightDp by remember(artifact.id) { mutableIntStateOf(minH) }
    var pageLoaded by remember(artifact.id) { mutableStateOf(false) }

    val (accent, badgeTint) = when (artifact.kind) {
        ArtifactKind.MATH, ArtifactKind.LATEX -> G.claude to G.claudeTint
        ArtifactKind.MERMAID, ArtifactKind.SVG -> G.codex to G.codexTint
        ArtifactKind.CHART -> G.success to G.successTint
        else -> G.accent to G.accentContainer
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = D.shape(12.dp),
        color = G.surface,
        border = BorderStroke(D.borderWidth, if (showSource) G.border else accent.copy(alpha = 0.28f)),
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(if (G.dark) G.surfaceElevated else G.surfaceSubtle)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    when (artifact.kind) {
                        ArtifactKind.MATH, ArtifactKind.LATEX -> GaliaisIcons.FileLines
                        ArtifactKind.CHART, ArtifactKind.CSV -> GaliaisIcons.Sparkles
                        ArtifactKind.MERMAID, ArtifactKind.SVG -> GaliaisIcons.Layers
                        else -> GaliaisIcons.Code
                    },
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(13.dp),
                )
                Text(
                    artifact.title.ifBlank { artifact.kind.label },
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = G.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (!artifact.streaming) {
                    CompactActionButton(text = if (showSource) "预览" else "源码", onClick = { showSource = !showSource })
                }
                TagPill(
                    text = if (copied) "已复制" else "复制",
                    fg = if (copied) G.success else G.inkMuted,
                    bg = G.surface,
                    border = G.border,
                    onClick = {
                        scope.launch {
                            clipboard.setClipEntry(ClipData.newPlainText(artifact.title, artifact.content).toClipEntry())
                            copied = true
                        }
                    },
                )
                if (onOpenStudio != null) {
                    TagPill(
                        text = "全屏",
                        fg = accent,
                        bg = badgeTint,
                        onClick = { onOpenStudio(artifact) },
                    )
                }
            }
            Hairline()

            draftSuggestion?.let { text ->
                Text("草稿建议\n$text", modifier = Modifier.padding(12.dp), maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
            if (artifact.streaming) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TypingWaveDots(accent, dotSize = 4.5.dp)
                    Text("正在生成${artifact.kind.label}，完成后自动离线渲染…", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                }
            } else if (recovery.failed && !showSource) {
                PreviewRecoveryCard(recovery)
                if (recovery.sourceOnly) CodeBlock(artifact.content, artifact.language)
            } else if (showSource) {
                CodeBlock(artifact.content, artifact.language.ifBlank { artifact.kind.extension }, modifier = Modifier.padding(8.dp))
            } else {
                val svgContent = artifact.content.takeIf { artifact.kind == ArtifactKind.SVG }
                var nativeSvg by remember(svgContent) { mutableStateOf<ParsedNativeSvg?>(null) }
                var loadingSvg by remember(svgContent) { mutableStateOf(svgContent != null) }
                LaunchedEffect(svgContent) {
                    if (svgContent != null) {
                        nativeSvg = NativeSvgSupport.load(svgContent)
                        loadingSvg = false
                    }
                }
                val parsed = nativeSvg
                if (loadingSvg) {
                    Spacer(Modifier.height(120.dp))
                } else if (parsed != null) {
                    NativeSvgCanvasCard(parsed = parsed)
                } else {
                val token = remember(artifact.id, artifact.kind, artifact.content, dark) { java.util.UUID.randomUUID().toString() }
                val latestToken by rememberUpdatedState(token)
                val payloadJson = remember(token) {
                    escapeJsPayloadLiteral(
                        JSONObject()
                            .put("kind", artifact.kind.wire)
                            .put("content", artifact.content)
                            .put("dark", dark)
                            .put("inline", true)
                            .put("documentToken", token)
                            .toString(),
                    )
                }
                val latestPayloadJson by rememberUpdatedState(payloadJson)
                // 防快速滑屏风暴：停留 120ms 后从复用池租借预热 WebView，并配合就绪淡入消除白闪
                var mountWebView by remember(artifact.id, showSource) { mutableStateOf(false) }
                LaunchedEffect(artifact.id, showSource) {
                    delay(120L)
                    mountWebView = true
                }
                val contentAlpha by animateFloatAsState(
                    targetValue = if (pageLoaded) 1f else 0f,
                    animationSpec = tween(SolMotionTokens.resolveDuration(160, LocalReducedMotion.current), easing = GaliaisMotion.SnappyEaseOut),
                    label = "inlineArtifactAlpha",
                )
                val webViewHolder = remember(artifact.id, showSource) { object { var view: ArtifactWebViewPool.PooledArtifactWebView? = null } }
                val interactiveKind = artifact.kind in setOf(ArtifactKind.HTML, ArtifactKind.REACT, ArtifactKind.CHART)
                val lifecycleOwner = LocalLifecycleOwner.current
                DisposableEffect(artifact.id, showSource, lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        val wv = webViewHolder.view ?: return@LifecycleEventObserver
                        when (event) {
                            Lifecycle.Event.ON_PAUSE -> ArtifactWebViewPool.onWebViewHidden(wv)
                            Lifecycle.Event.ON_RESUME -> ArtifactWebViewPool.onWebViewVisible(wv)
                            else -> Unit
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose {
                        lifecycleOwner.lifecycle.removeObserver(observer)
                    }
                }
                Box(Modifier.fillMaxWidth().height(contentHeightDp.coerceIn(minH, maxH).dp), contentAlignment = Alignment.Center) {
                    if (!mountWebView) {
                        Text("正在准备${artifact.kind.label}预览…", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle)
                    } else {
                        androidx.compose.runtime.key(artifact.id, showSource) {
                            AndroidView(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(contentHeightDp.coerceIn(minH, maxH).dp)
                                    .graphicsLayer { alpha = contentAlpha },
                                factory = { ctx ->
                                    pageLoaded = false
                                    ArtifactWebViewPool.acquire(ctx, interactiveScrollLock = interactiveKind).apply {
                                        addJavascriptInterface(
                                            object {
                                                @JavascriptInterface
                                                fun onHeight(px: Int) {
                                                    post {
                                                        if (webViewHolder.view !== this@apply) return@post
                                                        val target = px.coerceIn(minH, maxH)
                                                        if (kotlin.math.abs(target - contentHeightDp) > 8) contentHeightDp = target
                                                    }
                                                }

                                                @JavascriptInterface
                                                fun onWidgetAction(documentToken: String?, type: String?, payload: String?) {
                                                    if (!validArtifactAction(type, payload)) return
                                                    post {
                                                        if (webViewHolder.view !== this@apply || documentToken != latestToken) return@post
                                                        val text = payload.orEmpty().trim()
                                                        when (type) {
                                                            "prompt" -> if (text.isNotEmpty()) {
                                                                latestPromptSender?.invoke(text) ?: run { draftSuggestion = text }
                                                            }
                                                            "copy" -> if (text.isNotEmpty()) {
                                                                scope.launch {
                                                                    clipboard.setClipEntry(ClipData.newPlainText("widget", text).toClipEntry())
                                                                    latestNotifier?.invoke("已复制到剪贴板")
                                                                }
                                                            }
                                                            "notify" -> if (text.isNotEmpty()) latestNotifier?.invoke(text)
                                                        }
                                                    }
                                                }
                                            },
                                            "SolbraidInlineBridge",
                                        )
                                        webViewClient = object : ArtifactWebViewClient({ dead ->
                                            if (webViewHolder.view === dead) {
                                                webViewHolder.view = null
                                                pageLoaded = false
                                                latestRecovery.crashed()
                                            }
                                        }) {
                                            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                                                val uri = request?.url ?: return null
                                                val scheme = uri.scheme?.lowercase()
                                                if (scheme in setOf("about", "data", "blob")) return null
                                                if (uri.host != INLINE_ARTIFACT_HOST) return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), "".byteInputStream())
                                                if (!request.isForMainFrame && uri.path == "/artifact-sandbox.html") return artifactSandboxResponse()
                                                val name = uri.lastPathSegment?.takeIf { it in setOf("artifact-viewer.html", "artifact-latex.js", "artifact-mermaid.js", "artifact-renderer.js") }
                                                    ?: return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), "".byteInputStream())
                                                val mime = if (name.endsWith(".html")) "text/html" else "application/javascript"
                                                return runCatching { WebResourceResponse(mime, "utf-8", ctx.assets.open("galiais/runtime/$name")) }
                                                    .getOrElse { WebResourceResponse("text/plain", "utf-8", 404, "Missing Asset", emptyMap(), "".byteInputStream()) }
                                            }

                                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean =
                                                request == null || request.isForMainFrame || request.url.toString() != "https://$INLINE_ARTIFACT_HOST/artifact-sandbox.html"

                                            override fun onPageFinished(view: WebView?, url: String?) {
                                                if (view == null || view !== webViewHolder.view || url?.substringBefore('?') != "https://$INLINE_ARTIFACT_HOST/artifact-viewer.html") return
                                                val currentPayload = latestPayloadJson
                                                view.tag = currentPayload
                                                view.evaluateJavascript("window.SolbraidStudio && window.SolbraidStudio.render($currentPayload);") {
                                                    if (webViewHolder.view === view) pageLoaded = true
                                                }
                                            }
                                        }
                                        webViewHolder.view = this
                                        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                                            ArtifactWebViewPool.onWebViewVisible(this)
                                        }
                                        loadUrl("https://$INLINE_ARTIFACT_HOST/artifact-viewer.html?dark=${if (dark) 1 else 0}")
                                    }
                                },
                                onReset = null,
                                onRelease = { wv ->
                                    if (webViewHolder.view === wv) webViewHolder.view = null
                                    ArtifactWebViewPool.recycle(wv)
                                },
                                update = { wv ->
                                    if (webViewHolder.view !== wv) return@AndroidView
                                    // 去重：仅当内容/主题变化时重渲染 WebView，彻底杜绝父重组触发的重复渲染与高度抖动风暴
                                    if (pageLoaded && wv.tag != payloadJson) {
                                        wv.tag = payloadJson
                                        wv.evaluateJavascript("window.SolbraidStudio && window.SolbraidStudio.render($payloadJson);", null)
                                    }
                                },
                            )
                        }
                        if (!pageLoaded) {
                            Text("正在离线渲染${artifact.kind.label}…", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle)
                        }
                    }
                }
                }
            }
        }
    }
}

internal data class CsvPreview(
    val headers: List<String>,
    val rows: List<List<String>>,
    val totalRows: Int,
    val totalColumns: Int,
) {
    val rowsTruncated get() = totalRows > rows.size
    val columnsTruncated get() = totalColumns > headers.size
}

internal fun parseCsvPreview(text: String): CsvPreview {
    val lines = text.lineSequence().filter { it.isNotBlank() }.iterator()
    if (!lines.hasNext()) return CsvPreview(emptyList(), emptyList(), 0, 0)
    val header = lines.next()
    val sep = if ('\t' in header && ',' !in header) '\t' else ','
    var totalColumns = 0
    fun scan(line: String, limit: Int): List<String> {
        val cells = mutableListOf<String>()
        val cell = StringBuilder()
        var column = 0
        var quoted = false
        var i = 0
        while (i < line.length) {
            val c = line[i++]
            if (c == '"') {
                if (quoted && i < line.length && line[i] == '"') {
                    i++
                    if (column < limit) cell.append('"')
                } else quoted = !quoted
            } else if (!quoted && c == sep) {
                if (column < limit) cells.add(cell.toString().trim())
                cell.clear()
                column++
            } else if (column < limit) cell.append(c)
        }
        if (column < limit) cells.add(cell.toString().trim())
        totalColumns = maxOf(totalColumns, column + 1)
        return cells
    }
    val headers = scan(header, 24)
    val maxRows = minOf(30, 400 / headers.size - 1)
    val rows = mutableListOf<List<String>>()
    var totalRows = 0
    while (lines.hasNext()) {
        val keep = totalRows++ < maxRows
        val cells = scan(lines.next(), if (keep) headers.size else 0)
        if (keep) rows.add(cells)
    }
    return CsvPreview(headers, rows, totalRows, totalColumns)
}

/** 原生 Compose 可排序 CSV/TSV 数据表格（零 WebView 开销，支持点击列头排序 + 内联迷你数值条 + 全屏图表）。 */
@Composable
fun InlineCsvTableCard(
    csvText: String,
    onOpenStudio: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val parsed by rememberBackgroundValue<CsvPreview?>(null, csvText) { parseCsvPreview(csvText) }
    val preview = parsed ?: run {
        Text("正在读取表格…", modifier = modifier)
        return
    }
    if (preview.rows.isEmpty()) {
        CodeBlock(csvText, "csv", modifier = modifier)
        return
    }
    val (headers, rawRows) = preview
    var sortCol by remember(csvText) { mutableIntStateOf(-1) }
    var sortAsc by remember(csvText) { mutableStateOf(true) }
    var showRaw by remember(csvText) { mutableStateOf(false) }

    val sortedRows by rememberBackgroundValue(rawRows, rawRows, sortCol, sortAsc) {
        if (sortCol < 0) rawRows else rawRows.sortedWith { a, b ->
            val va = a.getOrNull(sortCol).orEmpty()
            val vb = b.getOrNull(sortCol).orEmpty()
            val na = va.toDoubleOrNull()
            val nb = vb.toDoubleOrNull()
            val cmp = if (na != null && nb != null) na.compareTo(nb) else va.compareTo(vb, ignoreCase = true)
            if (sortAsc) cmp else -cmp
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = D.shape(12.dp),
        color = G.surface,
        border = BorderStroke(0.75.dp, G.border),
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth().background(G.surfaceSubtle).padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(GaliaisIcons.FileLines, contentDescription = null, tint = G.accent, modifier = Modifier.size(13.dp))
                Text("数据表 · ${rawRows.size} 行 × ${headers.size} 列（点击表头可排序）", style = MaterialTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                CompactActionButton(text = if (showRaw) "表格" else "源码", onClick = { showRaw = !showRaw })
                if (onOpenStudio != null) {
                    TagPill("图表视图", fg = G.accent, bg = G.accentContainer, onClick = onOpenStudio)
                }
            }
            Hairline()
            if (showRaw) {
                CodeBlock(csvText, "csv", modifier = Modifier.padding(8.dp))
            } else {
                Column(Modifier.horizontalScroll(rememberScrollState())) {
                    Row(Modifier.background(if (G.dark) G.surfaceElevated else G.surfaceSubtle)) {
                        headers.forEachIndexed { idx, h ->
                            val marker = if (sortCol == idx) (if (sortAsc) " ↑" else " ↓") else ""
                            Text(
                                "$h$marker",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (sortCol == idx) G.accent else G.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .width(124.dp)
                                    .clickable {
                                        if (sortCol == idx) sortAsc = !sortAsc else { sortCol = idx; sortAsc = true }
                                    }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                    }
                    Hairline()
                    sortedRows.forEachIndexed { rIdx, row ->
                        Row(Modifier.background(if (rIdx % 2 == 1) G.surfaceSubtle.copy(alpha = 0.45f) else Color.Transparent)) {
                            headers.indices.forEach { cIdx ->
                                Text(
                                    row.getOrNull(cIdx).orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = G.ink,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.width(124.dp).padding(horizontal = 10.dp, vertical = 7.dp),
                                )
                            }
                        }
                        if (rIdx < sortedRows.lastIndex) Hairline()
                    }
                    if (preview.rowsTruncated || preview.columnsTruncated) {
                        Text("仅预览前 ${rawRows.size} 行 × ${headers.size} 列，共 ${preview.totalRows} 行 × ${preview.totalColumns} 列。", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle, modifier = Modifier.padding(10.dp))
                    }
                }
            }
        }
    }
}

/** Markdown and attachments share loading, file resolution and the native image preview. */
@Composable
fun InlineImageCard(destination: String, alt: String, modifier: Modifier = Modifier) {
    val image = remember(destination, alt) { com.galiais.agent.engine.MessageImage(destination, name = alt) }
    MessageImageCard(image, modifier.fillMaxWidth(), showCaption = true)
}
