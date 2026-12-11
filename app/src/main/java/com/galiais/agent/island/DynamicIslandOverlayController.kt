package com.galiais.agent.island

import android.app.Application
import android.content.BroadcastReceiver
import android.content.res.Configuration
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.util.Log
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * 重构版极简纤薄悬浮灵动岛（Obsidian 曜石黑 + 挖孔自适应双翼 + 玻璃微光交互卡片）：
 * - 收起态固定 24–29dp 纤薄高度，居中挖孔机型自动贴合并左右双翼对称包裹摄像头（左翼微光轨道指示器 + 右翼精简态与等宽计时）；
 * - 点击经弹性过渡展开为精致 316dp 曜石黑圆角卡片（微光徽标、层级排版、3dp 极细进度条、磨砂玻璃操作胶囊与底部手势条）；
 * - 支持息屏自动暂停所有动画与计时器、点击外部/上滑快速收起或隐藏、以及 10 秒无操作自动折叠。
 */
internal class DynamicIslandOverlayController(
    private val app: Application,
    private val onOpenConversation: (DynamicIslandState) -> Unit,
    private val onApprove: (IslandApprovalAction) -> Unit,
    private val onDeny: (IslandApprovalAction) -> Unit,
    private val onInterrupt: (DynamicIslandState) -> Unit,
    private val onDismiss: () -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    private inner class MountedOverlay(
        val windowManager: WindowManager,
        val rootFrame: FrameLayout,
        val cardLayout: LinearLayout,
        val layoutParams: WindowManager.LayoutParams,
        val pillRow: LinearLayout,
        val pillGlyph: IslandGlyphView,
        val pillChip: TextView,
        val pillMeta: TextView,
        val expandedBox: LinearLayout,
        val expEmblemBox: FrameLayout,
        val expGlyph: IslandGlyphView,
        val expEngine: TextView,
        val expTimer: TextView,
        val expTitle: TextView,
        val expSubtitle: TextView,
        val expProgress: IslandProgressTrackView,
        val expPrimaryBtn: TextView,
        val expSecondaryBtn: TextView,
        val expTertiaryBtn: TextView,
    ) {
        var layoutPill: () -> Unit = {}
        val refreshLayout = Runnable {
            if (mounted === this@MountedOverlay) refreshMetricsAndOffset()
        }
        val timerTickRunnable = object : Runnable {
            override fun run() {
                if (mounted !== this@MountedOverlay || !currentState.isActive || !isDisplayInteractive()) return
                updateClockText()
                if (currentState.isOngoing && currentState.startedAtMs > 0L) {
                    mainHandler.postDelayed(this, 1000L)
                }
            }
        }

        val autoCollapseRunnable = Runnable {
            if (expanded && currentState.phase != IslandPhase.APPROVAL) {
                setExpanded(false)
            }
        }

        fun pauseAnimations() {
            mainHandler.removeCallbacks(timerTickRunnable)
            pillGlyph.setAnimating(false)
            expGlyph.setAnimating(false)
            expProgress.setAnimating(false)
        }
    }

    private var targetDisplayId = Display.DEFAULT_DISPLAY
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == targetDisplayId) mounted?.let { scheduleLayout(it.rootFrame) }
        }
        override fun onDisplayRemoved(displayId: Int) {
            if (displayId != targetDisplayId || mounted == null) return
            hideNow()
            targetDisplayId = Display.DEFAULT_DISPLAY
            ensureScreenReceiverRegistered()
            if (isDisplayInteractive()) applyVisibleStateNow(currentState, currentOffsetYDp)
            else pendingRebindOnScreenOn = true
        }
    }

    private fun scheduleLayout(root: View) {
        val overlay = mounted ?: return
        if (root !== overlay.rootFrame) return
        mainHandler.removeCallbacks(overlay.refreshLayout)
        mainHandler.post(overlay.refreshLayout)
    }

    private var mounted: MountedOverlay? = null
    private var metrics: IslandLayoutMetrics = IslandLayoutMetrics(
        collapsedHeightDp = DynamicIslandDesign.SLIM_BASE_HEIGHT_DP,
        topOffsetDp = 6f,
        splitAroundCutout = false,
        cutoutGapDp = 0f,
        expandedWidthDp = 312f,
    )

    private var currentState: DynamicIslandState = DynamicIslandState()
    private var currentOffsetYDp: Int = 0
    private var appliedOffsetYDp: Int = -1
    private var expanded: Boolean = false
    private var lastUrgentSignature: String? = null
    private var pendingRebindOnScreenOn: Boolean = false
    private var screenReceiverRegistered: Boolean = false

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> mainHandler.post {
                    mounted?.pauseAnimations()
                }
                Intent.ACTION_SCREEN_ON -> mainHandler.post {
                    if (!currentState.isActive) return@post
                    if (pendingRebindOnScreenOn || mounted != null) {
                        pendingRebindOnScreenOn = false
                        applyVisibleStateNow(currentState, currentOffsetYDp)
                    }
                }
            }
        }
    }

    private fun ensureScreenReceiverRegistered() {
        if (screenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(screenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                app.registerReceiver(screenStateReceiver, filter)
            }
            screenReceiverRegistered = true
        }
    }

    private fun unregisterScreenReceiver() {
        if (!screenReceiverRegistered) return
        screenReceiverRegistered = false
        runCatching { app.unregisterReceiver(screenStateReceiver) }
    }

    private fun isDisplayInteractive(): Boolean =
        runCatching { app.getSystemService(PowerManager::class.java)?.isInteractive != false }.getOrDefault(true)

    fun update(state: DynamicIslandState, offsetYDp: Int, displayId: Int = Display.DEFAULT_DISPLAY) {
        mainHandler.post {
            if (!state.isActive || !runCatching { Settings.canDrawOverlays(app) }.getOrDefault(false)) {
                hideNow()
                return@post
            }
            val displays = app.getSystemService(DisplayManager::class.java)
            val nextDisplay = if (displays?.getDisplay(displayId) != null) displayId else Display.DEFAULT_DISPLAY
            if (nextDisplay != targetDisplayId) {
                hideNow()
                targetDisplayId = nextDisplay
            }
            currentState = state
            currentOffsetYDp = offsetYDp.coerceIn(0, 96)
            ensureScreenReceiverRegistered()
            if (!isDisplayInteractive()) {
                pendingRebindOnScreenOn = true
                mounted?.pauseAnimations()
                return@post
            }
            pendingRebindOnScreenOn = false
            applyVisibleStateNow(state, currentOffsetYDp)
        }
    }

    private fun applyVisibleStateNow(state: DynamicIslandState, offsetYDp: Int) {
        if (!state.isActive || !runCatching { Settings.canDrawOverlays(app) }.getOrDefault(false)) {
            hideNow()
            return
        }
        currentState = state
        currentOffsetYDp = offsetYDp.coerceIn(0, 96)
        if (!ensureMounted()) return
        if (appliedOffsetYDp != currentOffsetYDp) {
            appliedOffsetYDp = currentOffsetYDp
            refreshMetricsAndOffset()
        }
        val urgentSig = if (state.phase == IslandPhase.APPROVAL || state.phase == IslandPhase.QUESTION) {
            "${state.phase}:${state.approvalAction?.requestId ?: state.title}:${state.pendingRequestCount}"
        } else null
        if (urgentSig != null && urgentSig != lastUrgentSignature) {
            lastUrgentSignature = urgentSig
            setExpanded(true)
        } else if (urgentSig == null && lastUrgentSignature != null) {
            lastUrgentSignature = null
            setExpanded(false)
        }
        bindViews()
        restartTimerTick()
    }

    fun hide() {
        mainHandler.post { hideNow() }
    }

    private fun hideNow() {
        unregisterScreenReceiver()
        pendingRebindOnScreenOn = false
        appliedOffsetYDp = -1
        expanded = false
        lastUrgentSignature = null
        val overlay = mounted ?: return
        try {
            runCatching { app.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(displayListener) }
            mainHandler.removeCallbacks(overlay.refreshLayout)
            overlay.pauseAnimations()
            mainHandler.removeCallbacks(overlay.autoCollapseRunnable)
            overlay.windowManager.removeViewImmediate(overlay.rootFrame)
        } catch (e: RuntimeException) {
            Log.w("DynamicIslandOverlay", "Failed to remove overlay window", e)
        } finally {
            mounted = null
        }
    }

    private fun overlayWindowContext(): Context? {
        val display = app.getSystemService(DisplayManager::class.java)?.getDisplay(targetDisplayId) ?: return null
        return runCatching {
            val context = app.createDisplayContext(display)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                context.createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
            } else context
        }.getOrNull()
    }

    private fun dp(ctx: Context, value: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, ctx.resources.displayMetrics).toInt()

    private fun dpF(ctx: Context, value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, ctx.resources.displayMetrics)

    private fun measureDeviceMetrics(ctx: Context, wm: WindowManager): IslandLayoutMetrics {
        val dm = ctx.resources.displayMetrics
        val density = dm.density.coerceAtLeast(1f)
        val windowMetrics = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) runCatching { wm.currentWindowMetrics }.getOrNull() else null
        val screenWPx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) windowMetrics?.bounds?.width() ?: dm.widthPixels else dm.widthPixels
        val screenWDp = screenWPx / density

        var cutoutWDp = 0f
        var cutoutHDp = 0f
        var cutoutTopDp = 0f
        var cutoutCentered = false

        runCatching {
            @Suppress("DEPRECATION")
            val topRect = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> windowMetrics?.windowInsets?.displayCutout?.boundingRectTop
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> wm.defaultDisplay.cutout?.boundingRectTop
                else -> mounted?.rootFrame?.let { root ->
                    val origin = IntArray(2)
                    root.getLocationOnScreen(origin)
                    root.rootWindowInsets?.displayCutout?.boundingRects?.map { rect ->
                        android.graphics.Rect(rect).apply { offset(origin[0], origin[1]) }
                    }?.firstOrNull { it.top in 0..dp(ctx, 40f) }
                }
            }
            if (topRect != null && !topRect.isEmpty) {
                cutoutWDp = topRect.width() / density
                cutoutHDp = topRect.height() / density
                cutoutTopDp = topRect.top / density
                cutoutCentered = DynamicIslandDesign.isCutoutHorizontallyCentered(
                    cutoutLeftPx = topRect.left,
                    cutoutRightPx = topRect.right,
                    screenWidthPx = screenWPx,
                    tolerancePx = dpF(ctx, 14f),
                )
            }
        }
        return DynamicIslandDesign.computeLayoutMetrics(
            screenWidthDp = screenWDp,
            cutoutWidthDp = cutoutWDp,
            cutoutHeightDp = cutoutHDp,
            cutoutTopDp = cutoutTopDp,
            cutoutCentered = cutoutCentered,
            userOffsetYDp = currentOffsetYDp,
        )
    }

    private fun ensureMounted(): Boolean {
        if (mounted != null) return true
        val ctx = overlayWindowContext() ?: return false
        val wm = ctx.getSystemService(WindowManager::class.java) ?: return false
        metrics = measureDeviceMetrics(ctx, wm)

        val root = object : FrameLayout(ctx) {
            override fun onConfigurationChanged(newConfig: Configuration) {
                super.onConfigurationChanged(newConfig)
                scheduleLayout(this)
            }

            override fun onApplyWindowInsets(insets: android.view.WindowInsets): android.view.WindowInsets {
                scheduleLayout(this)
                return super.onApplyWindowInsets(insets)
            }

            override fun onTouchEvent(event: MotionEvent?): Boolean {
                if (event?.action == MotionEvent.ACTION_OUTSIDE && expanded) {
                    setExpanded(false)
                    return true
                }
                return super.onTouchEvent(event)
            }
        }
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            elevation = dpF(ctx, 14f)
            clipToPadding = false
            clipChildren = true
        }

        // ── 1. 收起态纤薄胶囊（24..29dp，居中挖孔自动左右等宽双翼对称，确保挖孔严格居中零遮挡） ──
        var downY = 0f
        var moved = false
        val pill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { downY = ev.rawY; moved = false; true }
                    MotionEvent.ACTION_MOVE -> {
                        if (abs(ev.rawY - downY) > dp(ctx, 7f)) moved = true
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (moved && downY - ev.rawY > dp(ctx, 20f)) {
                            onDismiss()
                        } else if (!moved) {
                            setExpanded(true)
                        }
                        true
                    }
                    else -> false
                }
            }
        }
        val glyphSizePx = dp(ctx, 14f)
        val pGlyph = IslandGlyphView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(glyphSizePx, glyphSizePx)
        }
        val pGap = View(ctx)
        val pChip = TextView(ctx).apply {
            setTextColor(DynamicIslandDesign.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val pMeta = TextView(ctx).apply {
            setTextColor(DynamicIslandDesign.TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            includeFontPadding = false
            maxLines = 1
            isSingleLine = true
        }
        fun layoutPill() {
            pill.removeAllViews()
            (pGlyph.parent as? ViewGroup)?.removeView(pGlyph)
            (pChip.parent as? ViewGroup)?.removeView(pChip)
            (pMeta.parent as? ViewGroup)?.removeView(pMeta)
            pill.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(ctx, metrics.collapsedHeightDp))
            val split = metrics.splitAroundCutout
            pill.setPadding(if (split) 0 else dp(ctx, 9f), 0, if (split) 0 else dp(ctx, 10f), 0)
            pGap.visibility = if (split) View.VISIBLE else View.GONE
            pGap.layoutParams = LinearLayout.LayoutParams(dp(ctx, metrics.cutoutGapDp), 1)
            pChip.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            if (split) {
                // 左右翼等宽 64dp 并锁定 DIP 字号，既确保中段 pGap 数学上绝对居中覆盖前置摄像头挖孔，
                // 又避免系统字体放大或 20:41 / 120:41 等 5~6 位等宽计时在左翼被裁切。
                val wingWidthPx = dp(ctx, 64f)
                val leftWing = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setPadding(dp(ctx, 6f), 0, dp(ctx, 2f), 0)
                    layoutParams = LinearLayout.LayoutParams(wingWidthPx, ViewGroup.LayoutParams.MATCH_PARENT)
                }
                pMeta.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(ctx, 3.5f) }
                leftWing.addView(pGlyph)
                leftWing.addView(pMeta)

                val rightWing = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                    setPadding(dp(ctx, 2f), 0, dp(ctx, 7f), 0)
                    layoutParams = LinearLayout.LayoutParams(wingWidthPx, ViewGroup.LayoutParams.MATCH_PARENT)
                }
                pChip.gravity = Gravity.END
                rightWing.addView(pChip)

                pill.addView(leftWing)
                pill.addView(pGap)
                pill.addView(rightWing)
            } else {
                pChip.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(ctx, 5.5f)
                }
                pMeta.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(ctx, 5f)
                }
                pill.addView(pGlyph)
                pill.addView(pChip)
                pill.addView(pMeta)
            }
        }
        layoutPill()

        // ── 2. 展开态曜石黑微光交互卡片 ──
        val expandedWidthPx = dp(ctx, metrics.expandedWidthDp)
        var expDownY = 0f
        var expSwipedUp = false
        val exp = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(ctx, 14f), dp(ctx, 12f), dp(ctx, 14f), dp(ctx, 9f))
            layoutParams = LinearLayout.LayoutParams(expandedWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { expDownY = ev.rawY; expSwipedUp = false; false }
                    MotionEvent.ACTION_MOVE -> {
                        if (expDownY - ev.rawY > dp(ctx, 26f)) expSwipedUp = true
                        false
                    }
                    MotionEvent.ACTION_UP -> {
                        if (expSwipedUp) {
                            setExpanded(false)
                            true
                        } else false
                    }
                    else -> false
                }
            }
        }

        // 顶部身份行：微光徽标容器 + 引擎状态/标题双行 + 圆形收起钮
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val emblemBox = FrameLayout(ctx).apply {
            val s = dp(ctx, 30f)
            layoutParams = LinearLayout.LayoutParams(s, s).apply { marginEnd = dp(ctx, 10f) }
        }
        val eGlyph = IslandGlyphView(ctx).apply {
            val g = dp(ctx, 17f)
            layoutParams = FrameLayout.LayoutParams(g, g, Gravity.CENTER)
        }
        emblemBox.addView(eGlyph)

        val titleCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val metaRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val eEngine = TextView(ctx).apply {
            setTextColor(DynamicIslandDesign.paletteFor(IslandPhase.THINKING).softAccentText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val eTimer = TextView(ctx).apply {
            setTextColor(DynamicIslandDesign.TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            includeFontPadding = false
            setPadding(dp(ctx, 6f), 0, dp(ctx, 6f), 0)
        }
        metaRow.addView(eEngine)
        metaRow.addView(eTimer)

        val eTitle = TextView(ctx).apply {
            setTextColor(DynamicIslandDesign.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(ctx, 2f), dp(ctx, 4f), 0)
        }
        titleCol.addView(metaRow)
        titleCol.addView(eTitle)

        val eCollapse = TextView(ctx).apply {
            text = "×"
            setTextColor(DynamicIslandDesign.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            includeFontPadding = false
            val btnSize = dp(ctx, 26f)
            layoutParams = LinearLayout.LayoutParams(btnSize, btnSize)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(DynamicIslandDesign.CLOSE_BG_COLOR)
            }
            contentDescription = "收起灵动岛"
            setOnClickListener { setExpanded(false) }
        }
        header.addView(emblemBox)
        header.addView(titleCol)
        header.addView(eCollapse)

        val eSub = TextView(ctx).apply {
            setTextColor(DynamicIslandDesign.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setLineSpacing(dpF(ctx, 2f), 1f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(ctx, 7f)
            }
        }
        val eProg = IslandProgressTrackView(ctx).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 3f)).apply {
                topMargin = dp(ctx, 9f)
            }
        }
        val eActions = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(ctx, 10f)
            }
        }
        val primary = makeActionPill(ctx, primary = true)
        val secondary = makeActionPill(ctx, primary = false)
        val tertiary = makeActionPill(ctx, primary = false)
        eActions.addView(primary)
        eActions.addView(secondary)
        eActions.addView(tertiary)

        val grabHandle = View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 26f), dp(ctx, 2.5f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(ctx, 8f)
            }
            background = GradientDrawable().apply {
                setColor(DynamicIslandDesign.HANDLE_COLOR)
                cornerRadius = dpF(ctx, 99f)
            }
        }

        exp.addView(header)
        exp.addView(eSub)
        exp.addView(eProg)
        exp.addView(eActions)
        exp.addView(grabHandle)

        card.addView(pill)
        card.addView(exp)
        root.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = dp(ctx, metrics.topOffsetDp)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        return runCatching {
            wm.addView(root, lp)
            mounted = MountedOverlay(
                windowManager = wm,
                rootFrame = root,
                cardLayout = card,
                layoutParams = lp,
                pillRow = pill,
                pillGlyph = pGlyph,
                pillChip = pChip,
                pillMeta = pMeta,
                expandedBox = exp,
                expEmblemBox = emblemBox,
                expGlyph = eGlyph,
                expEngine = eEngine,
                expTimer = eTimer,
                expTitle = eTitle,
                expSubtitle = eSub,
                expProgress = eProg,
                expPrimaryBtn = primary,
                expSecondaryBtn = secondary,
                expTertiaryBtn = tertiary,
            )
            mounted?.layoutPill = ::layoutPill
            runCatching { app.getSystemService(DisplayManager::class.java)?.registerDisplayListener(displayListener, mainHandler) }
            scheduleLayout(root)
            appliedOffsetYDp = currentOffsetYDp
            true
        }.getOrDefault(false)
    }

    private fun makeActionPill(ctx: Context, primary: Boolean): TextView = TextView(ctx).apply {
        setTextColor(DynamicIslandDesign.TEXT_PRIMARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        typeface = Typeface.create("sans-serif-medium", if (primary) Typeface.BOLD else Typeface.NORMAL)
        includeFontPadding = false
        gravity = Gravity.CENTER
        val h = dp(ctx, 31f)
        setPadding(dp(ctx, 10f), 0, dp(ctx, 10f), 0)
        layoutParams = LinearLayout.LayoutParams(0, h, 1f)
    }

    private fun setExpanded(next: Boolean) {
        val overlay = mounted ?: return
        if (expanded == next) return
        expanded = next
        mainHandler.removeCallbacks(overlay.autoCollapseRunnable)
        runCatching {
            val morph = TransitionSet().apply {
                ordering = TransitionSet.ORDERING_TOGETHER
                addTransition(ChangeBounds())
                addTransition(Fade(Fade.IN))
                duration = 230L
                interpolator = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)
            }
            TransitionManager.beginDelayedTransition(overlay.rootFrame, morph)
        }
        bindViews()
        if (expanded && currentState.phase != IslandPhase.APPROVAL) {
            mainHandler.postDelayed(overlay.autoCollapseRunnable, 10_000L)
        }
    }

    private fun refreshMetricsAndOffset() {
        val overlay = mounted ?: return
        val root = overlay.rootFrame
        val wm = overlay.windowManager
        val lp = overlay.layoutParams
        val next = measureDeviceMetrics(root.context, wm)
        val height = dp(root.context, next.collapsedHeightDp)
        val width = dp(root.context, next.expandedWidthDp)
        if (next != metrics || overlay.pillRow.layoutParams.height != height || overlay.expandedBox.layoutParams.width != width) {
            metrics = next
            overlay.layoutPill()
            overlay.expandedBox.layoutParams = overlay.expandedBox.layoutParams.apply { this.width = width }
        }
        val y = dp(root.context, next.topOffsetDp)
        if (lp.y != y) {
            lp.y = y
            runCatching { wm.updateViewLayout(root, lp) }
        }
    }

    private fun bindViews() {
        val overlay = mounted ?: return
        val card = overlay.cardLayout
        val ctx = card.context
        val state = currentState
        val palette = DynamicIslandDesign.paletteFor(state.phase)
        val interactive = isDisplayInteractive()

        // 曜石黑基底 + 0.5dp 极细微光玻璃边
        card.background = GradientDrawable().apply {
            setColor(if (expanded) DynamicIslandDesign.SURFACE_EXPANDED else DynamicIslandDesign.SURFACE_COLLAPSED)
            cornerRadius = dpF(ctx, if (expanded) 26f else 999f)
            val strokePx = dp(ctx, 0.6f).coerceAtLeast(1)
            setStroke(strokePx, palette.rimStrokeColor)
        }

        overlay.pillRow.visibility = if (expanded) View.GONE else View.VISIBLE
        overlay.expandedBox.visibility = if (expanded) View.VISIBLE else View.GONE

        // 仅在对应视图可见且亮屏时开启动画，彻底零后台渲染开销
        overlay.pillGlyph.bind(state.phase, palette.accentColor, state.progressPercent, animate = !expanded && interactive)
        overlay.expGlyph.bind(state.phase, palette.accentColor, state.progressPercent, animate = expanded && interactive)
        overlay.expEmblemBox.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(palette.emblemFillColor)
            setStroke(dp(ctx, 0.6f).coerceAtLeast(1), palette.emblemStrokeColor)
        }

        overlay.pillChip.text = state.chipText.ifBlank { "执行中" }
        overlay.expEngine.setTextColor(palette.softAccentText)
        overlay.expEngine.text = buildString {
            append(state.engineLabel.ifBlank { "Solbraid" })
            val phaseTag = state.chipText.takeIf { it.isNotBlank() }
            if (phaseTag != null) append(" · ").append(phaseTag)
            if (state.isPreview) append(" · 预览")
            else if (state.activeTaskCount > 1) append(" · ${state.activeTaskCount} 任务")
        }
        overlay.expTitle.text = state.conversationTitle.ifBlank { state.title.ifBlank { "Solbraid" } }
        overlay.expSubtitle.text = state.subtitle.ifBlank { state.title.ifBlank { state.chipText } }
        updateClockText()

        val prog = overlay.expProgress
        val showProg = expanded && state.phase in setOf(IslandPhase.THINKING, IslandPhase.TOOL_RUNNING, IslandPhase.RESPONDING)
        prog.visibility = if (showProg) View.VISIBLE else View.GONE
        prog.bind(palette.accentColor, state.progressPercent, animate = showProg && interactive)

        bindActionButtons(ctx, state, palette)
    }

    private fun bindActionButtons(ctx: Context, state: DynamicIslandState, palette: IslandVisualPalette) {
        val overlay = mounted ?: return
        val pBtn = overlay.expPrimaryBtn
        val sBtn = overlay.expSecondaryBtn
        val tBtn = overlay.expTertiaryBtn

        fun styleBtn(
            btn: TextView,
            label: String?,
            fillColor: Int,
            strokeColor: Int,
            textColor: Int,
            marginEndDp: Float,
            onClick: (() -> Unit)?,
        ) {
            if (label == null || onClick == null) {
                btn.visibility = View.GONE
                btn.setOnClickListener(null)
            } else {
                btn.visibility = View.VISIBLE
                btn.text = label
                btn.setTextColor(textColor)
                (btn.layoutParams as? LinearLayout.LayoutParams)?.marginEnd = dp(ctx, marginEndDp)
                btn.background = GradientDrawable().apply {
                    setColor(fillColor)
                    cornerRadius = dpF(ctx, 999f)
                    if (strokeColor != Color.TRANSPARENT) {
                        setStroke(dp(ctx, 0.6f).coerceAtLeast(1), strokeColor)
                    }
                }
                btn.setOnClickListener { onClick() }
            }
        }

        when (state.phase) {
            IslandPhase.APPROVAL -> {
                val act = state.approvalAction
                if (act != null && !state.isPreview) {
                    styleBtn(
                        pBtn,
                        if (act.allowOnceSupported) "允许本次" else "打开审批",
                        palette.accentColor,
                        Color.TRANSPARENT,
                        palette.primaryBtnText,
                        7f,
                    ) {
                        if (act.allowOnceSupported) onApprove(act) else onOpenConversation(state)
                        setExpanded(false)
                    }
                    styleBtn(
                        sBtn,
                        "拒绝",
                        DynamicIslandDesign.DANGER_BTN_FILL,
                        DynamicIslandDesign.DANGER_BTN_STROKE,
                        DynamicIslandDesign.DANGER_BTN_TEXT,
                        7f,
                    ) {
                        onDeny(act)
                        setExpanded(false)
                    }
                    styleBtn(
                        tBtn,
                        "详情",
                        DynamicIslandDesign.GLASS_BTN_FILL,
                        DynamicIslandDesign.GLASS_BTN_STROKE,
                        DynamicIslandDesign.TEXT_PRIMARY,
                        0f,
                    ) {
                        onOpenConversation(state)
                        setExpanded(false)
                    }
                } else {
                    styleBtn(pBtn, "打开会话", palette.accentColor, Color.TRANSPARENT, palette.primaryBtnText, 7f) {
                        onOpenConversation(state); setExpanded(false)
                    }
                    styleBtn(sBtn, "结束预览", DynamicIslandDesign.GLASS_BTN_FILL, DynamicIslandDesign.GLASS_BTN_STROKE, DynamicIslandDesign.TEXT_PRIMARY, 0f) {
                        onDismiss()
                    }
                    styleBtn(tBtn, null, 0, 0, 0, 0f, null)
                }
            }
            IslandPhase.QUESTION -> {
                styleBtn(pBtn, "立即回答", palette.accentColor, Color.TRANSPARENT, palette.primaryBtnText, 7f) {
                    onOpenConversation(state); setExpanded(false)
                }
                styleBtn(sBtn, "稍后", DynamicIslandDesign.GLASS_BTN_FILL, DynamicIslandDesign.GLASS_BTN_STROKE, DynamicIslandDesign.TEXT_PRIMARY, 0f) {
                    setExpanded(false)
                }
                styleBtn(tBtn, null, 0, 0, 0, 0f, null)
            }
            IslandPhase.THINKING, IslandPhase.TOOL_RUNNING, IslandPhase.RESPONDING -> {
                styleBtn(pBtn, "查看会话", palette.accentColor, Color.TRANSPARENT, palette.primaryBtnText, 7f) {
                    onOpenConversation(state); setExpanded(false)
                }
                if (!state.isPreview && state.conversationKey != null) {
                    styleBtn(
                        sBtn,
                        "中止任务",
                        DynamicIslandDesign.DANGER_BTN_FILL,
                        DynamicIslandDesign.DANGER_BTN_STROKE,
                        DynamicIslandDesign.DANGER_BTN_TEXT,
                        0f,
                    ) {
                        onInterrupt(state); setExpanded(false)
                    }
                } else {
                    styleBtn(sBtn, "结束预览", DynamicIslandDesign.GLASS_BTN_FILL, DynamicIslandDesign.GLASS_BTN_STROKE, DynamicIslandDesign.TEXT_PRIMARY, 0f) {
                        onDismiss()
                    }
                }
                styleBtn(tBtn, null, 0, 0, 0, 0f, null)
            }
            IslandPhase.COMPLETED, IslandPhase.FAILED -> {
                styleBtn(pBtn, "查看结果", palette.accentColor, Color.TRANSPARENT, palette.primaryBtnText, 7f) {
                    onOpenConversation(state); setExpanded(false)
                }
                styleBtn(sBtn, "关闭", DynamicIslandDesign.GLASS_BTN_FILL, DynamicIslandDesign.GLASS_BTN_STROKE, DynamicIslandDesign.TEXT_PRIMARY, 0f) {
                    onDismiss()
                }
                styleBtn(tBtn, null, 0, 0, 0, 0f, null)
            }
            IslandPhase.IDLE -> {
                styleBtn(pBtn, null, 0, 0, 0, 0f, null)
                styleBtn(sBtn, null, 0, 0, 0, 0f, null)
                styleBtn(tBtn, null, 0, 0, 0, 0f, null)
            }
        }
    }

    private fun restartTimerTick() {
        val timerTickRunnable = mounted?.timerTickRunnable ?: return
        mainHandler.removeCallbacks(timerTickRunnable)
        if (currentState.isOngoing && currentState.startedAtMs > 0L && isDisplayInteractive()) {
            mainHandler.postDelayed(timerTickRunnable, 1000L)
        }
    }

    private fun updateClockText() {
        val overlay = mounted ?: return
        val state = currentState
        val timerStr = if (state.isOngoing && state.startedAtMs > 0L) {
            val sec = ((System.currentTimeMillis() - state.startedAtMs).coerceAtLeast(0L)) / 1000L
            DynamicIslandDesign.formatCompactClock(sec)
        } else {
            ""
        }
        // 左翼等宽空间展示紧凑等宽计时或进度（如 0:18 / 3/5），右翼展示精简状态词，视觉左右完全均衡
        val pillSub = when {
            state.stepSummary != null -> state.stepSummary.replace(" 步", "").replace(" ", "")
            timerStr.isNotEmpty() -> timerStr
            else -> ""
        }
        overlay.pillMeta.text = pillSub
        overlay.pillMeta.visibility = if (pillSub.isNotEmpty()) View.VISIBLE else View.GONE
        overlay.expTimer.text = listOfNotNull(state.stepSummary, timerStr.takeIf { it.isNotEmpty() }).joinToString(" · ")
    }
}
