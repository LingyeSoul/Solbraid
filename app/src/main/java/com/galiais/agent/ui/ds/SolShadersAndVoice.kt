package com.galiais.agent.ui.ds

import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.AmbientAnimationClock
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.LocalReducedMotion
import com.galiais.agent.ui.rememberAmbientAnimationActive
import com.galiais.agent.ui.rememberAmbientElapsedMsState
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Solbraid 扩展包 C（Part 1）：AGSL 高阶着色器特效、实时声纹环与生图/粘连视觉原语。
 * 吸收 Libraries.dev（`Liquid Metal / Gooey / Voice Ring / Image FX`）与 Rare UI（`Fluid Orb / Grid Reveal`）。
 * 约束：全部连续动效经由全局共享 [AmbientAnimationClock] 驱动；API 33+ 启用 AGSL，API 28-32 无缝降级 Canvas。
 */

enum class SolOrbPhase {
    Idle,
    Thinking,
    Listening,
    Speaking,
}

object SolAgslSupport {
    val isSupported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    const val FLUID_ORB_AGSL: String = """
        uniform float2 uResolution;
        uniform float uTime;
        uniform float uEnergy;
        layout(color) uniform half4 uColorA;
        layout(color) uniform half4 uColorB;

        half4 main(float2 fragCoord) {
            float2 res = max(uResolution, float2(1.0, 1.0));
            float2 uv = (fragCoord - 0.5 * res) / min(res.x, res.y);
            float r = length(uv);
            float mask = smoothstep(0.50, 0.44, r);
            float a = atan(uv.y, uv.x);
            float wave = 0.5 + 0.5 * sin(uTime * 1.9 + uv.x * 4.5 + cos(uTime * 1.3 + uv.y * 4.0) + sin(a * 3.0) * uEnergy);
            float glow = smoothstep(0.46, 0.06, r) * (0.65 + 0.35 * uEnergy);
            half4 col = mix(uColorB, uColorA, half(wave));
            return half4(col.rgb * half(0.75 + glow * 0.45) * half(mask), half(mask));
        }
    """

    const val LIQUID_SHEEN_AGSL: String = """
        uniform float2 uResolution;
        uniform float uTime;
        layout(color) uniform half4 uTint;

        half4 main(float2 fragCoord) {
            float2 res = max(uResolution, float2(1.0, 1.0));
            float2 uv = fragCoord / res;
            float sweep = fract(uTime * 0.28);
            float diag = uv.x * 0.72 + uv.y * 0.28;
            float band = exp(-pow((diag - (sweep * 1.6 - 0.3)) * 7.5, 2.0));
            return half4(uTint.rgb * half(band * 0.36), half(band * 0.36));
        }
    """
}

/** 面向全版本兼容的着色器封装接口：防止 API 28–32 字节码/lambda 直接引用 `RuntimeShader`。 */
private interface SolAgslHandle {
    fun orbBrush(width: Float, height: Float, timeSec: Float, energy: Float, colorA: Int, colorB: Int): Brush? = null
    fun sheenBrush(width: Float, height: Float, timeSec: Float, tint: Int): Brush? = null
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class SolAgslShaderHandle(source: String) : SolAgslHandle {
    private val shader = RuntimeShader(source)
    private val cachedBrush = ShaderBrush(shader)

    override fun orbBrush(
        width: Float,
        height: Float,
        timeSec: Float,
        energy: Float,
        colorA: Int,
        colorB: Int,
    ): Brush? = runCatching {
        shader.setFloatUniform("uResolution", width.coerceAtLeast(1f), height.coerceAtLeast(1f))
        shader.setFloatUniform("uTime", timeSec)
        shader.setFloatUniform("uEnergy", energy)
        shader.setColorUniform("uColorA", colorA)
        shader.setColorUniform("uColorB", colorB)
        cachedBrush
    }.getOrNull()

    override fun sheenBrush(width: Float, height: Float, timeSec: Float, tint: Int): Brush? = runCatching {
        shader.setFloatUniform("uResolution", width.coerceAtLeast(1f), height.coerceAtLeast(1f))
        shader.setFloatUniform("uTime", timeSec)
        shader.setColorUniform("uTint", tint)
        cachedBrush
    }.getOrNull()
}

private fun createSolAgslHandle(source: String): SolAgslHandle? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        runCatching { SolAgslShaderHandle(source) }.getOrNull()
    } else {
        null
    }

/** 纯函数指数平滑实时声纹能量（钳位 `[0f, 1f]`，防止麦克风脉冲抖动或 NaN 刺眼）。 */
fun smoothSolAudioLevel(
    previous: Float,
    target: Float,
    alpha: Float = 0.28f,
): Float {
    val p = if (previous.isFinite()) previous.coerceIn(0f, 1f) else 0f
    val t = if (target.isFinite()) target.coerceIn(0f, 1f) else 0f
    val a = if (alpha.isFinite()) alpha.coerceIn(0.05f, 1f) else 0.28f
    return (p + (t - p) * a).coerceIn(0f, 1f)
}

/** 纯函数计算生图网格渐显每格透明度 `[0f, 1f]`（按对角波浪从左上至右下揭示）。 */
fun computeSolGridRevealAlpha(
    col: Int,
    row: Int,
    cols: Int,
    rows: Int,
    progress: Float,
): Float {
    val safeCols = cols.coerceAtLeast(1)
    val safeRows = rows.coerceAtLeast(1)
    val p = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 0f
    if (p <= 0f) return 0f
    if (p >= 1f) return 1f
    val maxIdx = (safeCols - 1 + safeRows - 1).coerceAtLeast(1).toFloat()
    val cellPos = ((col.coerceIn(0, safeCols - 1) + row.coerceIn(0, safeRows - 1)).toFloat() / maxIdx) * 0.68f
    return ((p - cellPos) / 0.32f).coerceIn(0f, 1f)
}

/** 纯函数计算 Gooey 粘连桥接因子（距离越近粘连桥越强）。 */
fun computeSolGooeyBridgeFactor(distanceFraction: Float): Float {
    if (!distanceFraction.isFinite()) return 0f
    val d = abs(distanceFraction)
    return (1f - d).coerceIn(0f, 1f)
}

/**
 * 流体智能光球（API 33+ AGSL 着色器 / API 28-32 多层渐变平滑降级 / 减弱动效静态球）：
 * 适配待机、思考、聆听与语音输出四态。
 */
@Composable
fun SolFluidOrb(
    phase: SolOrbPhase,
    modifier: Modifier = Modifier,
    audioLevel: Float = 0f,
    size: Dp = 56.dp,
    primaryColor: Color = G.accent,
    secondaryColor: Color = G.artifact,
) {
    val reducedMotion = LocalReducedMotion.current
    val active = phase != SolOrbPhase.Idle
    val animateNow = rememberAmbientAnimationActive(active = active)
    val clockMs = if (animateNow) rememberAmbientElapsedMsState(smoothMotion = false, active = true) else null
    var smoothedAudio by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(audioLevel, phase) {
        val target = if (phase == SolOrbPhase.Listening || phase == SolOrbPhase.Speaking) audioLevel else 0.15f
        smoothedAudio = smoothSolAudioLevel(smoothedAudio, target)
    }

    val agslHandle = remember { createSolAgslHandle(SolAgslSupport.FLUID_ORB_AGSL) }

    Canvas(modifier = modifier.size(size).clip(CircleShape)) {
        val tSec = if (clockMs != null) (clockMs.value % 60_000L) / 1_000f else 0f
        val energy = when (phase) {
            SolOrbPhase.Idle -> 0.08f
            SolOrbPhase.Thinking -> 0.35f
            SolOrbPhase.Listening, SolOrbPhase.Speaking -> (0.28f + 0.72f * smoothedAudio).coerceIn(0f, 1f)
        }
        val agslBrush = if (agslHandle != null && !reducedMotion) {
            agslHandle.orbBrush(
                width = this.size.width,
                height = this.size.height,
                timeSec = tSec,
                energy = energy,
                colorA = primaryColor.toArgb(),
                colorB = secondaryColor.toArgb(),
            )
        } else {
            null
        }

        if (agslBrush != null) {
            drawCircle(brush = agslBrush, radius = this.size.minDimension / 2f)
        } else {
            val r = this.size.minDimension / 2f
            val wobble = if (clockMs != null) sin(tSec * 2.2f) * r * (0.08f + 0.12f * energy) else 0f
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(primaryColor.copy(alpha = 0.92f), secondaryColor.copy(alpha = 0.65f), Color.Transparent),
                    center = Offset(center.x + wobble, center.y - wobble * 0.5f),
                    radius = r * 1.1f,
                ),
                radius = r,
            )
            drawCircle(
                color = primaryColor.copy(alpha = 0.25f + 0.3f * energy),
                radius = r - 1.dp.toPx(),
                style = Stroke(width = 1.2.dp.toPx()),
            )
        }
    }
}

/**
 * 实时声纹光环（对标 Libraries.dev `Voice Ring` + Cilo `Voice Glow`）：
 * 按声音包络实时调制多谐波光环厚度，减弱动效时切换为静谧同心双环。
 */
@Composable
fun SolVoiceRing(
    phase: SolOrbPhase,
    audioLevel: Float,
    modifier: Modifier = Modifier,
    size: Dp = 84.dp,
    tone: SolTone = when (phase) {
        SolOrbPhase.Listening -> SolTone.Accent
        SolOrbPhase.Speaking -> SolTone.Success
        SolOrbPhase.Thinking -> SolTone.Info
        SolOrbPhase.Idle -> SolTone.Neutral
    },
) {
    val reducedMotion = LocalReducedMotion.current
    val active = phase != SolOrbPhase.Idle
    val animateNow = rememberAmbientAnimationActive(active = active)
    val clockMs = if (animateNow) rememberAmbientElapsedMsState(smoothMotion = true, active = true) else null
    val accent = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Solid).container
    var env by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(audioLevel, phase) {
        env = smoothSolAudioLevel(env, if (active) audioLevel else 0f)
    }

    Canvas(modifier = modifier.size(size)) {
        val baseR = this.size.minDimension * 0.34f
        val strokeBase = 2.5.dp.toPx()
        if (reducedMotion || clockMs == null) {
            drawCircle(
                color = accent.copy(alpha = 0.28f),
                radius = baseR + 6.dp.toPx() * env,
                style = Stroke(width = strokeBase),
            )
            drawCircle(
                color = accent.copy(alpha = if (active) 0.90f else 0.45f),
                radius = baseR,
                style = Stroke(width = strokeBase),
            )
            return@Canvas
        }

        val t = (clockMs.value % 60_000L) / 1_000f
        val segments = 56
        val path = Path()
        for (i in 0..segments) {
            val theta = (i.toFloat() / segments) * (2.0 * PI)
            val ripple = sin(theta * 3.0 + t * 4.0) * 0.5 + cos(theta * 5.0 - t * 3.2) * 0.5
            val amp = baseR * (0.04f + 0.16f * env)
            val r = baseR + amp * ripple.toFloat()
            val px = center.x + (r * cos(theta)).toFloat()
            val py = center.y + (r * sin(theta)).toFloat()
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        path.close()
        drawPath(
            path = path,
            color = accent.copy(alpha = 0.22f),
            style = Stroke(width = strokeBase * 3.2f, cap = StrokeCap.Round),
        )
        drawPath(
            path = path,
            color = accent,
            style = Stroke(width = strokeBase, cap = StrokeCap.Round),
        )
    }
}

/** AI 生图与资源网格渐进揭示容器（对标 Libraries.dev `Image FX` + Rare UI `Grid Reveal`）。 */
@Composable
fun SolGridReveal(
    progress: Float,
    modifier: Modifier = Modifier,
    cols: Int = 8,
    rows: Int = 6,
    content: @Composable BoxScope.() -> Unit,
) {
    val g = G
    val d = D
    val clamped = progress.coerceIn(0f, 1f)
    val reducedMotion = LocalReducedMotion.current
    val shape = d.cardShape

    Box(
        modifier = modifier
            .clip(shape)
            .background(g.surfaceSubtle),
    ) {
        Box(modifier = Modifier.alpha(if (reducedMotion) clamped else (0.15f + 0.85f * clamped))) {
            content()
        }
        if (clamped < 1f) {
            Canvas(Modifier.matchParentSize()) {
                val cw = this.size.width / cols.coerceAtLeast(1)
                val ch = this.size.height / rows.coerceAtLeast(1)
                for (r in 0 until rows.coerceAtLeast(1)) {
                    for (c in 0 until cols.coerceAtLeast(1)) {
                        val revealed = computeSolGridRevealAlpha(c, r, cols, rows, clamped)
                        val maskAlpha = (1f - revealed).coerceIn(0f, 1f)
                        if (maskAlpha > 0.02f) {
                            drawRect(
                                color = g.surface.copy(alpha = 0.78f * maskAlpha),
                                topLeft = Offset(c * cw, r * ch),
                                size = Size(cw + 0.5f, ch + 0.5f),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 液态金属高光扫掠修饰符（对标 Libraries.dev `Liquid Metal` + beUI `Metallic Button`）。 */
fun Modifier.solLiquidSheen(
    active: Boolean = true,
    color: Color = Color.Unspecified,
    cornerRadius: Dp = 14.dp,
): Modifier = composed {
    if (!active) return@composed this
    val resolved = if (color != Color.Unspecified) color else G.accent
    val reducedMotion = LocalReducedMotion.current
    val animateNow = rememberAmbientAnimationActive(active = active)
    val clockMs = if (animateNow) rememberAmbientElapsedMsState(smoothMotion = false, active = true) else null
    val rPx = D.radius(cornerRadius)
    val agslHandle = remember { createSolAgslHandle(SolAgslSupport.LIQUID_SHEEN_AGSL) }

    drawWithContent {
        drawContent()
        val cr = CornerRadius(rPx.toPx(), rPx.toPx())
        if (reducedMotion || clockMs == null) {
            drawRoundRect(
                color = resolved.copy(alpha = 0.16f),
                cornerRadius = cr,
                style = Stroke(width = 1.dp.toPx()),
            )
            return@drawWithContent
        }
        val tSec = (clockMs.value % 60_000L) / 1_000f
        val agslBrush = agslHandle?.sheenBrush(
            width = this.size.width,
            height = this.size.height,
            timeSec = tSec,
            tint = resolved.toArgb(),
        )
        if (agslBrush != null) {
            drawRoundRect(brush = agslBrush, cornerRadius = cr)
        } else {
            val phase = AmbientAnimationClock.phaseOf(clockMs.value, 3_200)
            val sweepX = this.size.width * (phase * 1.6f - 0.3f)
            drawRoundRect(
                brush = Brush.linearGradient(
                    colors = listOf(Color.Transparent, resolved.copy(alpha = 0.20f), Color.Transparent),
                    start = Offset(sweepX - this.size.width * 0.25f, 0f),
                    end = Offset(sweepX + this.size.width * 0.25f, this.size.height),
                ),
                cornerRadius = cr,
            )
        }
    }
}

/** 有机粘连胶囊指示条（对标 Libraries.dev `Gooey` / Rare UI `Gooey Nav`）。 */
@Composable
fun SolGooeyIndicator(
    count: Int,
    selectedFraction: Float,
    modifier: Modifier = Modifier,
    color: Color = G.accent,
) {
    val safeCount = count.coerceAtLeast(1)
    val clamped = selectedFraction.coerceIn(0f, (safeCount - 1).toFloat())
    val g = G
    val reducedMotion = LocalReducedMotion.current

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(22.dp),
    ) {
        val spacing = if (safeCount == 1) 0f else (this.size.width - 28.dp.toPx()) / (safeCount - 1)
        val startX = if (safeCount == 1) this.size.width / 2f else 14.dp.toPx()
        val cy = this.size.height / 2f
        val dotR = 3.5.dp.toPx()

        for (i in 0 until safeCount) {
            drawCircle(
                color = g.borderStrong.copy(alpha = 0.55f),
                radius = dotR,
                center = Offset(startX + i * spacing, cy),
            )
        }

        val activeX = startX + clamped * spacing
        val nearestIdx = clamped.roundToInt().coerceIn(0, safeCount - 1)
        val bridge = if (reducedMotion) 0f else computeSolGooeyBridgeFactor(abs(clamped - nearestIdx) * 2f)
        val anchorX = startX + nearestIdx * spacing
        if (bridge > 0.05f && abs(activeX - anchorX) > 1f) {
            val midX = (activeX + anchorX) / 2f
            val neck = dotR * (0.45f + 0.55f * bridge)
            val path = Path().apply {
                moveTo(anchorX, cy - dotR)
                quadraticTo(midX, cy - neck, activeX, cy - dotR * 1.4f)
                lineTo(activeX, cy + dotR * 1.4f)
                quadraticTo(midX, cy + neck, anchorX, cy + dotR)
                close()
            }
            drawPath(path = path, color = color.copy(alpha = 0.72f))
        }
        drawCircle(color = color, radius = dotR * 1.45f, center = Offset(activeX, cy))
    }
}
