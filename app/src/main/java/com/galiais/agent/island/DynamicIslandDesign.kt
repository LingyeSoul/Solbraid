package com.galiais.agent.island

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** 灵动岛几何布局参数（纯函数计算，可完整单测，确保收起胶囊纤薄贴合挖孔且展开卡片比例克制）。 */
internal data class IslandLayoutMetrics(
    val collapsedHeightDp: Float,
    val topOffsetDp: Float,
    val splitAroundCutout: Boolean,
    val cutoutGapDp: Float,
    val expandedWidthDp: Float,
)

/** 灵动岛分阶段精致暗黑材质配色表（Obsidian 曜石黑 + 柔光语义色 + 高对比胶囊按钮）。 */
internal data class IslandVisualPalette(
    val accentColor: Int,
    val softAccentText: Int,
    val primaryBtnText: Int,
    val rimStrokeColor: Int,
    val emblemFillColor: Int,
    val emblemStrokeColor: Int,
)

internal object DynamicIslandDesign {

    const val SURFACE_COLLAPSED: Int = 0xFF050608.toInt()
    const val SURFACE_EXPANDED: Int = 0xFA0A0C10.toInt()
    const val GLASS_BTN_FILL: Int = 0x18FFFFFF
    const val GLASS_BTN_STROKE: Int = 0x26FFFFFF
    const val DANGER_BTN_FILL: Int = 0x26EF4444
    const val DANGER_BTN_STROKE: Int = 0x48EF4444
    const val DANGER_BTN_TEXT: Int = 0xFFFCA5A5.toInt()
    const val TEXT_PRIMARY: Int = 0xFFF8FAFC.toInt()
    const val TEXT_SECONDARY: Int = 0xFFA2ACC0.toInt()
    const val TEXT_MUTED: Int = 0xFF8B93A7.toInt()
    const val HANDLE_COLOR: Int = 0x2EFFFFFF
    const val CLOSE_BG_COLOR: Int = 0x16FFFFFF

    const val SLIM_BASE_HEIGHT_DP: Float = 25f
    const val SLIM_MAX_HEIGHT_DP: Float = 29f

    fun paletteFor(phase: IslandPhase): IslandVisualPalette = when (phase) {
        IslandPhase.APPROVAL, IslandPhase.QUESTION -> IslandVisualPalette(
            accentColor = 0xFFF59E0B.toInt(),
            softAccentText = 0xFFFCD34D.toInt(),
            primaryBtnText = 0xFF090B10.toInt(),
            rimStrokeColor = 0x62F59E0B,
            emblemFillColor = 0x26F59E0B,
            emblemStrokeColor = 0x5CEAB308,
        )
        IslandPhase.COMPLETED -> IslandVisualPalette(
            accentColor = 0xFF10B981.toInt(),
            softAccentText = 0xFF6EE7B7.toInt(),
            primaryBtnText = 0xFF06130E.toInt(),
            rimStrokeColor = 0x4210B981,
            emblemFillColor = 0x2210B981,
            emblemStrokeColor = 0x5210B981,
        )
        IslandPhase.FAILED -> IslandVisualPalette(
            accentColor = 0xFFEF4444.toInt(),
            softAccentText = 0xFFFCA5A5.toInt(),
            primaryBtnText = Color.WHITE,
            rimStrokeColor = 0x55EF4444,
            emblemFillColor = 0x26EF4444,
            emblemStrokeColor = 0x5CEf4444,
        )
        else -> IslandVisualPalette(
            accentColor = 0xFF3B82F6.toInt(),
            softAccentText = 0xFF93C5FD.toInt(),
            primaryBtnText = Color.WHITE,
            rimStrokeColor = 0x24FFFFFF,
            emblemFillColor = 0x223B82F6,
            emblemStrokeColor = 0x4C3B82F6,
        )
    }

    /**
     * 计算收起态纤薄胶囊与展开态卡片的精确几何尺寸：
     * - 当检测到居中前置挖孔时，胶囊自动贴合挖孔高度（24..29dp）并在左右两翼对称展开；
     * - `userOffsetYDp == 0` 时自动与挖孔垂直居中对齐；手动配置 `> 0` 时尊重用户微调。
     */
    fun computeLayoutMetrics(
        screenWidthDp: Float,
        cutoutWidthDp: Float,
        cutoutHeightDp: Float,
        cutoutTopDp: Float,
        cutoutCentered: Boolean,
        userOffsetYDp: Int,
    ): IslandLayoutMetrics {
        val hasCenteredPunchHole = cutoutCentered &&
            cutoutWidthDp in 10f..44f &&
            cutoutHeightDp in 10f..36f

        val collapsedHeight = if (hasCenteredPunchHole) {
            (cutoutHeightDp + 3f).coerceIn(24f, SLIM_MAX_HEIGHT_DP)
        } else {
            SLIM_BASE_HEIGHT_DP
        }

        val cutoutGap = if (hasCenteredPunchHole) {
            (cutoutWidthDp + 6f).coerceIn(18f, 46f)
        } else {
            0f
        }

        val autoTop = if (hasCenteredPunchHole && cutoutTopDp > 0f) {
            (cutoutTopDp + (cutoutHeightDp - collapsedHeight) / 2f).coerceAtLeast(2f)
        } else if (hasCenteredPunchHole) {
            4f
        } else {
            6f
        }

        val topOffset = if (userOffsetYDp <= 0) autoTop else userOffsetYDp.toFloat().coerceIn(0f, 96f)
        val expandedWidth = minOf(316f, (screenWidthDp - 24f).coerceAtLeast(1f))
        return IslandLayoutMetrics(
            collapsedHeightDp = collapsedHeight,
            topOffsetDp = topOffset,
            splitAroundCutout = hasCenteredPunchHole,
            cutoutGapDp = cutoutGap,
            expandedWidthDp = expandedWidth,
        )
    }

    fun formatCompactClock(elapsedSec: Long): String {
        val safe = elapsedSec.coerceAtLeast(0L)
        val min = safe / 60L
        val sec = safe % 60L
        return if (min < 10L) String.format("%d:%02d", min, sec) else String.format("%02d:%02d", min, sec)
    }

    fun isCutoutHorizontallyCentered(cutoutLeftPx: Int, cutoutRightPx: Int, screenWidthPx: Int, tolerancePx: Float): Boolean {
        if (screenWidthPx <= 0 || cutoutRightPx <= cutoutLeftPx) return false
        val cutoutCenter = (cutoutLeftPx + cutoutRightPx) / 2f
        val screenCenter = screenWidthPx / 2f
        return abs(cutoutCenter - screenCenter) <= tolerancePx
    }
}

/**
 * 灵动岛微光态矢量指示器（纯 Canvas 绘制，零位图、零重分配）：
 * - 进行中（带进度）：细弧精确环绕核心微光点；
 * - 进行中（不定进度）：轻盈 240° 轨道弧线顺滑旋转；
 * - 审批 / 提问：暖琥珀双环呼吸信标；
 * - 完成 / 异常：清晰极简对勾或叉号。
 */
internal class IslandGlyphView(context: Context) : View(context) {

    private var phase: IslandPhase = IslandPhase.IDLE
    private var accentColor: Int = DynamicIslandDesign.paletteFor(IslandPhase.THINKING).accentColor
    private var progressPercent: Int? = null
    private var animFraction: Float = 0f
    private var desiredAnimating: Boolean = false
    private var animRunning: Boolean = false
    private var animStartMs: Long = 0L
    private var nextFrameDeadlineMs: Long = 0L

    private val tickRunnable = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            if (!animRunning || !desiredAnimating || !canAnimateNow()) {
                animRunning = false
                return
            }
            if (now + 4L < nextFrameDeadlineMs) {
                postOnAnimationDelayed(this, (nextFrameDeadlineMs - now).coerceAtLeast(1L))
                return
            }
            val elapsed = (now - animStartMs).coerceAtLeast(0L)
            animFraction = (elapsed % GLYPH_PERIOD_MS).toFloat() / GLYPH_PERIOD_MS.toFloat()
            nextFrameDeadlineMs = now + ISLAND_ANIM_FRAME_MS
            invalidate()
            postOnAnimationDelayed(this, ISLAND_ANIM_FRAME_MS)
        }
    }

    private val rect = RectF()
    private val checkPath = Path()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    fun bind(nextPhase: IslandPhase, nextAccent: Int, nextProgress: Int?, animate: Boolean) {
        val changed = phase != nextPhase || accentColor != nextAccent || progressPercent != nextProgress
        phase = nextPhase
        accentColor = nextAccent
        progressPercent = nextProgress?.coerceIn(0, 100)
        // APPROVAL / QUESTION 为可能长停留等待态，采用静态清晰信标（0 FPS）；无确定进度运行态在可见亮屏时持续 ≤25 FPS 平滑旋转。
        val shouldSpin = animate &&
            nextPhase in setOf(IslandPhase.THINKING, IslandPhase.TOOL_RUNNING, IslandPhase.RESPONDING) &&
            progressPercent == null
        setAnimating(shouldSpin)
        if (changed) invalidate()
    }

    fun setAnimating(running: Boolean) {
        if (running == desiredAnimating && (running == animRunning || !canAnimateNow())) return
        desiredAnimating = running
        syncAnimator()
    }

    private fun canAnimateNow(): Boolean =
        isAttachedToWindow && visibility == VISIBLE && isShown && windowVisibility == VISIBLE

    private fun syncAnimator() {
        val now = SystemClock.uptimeMillis()
        val shouldRun = desiredAnimating && canAnimateNow()
        if (!shouldRun) {
            if (animRunning) {
                animRunning = false
                removeCallbacks(tickRunnable)
                invalidate()
            }
            return
        }
        if (animRunning) return
        animRunning = true
        animStartMs = now
        nextFrameDeadlineMs = now + ISLAND_ANIM_FRAME_MS
        removeCallbacks(tickRunnable)
        postOnAnimationDelayed(tickRunnable, ISLAND_ANIM_FRAME_MS)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimator()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncAnimator()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncAnimator()
    }

    override fun onDetachedFromWindow() {
        animRunning = false
        removeCallbacks(tickRunnable)
        super.onDetachedFromWindow()
    }

    private companion object {
        const val GLYPH_PERIOD_MS = 1650L
        const val ISLAND_ANIM_FRAME_MS = 40L // 严格 ≤25 FPS 节拍（含绝对 deadline 校验），可见持续运行、离屏/息屏自动 0 FPS
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val size = minOf(w, h)
        if (size <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val stroke = (size * 0.115f).coerceIn(dp(1.3f), dp(2.1f))
        val radius = (size - stroke) / 2f - dp(0.6f)
        rect.set(cx - radius, cy - radius, cx + radius, cy + radius)

        when (phase) {
            IslandPhase.COMPLETED -> {
                trackPaint.strokeWidth = stroke
                trackPaint.color = (0x34 shl 24) or (accentColor and 0x00FFFFFF)
                canvas.drawCircle(cx, cy, radius, trackPaint)
                arcPaint.strokeWidth = stroke
                arcPaint.color = accentColor
                canvas.drawCircle(cx, cy, radius, arcPaint)
                markPaint.strokeWidth = stroke
                markPaint.color = accentColor
                checkPath.reset()
                checkPath.moveTo(cx - radius * 0.42f, cy + radius * 0.04f)
                checkPath.lineTo(cx - radius * 0.10f, cy + radius * 0.36f)
                checkPath.lineTo(cx + radius * 0.46f, cy - radius * 0.30f)
                canvas.drawPath(checkPath, markPaint)
            }
            IslandPhase.FAILED -> {
                arcPaint.strokeWidth = stroke
                arcPaint.color = accentColor
                canvas.drawCircle(cx, cy, radius, arcPaint)
                markPaint.strokeWidth = stroke
                markPaint.color = accentColor
                val d = radius * 0.34f
                canvas.drawLine(cx - d, cy - d, cx + d, cy + d, markPaint)
                canvas.drawLine(cx + d, cy - d, cx - d, cy + d, markPaint)
            }
            IslandPhase.APPROVAL, IslandPhase.QUESTION -> {
                // 审批/提问为可能长停留等待态：采用静态暖琥珀双环信标（0 FPS 零持续重绘）
                arcPaint.strokeWidth = stroke
                arcPaint.color = (0xAA shl 24) or (accentColor and 0x00FFFFFF)
                canvas.drawCircle(cx, cy, radius, arcPaint)
                corePaint.color = accentColor
                canvas.drawCircle(cx, cy, radius * 0.48f, corePaint)
            }
            else -> {
                trackPaint.strokeWidth = stroke
                trackPaint.color = 0x26FFFFFF
                canvas.drawCircle(cx, cy, radius, trackPaint)

                arcPaint.strokeWidth = stroke
                arcPaint.color = accentColor
                val pct = progressPercent
                if (pct != null) {
                    val sweep = (pct.coerceIn(4, 100) / 100f) * 360f
                    canvas.drawArc(rect, -90f, sweep, false, arcPaint)
                    corePaint.color = (0xCC shl 24) or (accentColor and 0x00FFFFFF)
                    canvas.drawCircle(cx, cy, radius * 0.28f, corePaint)
                } else {
                    val startAngle = -90f + animFraction * 360f
                    canvas.drawArc(rect, startAngle, 215f, false, arcPaint)
                    val pulse = 0.5f + 0.5f * sin(animFraction * 2.0 * PI).toFloat()
                    val dotAlpha = (0x99 + (pulse * 0x55).toInt()).coerceIn(0x88, 0xFF)
                    corePaint.color = (dotAlpha shl 24) or (accentColor and 0x00FFFFFF)
                    canvas.drawCircle(cx, cy, radius * 0.28f, corePaint)
                }
            }
        }
    }
}

/** 展开卡片内 3dp 极细圆角进度条（替代原生厚重 ProgressBar，支持确定进度与柔和扫光不定态）。 */
internal class IslandProgressTrackView(context: Context) : View(context) {

    private var accentColor: Int = 0xFF3B82F6.toInt()
    private var progressPercent: Int? = null
    private var animFraction: Float = 0f
    private var desiredAnimating: Boolean = false
    private var animRunning: Boolean = false
    private var animStartMs: Long = 0L
    private var nextFrameDeadlineMs: Long = 0L

    private val tickRunnable = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            if (!animRunning || !desiredAnimating || !canAnimateNow()) {
                animRunning = false
                return
            }
            if (now + 4L < nextFrameDeadlineMs) {
                postOnAnimationDelayed(this, (nextFrameDeadlineMs - now).coerceAtLeast(1L))
                return
            }
            val elapsed = (now - animStartMs).coerceAtLeast(0L)
            animFraction = (elapsed % TRACK_PERIOD_MS).toFloat() / TRACK_PERIOD_MS.toFloat()
            nextFrameDeadlineMs = now + ISLAND_ANIM_FRAME_MS
            invalidate()
            postOnAnimationDelayed(this, ISLAND_ANIM_FRAME_MS)
        }
    }

    private val trackRect = RectF()
    private val fillRect = RectF()
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x1AFFFFFF
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    fun bind(nextAccent: Int, nextProgress: Int?, animate: Boolean) {
        accentColor = nextAccent
        progressPercent = nextProgress?.coerceIn(0, 100)
        setAnimating(animate && progressPercent == null)
        invalidate()
    }

    fun setAnimating(running: Boolean) {
        if (running == desiredAnimating && (running == animRunning || !canAnimateNow())) return
        desiredAnimating = running
        syncAnimator()
    }

    private fun canAnimateNow(): Boolean =
        isAttachedToWindow && visibility == VISIBLE && isShown && windowVisibility == VISIBLE

    private fun syncAnimator() {
        val now = SystemClock.uptimeMillis()
        val shouldRun = desiredAnimating && canAnimateNow()
        if (!shouldRun) {
            if (animRunning) {
                animRunning = false
                removeCallbacks(tickRunnable)
                invalidate()
            }
            return
        }
        if (animRunning) return
        animRunning = true
        animStartMs = now
        nextFrameDeadlineMs = now + ISLAND_ANIM_FRAME_MS
        removeCallbacks(tickRunnable)
        postOnAnimationDelayed(tickRunnable, ISLAND_ANIM_FRAME_MS)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimator()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncAnimator()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncAnimator()
    }

    override fun onDetachedFromWindow() {
        animRunning = false
        removeCallbacks(tickRunnable)
        super.onDetachedFromWindow()
    }

    private companion object {
        const val TRACK_PERIOD_MS = 1450L
        const val ISLAND_ANIM_FRAME_MS = 40L
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f
        trackRect.set(0f, 0f, w, h)
        canvas.drawRoundRect(trackRect, r, r, trackPaint)

        fillPaint.color = accentColor
        val pct = progressPercent
        if (pct != null) {
            val fillW = (w * (pct.coerceIn(3, 100) / 100f)).coerceAtLeast(h)
            fillRect.set(0f, 0f, fillW, h)
            canvas.drawRoundRect(fillRect, r, r, fillPaint)
        } else {
            val segW = w * 0.34f
            val travel = w + segW
            val left = (animFraction * travel - segW).coerceIn(0f, w)
            val right = (animFraction * travel).coerceIn(0f, w)
            if (right > left + 1f) {
                fillRect.set(left, 0f, right, h)
                canvas.drawRoundRect(fillRect, r, r, fillPaint)
            }
        }
    }
}
