package com.galiais.agent.ui

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Choreographer
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.composed
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.ui.ds.SolMotionTokens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** GALIAIS 统一动效规范：兼顾克制编辑风与 Material 3 强调缓动曲线。 */
object GaliaisMotion {
    const val NAV_ENTER_DURATION = 260
    const val NAV_EXIT_DURATION = 240
    const val NAV_DURATION = 260
    const val FADE_DURATION = 140
    const val POPOVER_DURATION = 180

    /** Material 3 标准流畅减速曲线：标准减速曲线，避免突兀生硬。 */
    internal val NavEasing = CubicBezierEasing(0.2f, 0.0f, 0.0f, 1.0f)

    /** 干脆指数减速曲线（对标 Claude `cds_ease_out`）：起手零滞后、收尾丝滑，专用于浮窗、按钮与微弹出。 */
    val SnappyEaseOut = CubicBezierEasing(0.0f, 0.0f, 0.0f, 1.0f)

    /** 利落退场加速曲线（对标 Claude `cds_ease_exit`）：收起不拖沓。 */
    val SnappyEaseExit = CubicBezierEasing(0.3f, 0.0f, 1.0f, 1.0f)

    /** 出版级四次方丝滑减速曲线（对标 Claude `Lj80/cj`：`CubicBezier(0.165, 0.84, 0.44, 1.0)`）。 */
    val QuartOutEasing = CubicBezierEasing(0.165f, 0.84f, 0.44f, 1.0f)

    /** 干脆阻尼按压弹簧（高刚度无过冲回弹，杜绝松手时的微抖闪烁）。 */
    val BouncyPressSpring = spring<Float>(dampingRatio = 0.86f, stiffness = 950f)

    /** 多级弹窗/菜单堆叠景深弹簧（对标 ChatGPT `PopupMenuStack`：`dampingRatio = 1.0f, stiffness = 1500f`）。 */
    val PopupStackSpring = spring<Float>(dampingRatio = 1.0f, stiffness = 1_500f)

    /** 多级弹窗按压栈深度缩放公式（对标 ChatGPT `Lyhx0`：每下沉一层微缩 3%，下限 0.80f）。 */
    fun popupMenuStackScale(depth: Int): Float =
        (1f - depth.coerceAtLeast(0) * 0.03f).coerceIn(0.80f, 1f)

    /**
     * 原生级不透明推入/推出转场：
     * 进入子页从右侧完整滑入，底层页面微幅视差左移 -25%；
     * 返回上页时顶层页向右侧顺滑退场，底层页面从 -25% 复位，全程不透明零闪烁。
     */
    val navEnter: EnterTransition =
        slideInHorizontally(tween(NAV_ENTER_DURATION, easing = NavEasing)) { fullWidth -> fullWidth }

    val navExit: ExitTransition =
        slideOutHorizontally(tween(NAV_ENTER_DURATION, easing = NavEasing)) { fullWidth -> -(fullWidth * 0.25f).toInt() }

    val navPopEnter: EnterTransition =
        slideInHorizontally(tween(NAV_EXIT_DURATION, easing = NavEasing)) { fullWidth -> -(fullWidth * 0.25f).toInt() }

    val navPopExit: ExitTransition =
        slideOutHorizontally(tween(NAV_EXIT_DURATION, easing = NavEasing)) { fullWidth -> fullWidth }

    val popoverEnter: EnterTransition =
        slideInVertically(tween(150, easing = SnappyEaseOut)) { it / 4 } +
            fadeIn(tween(120, easing = SnappyEaseOut)) +
            scaleIn(tween(150, easing = SnappyEaseOut), initialScale = 0.96f)

    val popoverExit: ExitTransition =
        slideOutVertically(tween(120, easing = SnappyEaseExit)) { it / 5 } +
            fadeOut(tween(100, easing = SnappyEaseExit)) +
            scaleOut(tween(120, easing = SnappyEaseExit), targetScale = 0.96f)

    val fabEnter: EnterTransition = scaleIn(tween(140, easing = SnappyEaseOut), initialScale = 0.88f) + fadeIn(tween(120))
    val fabExit: ExitTransition = scaleOut(tween(100, easing = SnappyEaseExit), targetScale = 0.88f) + fadeOut(tween(90))
}

/** 按压微缩放：保持 graphicsLayer 节点树稳定（enabled 切换不拆装节点），动画仅在图层绘制阶段读取，零重组零闪烁。 */
fun Modifier.bouncyPressScale(
    interactionSource: InteractionSource,
    enabled: Boolean = true,
    pressedScale: Float = 0.92f,
): Modifier = composed {
    val reducedMotion = LocalReducedMotion.current
    if (reducedMotion) return@composed this
    val pressed by interactionSource.collectIsPressedAsState()
    val scaleState = animateFloatAsState(
        targetValue = if (enabled && pressed) pressedScale else 1f,
        animationSpec = GaliaisMotion.BouncyPressSpring,
        label = "bouncyPressScale",
    )
    graphicsLayer {
        val s = scaleState.value
        scaleX = s
        scaleY = s
    }
}

/** 多级浮层堆叠景深微缩（对标 ChatGPT `PopupMenuStack`：`depth=0` 原尺寸，每退后一层平滑微缩 3%，减弱动效时静默）。 */
fun Modifier.popupMenuStackDepth(depth: Int): Modifier = composed {
    if (LocalReducedMotion.current) return@composed this
    val scale by animateFloatAsState(
        targetValue = GaliaisMotion.popupMenuStackScale(depth),
        animationSpec = GaliaisMotion.PopupStackSpring,
        label = "popupMenuStackScale",
    )
    graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/** 折叠区域只在显隐切换时改变高度；使用统一减速曲线与同步淡入淡出，减弱动效开启时瞬时切换零位移。 */
@Composable
fun AnimatedExpandable(
    expanded: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (LocalReducedMotion.current) {
        if (expanded) {
            androidx.compose.foundation.layout.Column(
                modifier = modifier.fillMaxWidth(),
                content = content,
            )
        }
        return
    }
    AnimatedVisibility(
        visible = expanded,
        modifier = modifier,
        enter = expandVertically(
            animationSpec = tween(220, easing = GaliaisMotion.NavEasing),
            expandFrom = Alignment.Top,
            clip = true,
        ) + fadeIn(tween(180, easing = GaliaisMotion.NavEasing)),
        exit = shrinkVertically(
            animationSpec = tween(190, easing = GaliaisMotion.NavEasing),
            shrinkTowards = Alignment.Top,
            clip = true,
        ) + fadeOut(tween(150, easing = GaliaisMotion.NavEasing)),
    ) {
        androidx.compose.foundation.layout.Column(
            modifier = androidx.compose.ui.Modifier.fillMaxWidth(),
            content = content,
        )
    }
}

/** 箭头与折叠区域使用同一减速曲线与时长同步旋转（自动响应 `LocalReducedMotion`）。 */
@Composable
fun AnimatedChevron(
    expanded: Boolean,
    tint: Color = G.inkSubtle,
    size: Dp = 15.dp,
    modifier: Modifier = Modifier,
) {
    val dur = SolMotionTokens.resolveDuration(210, LocalReducedMotion.current)
    val angle by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = tween(dur, easing = GaliaisMotion.NavEasing),
        label = "chevronAngle",
    )
    Icon(
        imageVector = GaliaisIcons.ChevronRight,
        contentDescription = null,
        tint = tint,
        modifier = modifier.size(size).graphicsLayer { rotationZ = angle },
    )
}

/**
 * 标记当前页面/标签子树是否为用户正在停留查看的活跃页：
 * - 用户在当前页不动屏幕、等待响应、甚至浮窗/弹窗/通知栏失焦时仍保持 `true`（动效不突兀停止）；
 * - 当用户在 `KeepAliveTabHost` 切走标签、在 `NavHost` 离开当前页或按 Home 退后台/息屏时变为 `false` 或离开 `RESUMED`，立即停止全部动效与时钟。
 */
internal val LocalPageAnimationsActive = compositionLocalOf { true }

/**
 * 减弱动效一等设计状态（对标系统 `ANIMATOR_DURATION_SCALE == 0f` 或用户/测试显式覆写）：
 * 开启时禁止位移动画、按压缩放、连续流光与旋转，保留颜色/透明度状态反馈与清晰文字提示。
 */
val LocalReducedMotion = compositionLocalOf { false }

/** 读取并实时监听系统动画时长缩放因子，0f 视为开启减弱动效；单元测试或受限环境安全回落 `false`。 */
@Composable
fun rememberSystemReducedMotion(): Boolean {
    val context = LocalContext.current
    fun readScaleZero(): Boolean = runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }.getOrDefault(false)

    var reduced by remember(context) { mutableStateOf(readScaleZero()) }
    DisposableEffect(context) {
        val resolver = runCatching { context.contentResolver }.getOrNull()
        val uri = runCatching { Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE) }.getOrNull()
        if (resolver == null || uri == null) {
            onDispose { }
        } else {
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    reduced = readScaleZero()
                }
            }
            val registered = runCatching {
                resolver.registerContentObserver(uri, false, observer)
                true
            }.getOrDefault(false)
            onDispose {
                if (registered) runCatching { resolver.unregisterContentObserver(observer) }
            }
        }
    }
    return reduced
}

/**
 * 全局共享智能自适应环境动画时钟（双频道严格截止时间 VSync 锁相 · 静默/失焦在页 30 FPS 省电续跑 / 交互与流式 60 FPS 丝滑提频）：
 * - 无论屏幕上同时挂载多少个旋转弧、呼吸状态文字、波浪点或流式光标，全局最多仅运行一条主线程协程同频推进；
 * - 拆分 [smoothState]（活跃 60 FPS / 静默或失焦在页 30 FPS）与 [slowState]（恒定 ≤30 FPS）两个独立 State 频道；
 * - 使用 `Choreographer.postFrameCallbackDelayed` + 绝对 `frameTimeNanos` 截止时间二次校验，在 60/90/120Hz 上严格限频；
 * - 严格绑定页面活跃态（[LocalPageAnimationsActive] + `Lifecycle.State.RESUMED`）：
 *   仅在用户离开此页、切走标签、退后台或息屏时停止并退订时钟（0 唤醒、0 重绘、0 GPU 帧提交）；停留在本页期间即使不动屏幕或临时失焦也不中断动画。
 */
internal object AmbientAnimationClock {
    const val STEP_MS: Long = 33L
    const val SMOOTH_STEP_MS: Long = 16L
    const val FOCUSED_TIMER_INTERVAL_MS: Long = 1000L
    const val UNFOCUSED_TIMER_INTERVAL_MS: Long = 5000L
    internal const val SMOOTH_STEP_NS: Long = 16_666_667L
    internal const val SLOW_STEP_NS: Long = 33_333_333L
    internal const val DEADLINE_JITTER_TOLERANCE_NS: Long = 2_000_000L

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val smoothElapsedState = mutableLongStateOf(0L)
    private val slowElapsedState = mutableLongStateOf(0L)
    private var activeSubscribers = 0
    private var smoothSubscribers = 0
    private var slowSubscribers = 0
    private var driverJob: Job? = null
    private var originNs: Long = 0L

    internal val smoothState: State<Long> get() = smoothElapsedState
    internal val slowState: State<Long> get() = slowElapsedState
    internal val state: State<Long> get() = slowElapsedState

    /** 返回低功耗状态计时步长：窗口持有焦点时 1s，多窗口/浮窗失焦挂边时降频至 5s 减少合成器唤醒。 */
    internal fun liveTimerIntervalMs(windowFocused: Boolean): Long =
        if (windowFocused) FOCUSED_TIMER_INTERVAL_MS else UNFOCUSED_TIMER_INTERVAL_MS

    /** 基于绝对截止时间校验本次 VSync 帧是否已到达该频道的允许发布时刻，防止 90/120Hz 下提前唤醒突破限频。 */
    internal fun shouldPublishClockFrame(
        frameTimeNanos: Long,
        nextDeadlineNanos: Long,
        jitterToleranceNanos: Long = DEADLINE_JITTER_TOLERANCE_NS,
    ): Boolean = nextDeadlineNanos <= 0L || frameTimeNanos + jitterToleranceNanos >= nextDeadlineNanos

    /**
     * 计算距离下一次 VSync 挂接前的精准提前唤醒延迟（毫秒）：
     * - 60 FPS（`stepMs <= 16`）：提前至 `lastFrame + 12ms` 后挂接单次 Choreographer VSync，
     *   在 120Hz(8.33ms) 上稳落第 2 个 VSync(16.67ms)、在 60Hz(16.67ms) 上稳落下一个 VSync(16.67ms)；
     * - 30 FPS（`stepMs == 33`）：提前至 `lastFrame + 28ms` 后挂接单次 VSync，
     *   在 30/60/90/120Hz 面板上均精准命中 33.33ms 整数分频点，零越界丢帧。
     */
    internal fun computeVsyncPreWakeDelayMs(
        stepMs: Long,
        lastFrameNs: Long,
        nowNs: Long,
    ): Long {
        val leadMarginNs = if (stepMs <= SMOOTH_STEP_MS) 4_000_000L else 5_000_000L
        val targetWakeNs = lastFrameNs + stepMs * 1_000_000L - leadMarginNs
        return ((targetWakeNs - nowNs) / 1_000_000L).coerceAtLeast(0L)
    }

    /** 返回 `[0f, 1f)` 周期归一化相位，纯函数便于测试与确定性绘制。 */
    internal fun phaseOf(elapsedMs: Long, periodMs: Int): Float {
        if (periodMs <= 0) return 0f
        val mod = ((elapsedMs % periodMs) + periodMs) % periodMs
        return mod.toFloat() / periodMs.toFloat()
    }

    /** 返回 `[0f, 1f]` 平滑余弦往返呼吸波（0 -> 1 -> 0，起止无突变）。 */
    internal fun breathOf(elapsedMs: Long, periodMs: Int): Float {
        val phase = phaseOf(elapsedMs, periodMs)
        return ((1.0 - cos(phase * 2.0 * PI)) * 0.5).toFloat()
    }

    private suspend fun awaitChoreographerFrameNanos(delayMs: Long): Long {
        val choreographer = runCatching { Choreographer.getInstance() }.getOrNull()
            ?: run {
                if (delayMs > 0L) delay(delayMs)
                return System.nanoTime()
            }
        return suspendCancellableCoroutine { cont ->
            val callback = Choreographer.FrameCallback { frameTimeNanos ->
                if (cont.isActive) cont.resume(frameTimeNanos)
            }
            cont.invokeOnCancellation {
                choreographer.removeFrameCallback(callback)
            }
            if (delayMs > 0L) {
                choreographer.postFrameCallbackDelayed(callback, delayMs)
            } else {
                choreographer.postFrameCallback(callback)
            }
        }
    }

    internal fun acquire(smoothMotion: Boolean = false): () -> Unit {
        synchronized(lock) {
            activeSubscribers++
            if (smoothMotion) smoothSubscribers++ else slowSubscribers++
            SmartRefreshRateController.setAmbientSubscribers(
                hasAny = activeSubscribers > 0,
                hasSmooth = smoothSubscribers > 0,
            )
            if (activeSubscribers == 1) {
                driverJob?.cancel()
                driverJob = scope.launch {
                    val firstFrameNs = awaitChoreographerFrameNanos(0L)
                    if (originNs == 0L) originNs = firstFrameNs
                    val firstElapsedMs = ((firstFrameNs - originNs + 500_000L) / 1_000_000L).coerceAtLeast(0L)
                    var lastSmoothEmitNs = firstFrameNs
                    var lastSlowEmitNs = firstFrameNs
                    var nextSmoothDeadlineNs = firstFrameNs + SMOOTH_STEP_NS
                    var nextSlowDeadlineNs = firstFrameNs + SLOW_STEP_NS
                    synchronized(lock) {
                        if (smoothSubscribers > 0) smoothElapsedState.longValue = firstElapsedMs
                        if (slowSubscribers > 0) slowElapsedState.longValue = firstElapsedMs
                    }
                    while (isActive) {
                        val hasSmooth: Boolean
                        val hasSlow: Boolean
                        synchronized(lock) {
                            hasSmooth = smoothSubscribers > 0
                            hasSlow = slowSubscribers > 0
                        }
                        if (!hasSmooth && !hasSlow) break
                        val tierStepMs = SmartRefreshRateController.currentAmbientStepMs()
                        val smoothStepMs = if (tierStepMs <= SMOOTH_STEP_MS) SMOOTH_STEP_MS else STEP_MS
                        val smoothStepNs = if (smoothStepMs <= SMOOTH_STEP_MS) SMOOTH_STEP_NS else SLOW_STEP_NS
                        val stepMs = if (hasSmooth) smoothStepMs else STEP_MS
                        val referenceFrameNs = if (hasSmooth) lastSmoothEmitNs else lastSlowEmitNs
                        val preWakeMs = computeVsyncPreWakeDelayMs(stepMs, referenceFrameNs, System.nanoTime())
                        val frameNs = if (stepMs > SMOOTH_STEP_MS && preWakeMs > 12L) {
                            withTimeoutOrNull(preWakeMs) {
                                SmartRefreshRateController.tierFlow.first { it.ambientStepMs < stepMs }
                            }
                            awaitChoreographerFrameNanos(0L)
                        } else {
                            awaitChoreographerFrameNanos(preWakeMs)
                        }
                        val elapsedMs = ((frameNs - originNs + 500_000L) / 1_000_000L).coerceAtLeast(0L)
                        val emitSmooth: Boolean
                        val emitSlow: Boolean
                        synchronized(lock) {
                            emitSmooth = smoothSubscribers > 0
                            emitSlow = slowSubscribers > 0
                        }
                        if (emitSmooth && shouldPublishClockFrame(frameNs, nextSmoothDeadlineNs)) {
                            smoothElapsedState.longValue = elapsedMs
                            lastSmoothEmitNs = frameNs
                            nextSmoothDeadlineNs = frameNs + smoothStepNs
                        }
                        if (emitSlow && shouldPublishClockFrame(frameNs, nextSlowDeadlineNs)) {
                            slowElapsedState.longValue = elapsedMs
                            lastSlowEmitNs = frameNs
                            nextSlowDeadlineNs = frameNs + SLOW_STEP_NS
                        }
                    }
                }
            }
        }
        var released = false
        return {
            synchronized(lock) {
                if (!released) {
                    released = true
                    activeSubscribers = (activeSubscribers - 1).coerceAtLeast(0)
                    if (smoothMotion) {
                        smoothSubscribers = (smoothSubscribers - 1).coerceAtLeast(0)
                    } else {
                        slowSubscribers = (slowSubscribers - 1).coerceAtLeast(0)
                    }
                    if (activeSubscribers == 0) {
                        driverJob?.cancel()
                        driverJob = null
                    }
                    SmartRefreshRateController.setAmbientSubscribers(
                        hasAny = activeSubscribers > 0,
                        hasSmooth = smoothSubscribers > 0,
                    )
                }
            }
        }
    }
}

/**
 * 判定当前装饰性动效是否应持续推进：
 * - 仅绑定 `active && LocalPageAnimationsActive.current`（配合外层 `repeatOnLifecycle(RESUMED)`）；
 * - 用户停留在本页不动屏幕或临时失焦（弹窗/通知栏/浮窗分屏）时保持 `true`（自动降频 30 FPS 省电续跑，绝不突兀冻结）；
 * - 用户切走标签、导航离开本页或退后台/息屏后自动停止。
 */
@Composable
internal fun rememberAmbientAnimationActive(
    active: Boolean = true,
): Boolean = active && LocalPageAnimationsActive.current && !LocalReducedMotion.current

/**
 * 订阅全局智能 VSync 锁相环境动画时钟，仅在当前页处于活跃（[LocalPageAnimationsActive] 且 `Lifecycle.State.RESUMED`）期间推进；
 * 离开此页/切走标签/退后台时自动退订并返回局部静态快照（绝不继续观察全局 State，严格 0 FPS）。
 * @param smoothMotion 旋转圆环、波浪三点传 `true`（交互/流式 60 FPS，静默/失焦在页平滑降至 30 FPS）；慢速文字呼吸与柔和光标传 `false`（恒定 ≤30 FPS）。
 */
@Composable
internal fun rememberAmbientElapsedMsState(
    smoothMotion: Boolean = false,
    active: Boolean = true,
): State<Long> {
    val lifecycleOwner = LocalLifecycleOwner.current
    val shouldAnimate = rememberAmbientAnimationActive(active = active)
    val channelState = if (smoothMotion) AmbientAnimationClock.smoothState else AmbientAnimationClock.slowState
    val frozenSnapshot = remember(smoothMotion) { mutableLongStateOf(channelState.value) }
    LaunchedEffect(lifecycleOwner, shouldAnimate, smoothMotion) {
        if (!shouldAnimate) {
            frozenSnapshot.longValue = channelState.value
            return@LaunchedEffect
        }
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val release = AmbientAnimationClock.acquire(smoothMotion = smoothMotion)
            try {
                awaitCancellation()
            } finally {
                frozenSnapshot.longValue = channelState.value
                release()
            }
        }
    }
    return if (shouldAnimate) channelState else frozenSnapshot
}

/**
 * 思考/工具运行状态呼吸文字（30 FPS 独立慢速频道 + 等宽数字 `tnum` 防计时横跳）：
 * - 只要 `active == true` 且用户停留在当前页即平滑呼吸（即使不动屏幕或临时失焦也不突兀停止）；离开本页/退后台自动 0 FPS。
 */
@Composable
internal fun ActivityStatusText(
    text: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.labelMedium,
) {
    val base = G.inkMuted
    val highlight = G.ink
    val animateNow = rememberAmbientAnimationActive(active = active)
    val breathModifier = if (animateNow) {
        val clockMs = rememberAmbientElapsedMsState(smoothMotion = false, active = true)
        Modifier.graphicsLayer {
            alpha = 0.56f + 0.44f * AmbientAnimationClock.breathOf(clockMs.value, 1600)
        }
    } else {
        Modifier
    }
    val tabularStyle = remember(style) { style.copy(fontFeatureSettings = "tnum") }
    Text(
        text = text,
        style = tabularStyle,
        fontWeight = FontWeight.Medium,
        color = if (active) highlight else base,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.then(breathModifier),
    )
}

/** Three animated dots for the running scroll-to-latest control (60 FPS on bursts, 30 FPS VSync-locked while on page, 0 FPS on leaving page). */
@Composable
fun TypingWaveDots(color: Color = G.accent, dotSize: Dp = 5.5.dp, modifier: Modifier = Modifier) {
    val animateNow = rememberAmbientAnimationActive(active = true)
    val clockMs = if (animateNow) {
        rememberAmbientElapsedMsState(smoothMotion = true, active = true)
    } else {
        null
    }
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (i in 0 until 3) {
            val staggerMs = i * 140L
            Box(
                Modifier
                    .size(dotSize)
                    .then(
                        if (clockMs != null) {
                            Modifier.graphicsLayer {
                                val phase = AmbientAnimationClock.phaseOf(clockMs.value - staggerMs, 900)
                                val wave = if (phase < 0.42f) sin((phase / 0.42f) * PI).toFloat() else 0f
                                translationY = -3.5f * density * wave
                                alpha = 0.35f + 0.65f * wave
                            }
                        } else {
                            Modifier.graphicsLayer { alpha = 0.72f }
                        },
                    )
                    .background(color, CircleShape),
            )
        }
    }
}

/**
 * 全局共享整秒对齐时钟（所有实时耗时秒表统一合批到同一整秒边界出帧，彻底消除多秒表错峰触发 3~5 FPS）：
 * - 无论界面同时展示多少个耗时计（顶栏、折叠执行记录、思考标题、子代理卡片、抽屉），全局最多仅 1 条协程在整秒边界推进；
 * - 聚焦态严格 1s 对齐（≤1 FPS），多窗口/浮窗失焦自动降频至 5s（0.2 FPS），退后台或无订阅立即取消协程（0 唤醒、0 FPS）。
 */
internal object SharedWallSecondClock {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val nowMsState = mutableLongStateOf(System.currentTimeMillis())
    private var totalSubscribers = 0
    private var focusedSubscribers = 0
    private var driverJob: Job? = null

    internal val state: State<Long> get() = nowMsState

    internal fun computeNextAlignedSecondDelayMs(nowMs: Long, intervalMs: Long): Long {
        val safeInterval = intervalMs.coerceAtLeast(1000L)
        val rem = ((nowMs % safeInterval) + safeInterval) % safeInterval
        val wait = safeInterval - rem
        return if (wait < 50L) wait + safeInterval else wait
    }

    internal fun acquire(focused: Boolean): () -> Unit {
        synchronized(lock) {
            totalSubscribers++
            if (focused) focusedSubscribers++
            if (totalSubscribers == 1) {
                nowMsState.longValue = System.currentTimeMillis()
                restartDriverLocked()
            } else if (focused && focusedSubscribers == 1) {
                nowMsState.longValue = System.currentTimeMillis()
                restartDriverLocked()
            }
        }
        var released = false
        return {
            synchronized(lock) {
                if (!released) {
                    released = true
                    totalSubscribers = (totalSubscribers - 1).coerceAtLeast(0)
                    if (focused) focusedSubscribers = (focusedSubscribers - 1).coerceAtLeast(0)
                    if (totalSubscribers == 0) {
                        driverJob?.cancel()
                        driverJob = null
                    }
                }
            }
        }
    }

    private fun restartDriverLocked() {
        driverJob?.cancel()
        driverJob = scope.launch {
            while (isActive) {
                val intervalMs = synchronized(lock) {
                    if (totalSubscribers <= 0) return@launch
                    AmbientAnimationClock.liveTimerIntervalMs(windowFocused = focusedSubscribers > 0)
                }
                val delayMs = computeNextAlignedSecondDelayMs(System.currentTimeMillis(), intervalMs)
                delay(delayMs)
                val stillActive = synchronized(lock) { totalSubscribers > 0 }
                if (!stillActive) break
                nowMsState.longValue = System.currentTimeMillis()
            }
        }
    }
}

/** 订阅全局共享整秒对齐时钟（仅当前活跃页且前台 `RESUMED` 时活跃，失焦降频 5s，离开此页/切走标签立即停止零重组）。 */
@Composable
internal fun rememberSharedSecondClockMs(active: Boolean = true): State<Long> {
    val lifecycleOwner = LocalLifecycleOwner.current
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val pageActive = LocalPageAnimationsActive.current
    val shouldTick = active && pageActive
    val frozenNow = remember(shouldTick) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(shouldTick, lifecycleOwner, windowFocused) {
        if (!shouldTick) {
            frozenNow.longValue = System.currentTimeMillis()
            return@LaunchedEffect
        }
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val release = SharedWallSecondClock.acquire(focused = windowFocused)
            try {
                awaitCancellation()
            } finally {
                frozenNow.longValue = SharedWallSecondClock.state.value
                release()
            }
        }
    }
    return if (shouldTick) SharedWallSecondClock.state else frozenNow
}

/** 实时跳动耗时计（如 4s / 1m 08s），接入全局共享整秒时钟合批出帧（≤1 FPS，失焦 5s，退后台 0 唤醒）。 */
@Composable
fun ElapsedTimerText(startedAt: Long, color: Color = G.inkMuted, modifier: Modifier = Modifier) {
    val now by rememberSharedSecondClockMs(active = true)
    val sec = ((now - startedAt).coerceAtLeast(0L)) / 1000L
    val label = if (sec < 60L) {
        "${sec}s"
    } else {
        "${sec / 60}m ${String.format(java.util.Locale.US, "%02d", sec % 60)}s"
    }
    Text(
        text = label,
        style = TextStyle(fontFamily = Mono, fontSize = 12.sp, fontFeatureSettings = "tnum"),
        color = color,
        maxLines = 1,
        modifier = modifier,
    )
}
