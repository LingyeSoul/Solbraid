package com.galiais.agent.ui

import android.os.Build
import android.view.MotionEvent
import android.view.Window
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.preferredFrameRate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 智能自适应刷新率档位（配合 Android 15/16 原生 ARR + 页面级生命周期门控，全程零闪屏、零显示模式切换）：
 * - [IDLE]：无活跃动效（静止阅读）或已离开当前页/退后台，释放高刷票并彻底停止时钟，严格 0 FPS 零 buffer 提交；
 * - [AMBIENT_LOW]：用户仍停留在当前页且无近期触摸/流式突发（含静默等待与浮窗/弹窗失焦可见态），释放 High 票并投票 30Hz，
 *   所有旋转圆环、波浪三点、呼吸文字与流式光标均以 VSync 锁相 30 FPS 持续顺滑运行（绝不突兀停顿，同时较 60 FPS 减半负载）；
 * - [CONTENT_SMOOTH]：用户在前台聚焦本页且正在流式输出/收到新事件，投票 Normal（60Hz），圆环/三点升至 60 FPS VSync 锁相，呼吸文字保持 30 FPS；
 * - [INTERACTIVE_HIGH]：前台聚焦下的触摸、滑动、惯性 Fling 或页面转场期，投票 High，跟手零割裂。
 */
internal enum class RefreshTier(
    val ambientStepMs: Long,
    val revealStepMs: Long,
) {
    IDLE(ambientStepMs = 33L, revealStepMs = 33L),
    AMBIENT_LOW(ambientStepMs = 33L, revealStepMs = 33L),
    CONTENT_SMOOTH(ambientStepMs = 16L, revealStepMs = 33L),
    INTERACTIVE_HIGH(ambientStepMs = 16L, revealStepMs = 16L),
}

/** 纯函数档位仲裁器：失焦绝不残留 High 票但保持在页动画以 30Hz/30 FPS 持续运行；离开页面退订后立即归落 IDLE。 */
internal fun resolveRefreshTier(
    windowFocused: Boolean,
    touchActive: Boolean,
    interactiveHoldCount: Int,
    nowMs: Long,
    interactiveUntilMs: Long,
    smoothUntilMs: Long,
    hasAmbientSubscribers: Boolean,
    hasSmoothAmbientSubscribers: Boolean = false,
): RefreshTier {
    if (!windowFocused) {
        return if (hasAmbientSubscribers || hasSmoothAmbientSubscribers) RefreshTier.AMBIENT_LOW else RefreshTier.IDLE
    }
    if (touchActive || interactiveHoldCount > 0 || nowMs < interactiveUntilMs) {
        return RefreshTier.INTERACTIVE_HIGH
    }
    if (nowMs < smoothUntilMs) {
        return RefreshTier.CONTENT_SMOOTH
    }
    return if (hasAmbientSubscribers || hasSmoothAmbientSubscribers) RefreshTier.AMBIENT_LOW else RefreshTier.IDLE
}

/** 纯函数装饰动画活跃租约判定：仅在窗口聚焦且存在触摸/滚动/近期内容更新窗口内允许装饰动画推进，静默等待自动归零。 */
internal fun resolveAmbientBurstActive(
    windowFocused: Boolean,
    touchActive: Boolean,
    interactiveHoldCount: Int,
    nowMs: Long,
    interactiveUntilMs: Long,
    smoothUntilMs: Long,
): Boolean {
    if (!windowFocused) return false
    return touchActive || interactiveHoldCount > 0 || nowMs < interactiveUntilMs || nowMs < smoothUntilMs
}

/**
 * 全局智能刷新率调度中枢：
 * - 零后台常驻轮询：仅在存在未到期的提频/活跃内容冷却窗口时挂一个一次性延迟协程，到期自动回落低刷并冻结静默等待动效；
 * - 触摸事件与流式输出高频去抖（120ms 内重复事件不重建协程），零主线程开销。
 */
internal object SmartRefreshRateController {
    const val TOUCH_COOLDOWN_MS: Long = 900L
    const val STREAMING_COOLDOWN_MS: Long = 650L
    const val CONTENT_ACTIVITY_COOLDOWN_MS: Long = 900L
    const val TRANSITION_BOOST_MS: Long = 550L
    const val AMBIENT_HARDWARE_HZ: Float = 30f

    private const val DEADLINE_MERGE_MS: Long = 120L

    private val lock = Any()
    private val scope: CoroutineScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    private val _tierFlow = MutableStateFlow(RefreshTier.IDLE)
    val tierFlow: StateFlow<RefreshTier> = _tierFlow.asStateFlow()
    private val _ambientAnimateFlow = MutableStateFlow(false)
    val ambientAnimateFlow: StateFlow<Boolean> = _ambientAnimateFlow.asStateFlow()

    @Volatile
    private var currentTier: RefreshTier = RefreshTier.IDLE

    private var windowFocused: Boolean = true
    private var touchActive: Boolean = false
    private var interactiveHoldCount: Int = 0
    private var interactiveUntilMs: Long = 0L
    private var smoothUntilMs: Long = 0L
    private var hasAmbientSubscribers: Boolean = false
    private var hasSmoothAmbientSubscribers: Boolean = false
    private var cooldownJob: Job? = null
    private var scheduledWakeMs: Long = 0L

    private fun nowMs(): Long = System.nanoTime() / 1_000_000L

    internal fun currentAmbientStepMs(): Long = currentTier.ambientStepMs

    internal fun currentRevealStepMs(): Long = currentTier.revealStepMs

    internal data class RefreshDiagnostics(
        val tier: RefreshTier,
        val windowFocused: Boolean,
        val hasAmbientSubscribers: Boolean,
        val hasSmoothAmbientSubscribers: Boolean,
        val interactiveHoldCount: Int,
    )

    internal fun diagnostics(): RefreshDiagnostics = synchronized(lock) {
        RefreshDiagnostics(
            tier = currentTier,
            windowFocused = windowFocused,
            hasAmbientSubscribers = hasAmbientSubscribers,
            hasSmoothAmbientSubscribers = hasSmoothAmbientSubscribers,
            interactiveHoldCount = interactiveHoldCount,
        )
    }

    internal fun onDispatchTouchEvent(actionMasked: Int) {
        when (actionMasked) {
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_MOVE,
            -> onTouchState(active = true)
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL,
            -> onTouchState(active = false)
        }
    }

    internal fun onTouchState(active: Boolean) {
        val now = nowMs()
        synchronized(lock) {
            if (!windowFocused) {
                touchActive = false
                return
            }
            touchActive = active
            val desired = now + TOUCH_COOLDOWN_MS
            if (!active || desired - interactiveUntilMs >= DEADLINE_MERGE_MS) {
                interactiveUntilMs = maxOf(interactiveUntilMs, desired)
            }
            recomputeLocked(now)
        }
    }

    internal fun boostInteractive(durationMs: Long = TRANSITION_BOOST_MS) {
        val now = nowMs()
        synchronized(lock) {
            if (!windowFocused) return
            val desired = now + durationMs.coerceAtLeast(100L)
            if (desired - interactiveUntilMs >= DEADLINE_MERGE_MS || currentTier != RefreshTier.INTERACTIVE_HIGH || !_ambientAnimateFlow.value) {
                interactiveUntilMs = maxOf(interactiveUntilMs, desired)
            }
            recomputeLocked(now)
        }
    }

    internal fun notifyStreamingBurst(durationMs: Long = STREAMING_COOLDOWN_MS) {
        val now = nowMs()
        synchronized(lock) {
            if (!windowFocused) return
            val desired = now + durationMs.coerceAtLeast(200L)
            if (desired - smoothUntilMs >= DEADLINE_MERGE_MS || currentTier < RefreshTier.CONTENT_SMOOTH || !_ambientAnimateFlow.value) {
                smoothUntilMs = maxOf(smoothUntilMs, desired)
                recomputeLocked(now)
            }
        }
    }

    internal fun setWindowFocused(focused: Boolean) {
        val now = nowMs()
        synchronized(lock) {
            if (windowFocused == focused && (focused || (!touchActive && interactiveUntilMs == 0L && smoothUntilMs == 0L))) {
                return
            }
            windowFocused = focused
            if (!focused) {
                touchActive = false
                interactiveUntilMs = 0L
                smoothUntilMs = 0L
            }
            recomputeLocked(now)
        }
    }

    internal fun onActivityPaused() {
        setWindowFocused(false)
    }

    internal fun setAmbientSubscribers(hasAny: Boolean, hasSmooth: Boolean) {
        val now = nowMs()
        synchronized(lock) {
            if (hasAmbientSubscribers == hasAny && hasSmoothAmbientSubscribers == hasSmooth) return
            hasAmbientSubscribers = hasAny
            hasSmoothAmbientSubscribers = hasSmooth
            recomputeLocked(now)
        }
    }

    internal fun acquireInteractiveHold(): () -> Unit {
        val now = nowMs()
        synchronized(lock) {
            interactiveHoldCount++
            recomputeLocked(now)
        }
        var released = false
        return {
            val releaseNow = nowMs()
            synchronized(lock) {
                if (!released) {
                    released = true
                    interactiveHoldCount = (interactiveHoldCount - 1).coerceAtLeast(0)
                    // 惯性滚动/拖拽停稳后仅在聚焦态保留短尾翼，避免失焦或后台残留高刷租约
                    if (windowFocused) {
                        interactiveUntilMs = maxOf(interactiveUntilMs, releaseNow + 260L)
                    }
                    recomputeLocked(releaseNow)
                }
            }
        }
    }

    private fun recomputeLocked(now: Long) {
        val next = resolveRefreshTier(
            windowFocused = windowFocused,
            touchActive = touchActive,
            interactiveHoldCount = interactiveHoldCount,
            nowMs = now,
            interactiveUntilMs = interactiveUntilMs,
            smoothUntilMs = smoothUntilMs,
            hasAmbientSubscribers = hasAmbientSubscribers,
            hasSmoothAmbientSubscribers = hasSmoothAmbientSubscribers,
        )
        if (next != currentTier) {
            currentTier = next
            _tierFlow.value = next
        }
        val animateActive = resolveAmbientBurstActive(
            windowFocused = windowFocused,
            touchActive = touchActive,
            interactiveHoldCount = interactiveHoldCount,
            nowMs = now,
            interactiveUntilMs = interactiveUntilMs,
            smoothUntilMs = smoothUntilMs,
        )
        if (_ambientAnimateFlow.value != animateActive) {
            _ambientAnimateFlow.value = animateActive
        }
        scheduleNextCooldownLocked(now)
    }

    private fun scheduleNextCooldownLocked(now: Long) {
        val nextExpiry = when {
            !windowFocused -> 0L
            touchActive || interactiveHoldCount > 0 -> 0L
            now < interactiveUntilMs -> interactiveUntilMs
            now < smoothUntilMs -> smoothUntilMs
            else -> 0L
        }
        if (nextExpiry <= 0L) {
            cooldownJob?.cancel()
            cooldownJob = null
            scheduledWakeMs = 0L
            return
        }
        if (cooldownJob?.isActive == true && scheduledWakeMs in (nextExpiry - 32L)..(nextExpiry + 150L)) {
            return
        }
        cooldownJob?.cancel()
        scheduledWakeMs = nextExpiry
        val waitMs = (nextExpiry - now + 16L).coerceAtLeast(16L)
        cooldownJob = runCatching {
            scope.launch {
                delay(waitMs)
                val wakeNow = nowMs()
                synchronized(lock) {
                    scheduledWakeMs = 0L
                    cooldownJob = null
                    recomputeLocked(wakeNow)
                }
            }
        }.getOrNull()
    }
}

/** 启用 Android 15+ (API 35+) 平台级 ARR 智能节能平衡与硬件零延迟触摸提频（不修改显示模式，零闪屏）。 */
internal fun configureAdaptiveRefreshRateWindow(window: Window) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
        runCatching {
            window.isFrameRatePowerSavingsBalanced = true
            window.frameRateBoostOnTouchEnabled = true
        }
    }
}

/**
 * 挂接在根容器上的 Compose 智能帧率投票修饰符：
 * 通过独立 `composed` 作用域隔离档位订阅，切换刷新档位时不触发 `GaliaisApp` 整树重组。
 */
internal fun Modifier.smartAdaptiveFrameRate(): Modifier = composed {
    val tier by SmartRefreshRateController.tierFlow.collectAsState()
    when (tier) {
        RefreshTier.INTERACTIVE_HIGH -> preferredFrameRate(FrameRateCategory.High)
        RefreshTier.CONTENT_SMOOTH -> preferredFrameRate(FrameRateCategory.Normal)
        RefreshTier.AMBIENT_LOW -> preferredFrameRate(SmartRefreshRateController.AMBIENT_HARDWARE_HZ)
        RefreshTier.IDLE -> preferredFrameRate(FrameRateCategory.Default)
    }
}

/** 在列表滚动或拖拽期间自动保持满血高刷租约，停稳后自动回落低刷。 */
@Composable
internal fun KeepHighRefreshWhile(active: Boolean) {
    DisposableEffect(active) {
        if (!active) return@DisposableEffect onDispose {}
        val release = SmartRefreshRateController.acquireInteractiveHold()
        onDispose { release() }
    }
}
