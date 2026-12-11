package com.galiais.agent.ui

import android.graphics.Canvas as AndroidCanvas
import android.graphics.RectF
import android.graphics.Picture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.dp
import com.caverock.androidsvg.PreserveAspectRatio
import com.caverock.androidsvg.SVG

/** 在后台解析静态 SVG 并录制为 Picture，缩放和平移时直接回放。 */
internal object NativeSvgSupport {
    private val UNSAFE_OR_DYNAMIC_RE = Regex(
        """<\s*(?:script|foreignObject|animate|animateTransform|animateMotion|set)\b|\bon[a-z]{3,16}\s*=""",
        RegexOption.IGNORE_CASE,
    )
    private val SVG_TAG_RE = Regex("""<\s*svg\b[\s\S]*?</\s*svg\s*>""", RegexOption.IGNORE_CASE)

    /** 判断文本是否适合原生 AndroidSVG 渲染（静态安全且包含完整 `<svg>...</svg>`）。 */
    fun canRenderNatively(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.length < 16 || trimmed.length > 256_000) return false
        if (UNSAFE_OR_DYNAMIC_RE.containsMatchIn(trimmed)) return false
        return SVG_TAG_RE.containsMatchIn(trimmed)
    }

    private val cache = LinkedHashMap<String, ParsedNativeSvg?>(16, 0.75f, true)

    suspend fun load(raw: String): ParsedNativeSvg? = withContext(Dispatchers.Default) {
        if (raw.length > 256_000) return@withContext null
        synchronized(cache) {
            if (cache.containsKey(raw)) return@synchronized cache[raw]
            parseSvg(raw).also {
                cache[raw] = it
                if (cache.size > 16) cache.remove(cache.keys.first())
            }
        }
    }

    private fun parseSvg(raw: String): ParsedNativeSvg? {
        if (!canRenderNatively(raw)) return null
        val snippet = SVG_TAG_RE.find(raw)?.value ?: return null
        return runCatching {
            val svg = SVG.getFromString(snippet)
            val vb = svg.documentViewBox
            val w = vb?.width()?.takeIf { it.isFinite() && it > 1f }
                ?: svg.documentWidth.takeIf { it.isFinite() && it > 1f }
                ?: 320f
            val h = vb?.height()?.takeIf { it.isFinite() && it > 1f }
                ?: svg.documentHeight.takeIf { it.isFinite() && it > 1f }
                ?: 180f
            if (vb == null) {
                svg.setDocumentViewBox(0f, 0f, w, h)
            }
            svg.setDocumentWidth("100%")
            svg.setDocumentHeight("100%")
            svg.documentPreserveAspectRatio = PreserveAspectRatio.LETTERBOX
            val aspect = (w / h).coerceIn(0.45f, 3.6f)
            val suggestedHeightDp = (320f / aspect).toInt().coerceIn(120, 300)
            val scale = 1024.0 / maxOf(w, h)
            val picture = svg.renderToPicture((w * scale).roundToInt().coerceAtLeast(1), (h * scale).roundToInt().coerceAtLeast(1))
            ParsedNativeSvg(picture, suggestedHeightDp)
        }.getOrNull()
    }
}

internal data class ParsedNativeSvg(
    val picture: Picture,
    val suggestedHeightDp: Int,
)

@Composable
internal fun NativeSvgCanvasCard(
    parsed: ParsedNativeSvg,
    modifier: Modifier = Modifier,
    backdropColor: Color = if (G.dark) Color(0xFF141820) else Color(0xFFFFFFFF),
) {
    InteractiveZoomPanBox(
        modifier = modifier
            .fillMaxWidth()
            .height(parsed.suggestedHeightDp.dp)
            .background(backdropColor),
    ) {
        Canvas(Modifier.fillMaxSize().padding(10.dp)) {
            if (size.width <= 1f || size.height <= 1f) return@Canvas
            drawIntoCanvas { canvas ->
                val native: AndroidCanvas = canvas.nativeCanvas
                native.save()
                try {
                    native.clipRect(0f, 0f, size.width, size.height)
                    val picture = parsed.picture
                    val scale = minOf(size.width / picture.width, size.height / picture.height)
                    val left = (size.width - picture.width * scale) / 2f
                    val top = (size.height - picture.height * scale) / 2f
                    native.drawPicture(picture, RectF(left, top, size.width - left, size.height - top))
                } finally {
                    native.restore()
                }
            }
        }
    }
}
