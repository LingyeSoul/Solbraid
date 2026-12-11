package com.galiais.agent.ui.ds

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.Hairline
import com.galiais.agent.ui.LocalReducedMotion
import com.galiais.agent.ui.rememberSolbraidHaptics

/**
 * Solbraid 内置组件库补全包（Part 1）：
 * 开关/复选/单选控件、分段控制、标签栏、多步进度条、面包屑与结构化弹出菜单。
 * 全部原生消费 `G`、`D`、`LocalReducedMotion`、`SolbraidHaptics` 与 `SolSingleLineText`。
 */

@Immutable
data class SolBreadcrumbEntry(
    val originalIndex: Int,
    val label: String,
    val isEllipsis: Boolean = false,
)

/** 纯函数将面包屑路径截断为安全展示条目，完整保留原始段索引以避免折叠后回调错位。 */
fun resolveSolBreadcrumbEntries(segments: List<String>, maxVisible: Int = 4): List<SolBreadcrumbEntry> {
    val clean = segments.mapIndexedNotNull { idx, raw ->
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) null else SolBreadcrumbEntry(originalIndex = idx, label = trimmed)
    }
    val limit = maxVisible.coerceAtLeast(2)
    if (clean.size <= limit) return clean
    val tailCount = (limit - 2).coerceAtLeast(1)
    return buildList {
        add(clean.first())
        add(SolBreadcrumbEntry(originalIndex = -1, label = "…", isEllipsis = true))
        addAll(clean.takeLast(tailCount))
    }
}

/** 纯函数将面包屑路径截断为安全展示段（过长路径保留首段 + `…` + 尾部若干段，防止窄屏失控）。 */
fun collapseSolBreadcrumbs(segments: List<String>, maxVisible: Int = 4): List<String> =
    resolveSolBreadcrumbEntries(segments, maxVisible).map { it.label }

/** 纯函数计算当前步骤条状态（已完/进行/待办）。 */
fun resolveSolStepStatus(index: Int, activeIndex: Int, failed: Boolean = false): SolStatusKind = when {
    index < activeIndex -> SolStatusKind.Completed
    index == activeIndex -> if (failed) SolStatusKind.Failed else SolStatusKind.Running
    else -> SolStatusKind.Pending
}

/** 纯函数将触摸点 X 坐标映射为滑块归一化比例 `[0f, 1f]`（自动扣除两端滑块半径，越界与 NaN 安全钳位）。 */
fun resolveSolSliderFraction(xPx: Float, widthPx: Float, thumbRadiusPx: Float = 0f): Float {
    if (!xPx.isFinite() || !widthPx.isFinite() || !thumbRadiusPx.isFinite() || widthPx <= 0f) return 0f
    val pad = thumbRadiusPx.coerceIn(0f, widthPx * 0.45f)
    val trackW = (widthPx - pad * 2f).coerceAtLeast(1f)
    return ((xPx - pad) / trackW).coerceIn(0f, 1f)
}

/** 纯函数将滑块数值安全钳位并按 `steps` 吸附到离散档位（与 Compose Slider 语义一致：`steps` 表示区间内中间档点数）。 */
fun snapSolSliderValue(
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
): Float {
    val start = valueRange.start
    val end = valueRange.endInclusive
    if (!start.isFinite() || !end.isFinite()) return 0f
    val lo = minOf(start, end)
    val hi = maxOf(start, end)
    if (hi - lo <= 1e-9f) return lo
    val clamped = (if (value.isFinite()) value else lo).coerceIn(lo, hi)
    if (steps <= 0) return clamped
    val intervals = steps + 1
    val stepIndex = (((clamped - lo) / (hi - lo)) * intervals).roundToInt().coerceIn(0, intervals)
    return (lo + (hi - lo) * (stepIndex.toFloat() / intervals.toFloat())).coerceIn(lo, hi)
}

/**
 * 主题感知连续滑块（彻底替代 Material 3 1.5 带断层与右侧停止圆点的裸 `Slider`）：
 * - 连续圆角轨道零断层、零停止圆点；拖动或轻点轨道即刻定位并支持离散刻度触觉；
 * - 硬件触感主题自动切为直角刻度块，支持自定义 `activeColor` / `inactiveTrackColor`（兼容暗底视频进度条）。
 */
@Composable
fun SolSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    onValueChangeFinished: (() -> Unit)? = null,
    activeColor: Color = G.accent,
    inactiveTrackColor: Color = G.surfaceSubtle,
) {
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberSolbraidHaptics()
    val isHardware = d.cardStyle == "hardware_tactile"

    val lo = minOf(valueRange.start, valueRange.endInclusive)
    val hi = maxOf(valueRange.start, valueRange.endInclusive)
    val span = (hi - lo).coerceAtLeast(1e-6f)
    val safeValue = (if (value.isFinite()) value else lo).coerceIn(lo, hi)
    val fraction = ((safeValue - lo) / span).coerceIn(0f, 1f)

    var dragging by remember { mutableStateOf(false) }
    val thumbScaleState = animateFloatAsState(
        targetValue = if (dragging && enabled) 1.15f else 1f,
        animationSpec = if (reducedMotion) tween(0) else spring(dampingRatio = 0.80f, stiffness = 780f),
        label = "solSliderThumbScale",
    )

    val latestRange by rememberUpdatedState(lo..hi)
    val latestSteps by rememberUpdatedState(steps)
    val latestOnChange by rememberUpdatedState(onValueChange)
    val latestOnFinished by rememberUpdatedState(onValueChangeFinished)
    val latestValue by rememberUpdatedState(safeValue)

    val trackBorderColor = g.borderStrong.copy(alpha = if (g.dark) 0.32f else 0.28f)
    val thumbCoreColor = if (g.dark) g.surfaceElevated else Color.White
    val activeTickColor = Color.White.copy(alpha = 0.60f)
    val inactiveTickColor = g.inkSubtle.copy(alpha = 0.50f)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 32.dp)
            .alpha(if (enabled) 1f else 0.44f)
            .progressSemantics(safeValue, lo..hi, steps.coerceAtLeast(0))
            .semantics {
                if (!enabled) disabled()
                setProgress { target ->
                    if (!enabled) return@setProgress false
                    val next = snapSolSliderValue(target, latestRange, latestSteps)
                    if (next != latestValue) {
                        latestOnChange(next)
                        latestOnFinished?.invoke()
                        true
                    } else {
                        false
                    }
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                val thumbPadPx = 10.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    dragging = true
                    var lastEmitted = latestValue
                    fun dispatchAt(xPx: Float, allowHaptic: Boolean) {
                        val frac = resolveSolSliderFraction(xPx, size.width.toFloat(), thumbPadPx)
                        val r = latestRange
                        val raw = r.start + (r.endInclusive - r.start) * frac
                        val next = snapSolSliderValue(raw, r, latestSteps)
                        if (kotlin.math.abs(next - lastEmitted) > 1e-5f) {
                            lastEmitted = next
                            if (allowHaptic && latestSteps > 0) haptics.segmentTick()
                            latestOnChange(next)
                        }
                    }
                    dispatchAt(down.position.x, allowHaptic = true)
                    down.consume()
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull() ?: break
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            if (change.position != change.previousPosition) {
                                dispatchAt(change.position.x, allowHaptic = true)
                                change.consume()
                            }
                        }
                    } finally {
                        dragging = false
                        latestOnFinished?.invoke()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxWidth().height(24.dp)) {
            val thumbBaseR = SolControlSpec.SliderThumbRadius.toPx()
            val pad = (thumbBaseR + 2.dp.toPx()).coerceAtMost(size.width * 0.4f)
            val trackLeft = pad
            val trackRight = (size.width - pad).coerceAtLeast(trackLeft + 1f)
            val trackW = trackRight - trackLeft
            val trackH = SolControlSpec.SliderTrackHeight.toPx()
            val centerY = size.height / 2f
            val trackTop = centerY - trackH / 2f
            val trackCorner = if (isHardware) CornerRadius(2.dp.toPx(), 2.dp.toPx()) else CornerRadius(trackH / 2f, trackH / 2f)

            drawRoundRect(
                color = inactiveTrackColor,
                topLeft = Offset(trackLeft, trackTop),
                size = Size(trackW, trackH),
                cornerRadius = trackCorner,
            )
            drawRoundRect(
                color = trackBorderColor,
                topLeft = Offset(trackLeft, trackTop),
                size = Size(trackW, trackH),
                cornerRadius = trackCorner,
                style = Stroke(width = 0.65.dp.toPx()),
            )
            val activeW = (trackW * fraction).coerceIn(0f, trackW)
            if (activeW > 0.5f) {
                drawRoundRect(
                    color = activeColor,
                    topLeft = Offset(trackLeft, trackTop),
                    size = Size(activeW, trackH),
                    cornerRadius = trackCorner,
                )
            }
            if (steps in 1..20) {
                val intervals = steps + 1
                val dotR = 1.25.dp.toPx()
                for (i in 1 until intervals) {
                    val f = i.toFloat() / intervals.toFloat()
                    val tx = trackLeft + trackW * f
                    drawCircle(
                        color = if (f <= fraction) activeTickColor else inactiveTickColor,
                        radius = dotR,
                        center = Offset(tx, centerY),
                    )
                }
            }

            val thumbX = trackLeft + activeW
            val thumbScale = thumbScaleState.value
            val scaledR = thumbBaseR * thumbScale
            if (dragging) {
                drawCircle(
                    color = activeColor.copy(alpha = 0.18f),
                    radius = scaledR + 4.dp.toPx(),
                    center = Offset(thumbX, centerY),
                )
            }
            if (isHardware) {
                val w = 13.dp.toPx() * thumbScale
                val h = 17.dp.toPx() * thumbScale
                val r = CornerRadius(3.dp.toPx(), 3.dp.toPx())
                drawRoundRect(
                    color = thumbCoreColor,
                    topLeft = Offset(thumbX - w / 2f, centerY - h / 2f),
                    size = Size(w, h),
                    cornerRadius = r,
                )
                drawRoundRect(
                    color = activeColor,
                    topLeft = Offset(thumbX - w / 2f, centerY - h / 2f),
                    size = Size(w, h),
                    cornerRadius = r,
                    style = Stroke(width = 2.dp.toPx()),
                )
            } else {
                drawCircle(
                    color = thumbCoreColor,
                    radius = scaledR,
                    center = Offset(thumbX, centerY),
                )
                drawCircle(
                    color = activeColor,
                    radius = scaledR,
                    center = Offset(thumbX, centerY),
                    style = Stroke(width = 2.25.dp.toPx()),
                )
            }
        }
    }
}

/** 全站唯一开关视觉内核（单 Canvas 绘制：42×24dp 轨道 + 18dp 滑块 + 3dp 呼吸边距 + 按压伸展，切换全程 0 重组 / 0 重排）。 */
@Composable
fun SolSwitchVisual(
    checked: Boolean,
    enabled: Boolean = true,
    pressed: Boolean = false,
    tone: SolTone = SolTone.Accent,
    modifier: Modifier = Modifier,
) {
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val solid = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Solid, enabled = enabled)
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.MICRO_MS, reducedMotion)
    val trackBgState = animateColorAsState(
        targetValue = when {
            checked -> solid.container
            d.material -> g.surfaceFilled
            g.dark -> g.surfaceElevated
            else -> lerp(g.surfaceSubtle, g.borderStrong, 0.34f)
        },
        animationSpec = tween(dur),
        label = "solSwitchTrack",
    )
    val trackBorderState = animateColorAsState(
        targetValue = if (checked) g.borderStrong.copy(alpha = 0f) else g.borderStrong.copy(alpha = if (g.dark) 0.62f else 0.52f),
        animationSpec = tween(dur),
        label = "solSwitchBorder",
    )
    val thumbWDpState = animateFloatAsState(
        targetValue = if (pressed && enabled && !reducedMotion) SolControlSpec.SwitchThumbPressedWidth.value else SolControlSpec.SwitchThumbSize.value,
        animationSpec = if (reducedMotion) tween(0) else spring(dampingRatio = 0.85f, stiffness = 860f),
        label = "solSwitchThumbW",
    )
    val checkedFractionState = animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = if (reducedMotion) tween(0) else spring(dampingRatio = 0.84f, stiffness = 820f),
        label = "solSwitchFrac",
    )
    val thumbColorState = animateColorAsState(
        targetValue = if (checked) solid.content else if (g.dark) g.ink.copy(alpha = 0.92f) else Color.White,
        animationSpec = tween(dur),
        label = "solSwitchThumbColor",
    )
    val isHardware = d.cardStyle == "hardware_tactile"
    val trackRadiusDp = if (isHardware) d.radius(5.dp) else SolControlSpec.SwitchHeight / 2f
    val thumbRadiusDp = if (isHardware) d.radius(3.dp) else SolControlSpec.SwitchThumbSize / 2f
    val borderWidthDp = if (isHardware) 1.dp else 0.75.dp
    val thumbEdgeColor = if (!checked && !g.dark) Color.Black.copy(alpha = 0.10f) else Color.Transparent

    Canvas(
        modifier = modifier
            .size(width = SolControlSpec.SwitchWidth, height = SolControlSpec.SwitchHeight)
            .alpha(if (enabled) 1f else 0.44f),
    ) {
        val trackCorner = CornerRadius(trackRadiusDp.toPx(), trackRadiusDp.toPx())
        drawRoundRect(
            color = trackBgState.value,
            size = size,
            cornerRadius = trackCorner,
        )
        val borderColor = trackBorderState.value
        if (borderColor.alpha > 0f) {
            val bw = borderWidthDp.toPx()
            val half = bw / 2f
            drawRoundRect(
                color = borderColor,
                topLeft = Offset(half, half),
                size = Size((size.width - bw).coerceAtLeast(0f), (size.height - bw).coerceAtLeast(0f)),
                cornerRadius = CornerRadius((trackRadiusDp.toPx() - half).coerceAtLeast(0f)),
                style = Stroke(width = bw),
            )
        }
        val insetPx = SolControlSpec.SwitchInset.toPx()
        val thumbH = SolControlSpec.SwitchThumbSize.toPx()
        val thumbW = thumbWDpState.value.dp.toPx()
        val maxTravel = (size.width - insetPx * 2f - thumbW).coerceAtLeast(0f)
        val thumbX = insetPx + maxTravel * checkedFractionState.value
        val thumbY = (size.height - thumbH) / 2f
        val thumbCorner = CornerRadius(thumbRadiusDp.toPx(), thumbRadiusDp.toPx())
        drawRoundRect(
            color = thumbColorState.value,
            topLeft = Offset(thumbX, thumbY),
            size = Size(thumbW, thumbH),
            cornerRadius = thumbCorner,
        )
        if (thumbEdgeColor.alpha > 0f) {
            val eb = 0.5.dp.toPx()
            drawRoundRect(
                color = thumbEdgeColor,
                topLeft = Offset(thumbX + eb / 2f, thumbY + eb / 2f),
                size = Size((thumbW - eb).coerceAtLeast(0f), (thumbH - eb).coerceAtLeast(0f)),
                cornerRadius = thumbCorner,
                style = Stroke(width = eb),
            )
        }
    }
}

/** 主题感知轻量开关（对标 Base UI `Switch` / shadcn `Switch`）：单一精修内核 + 触觉反馈与减弱动效降级。 */
@Composable
fun SolSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tone: SolTone = SolTone.Accent,
) {
    val d = D
    val haptics = rememberSolbraidHaptics()
    val trackShape = if (d.cardStyle == "hardware_tactile") d.shape(5.dp) else CircleShape
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()

    Box(
        modifier = modifier
            .defaultMinSize(minWidth = SolControlSpec.SwitchWidth, minHeight = SolControlSpec.SwitchTouchHeight)
            .clip(trackShape)
            .semantics { if (!enabled) disabled() }
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                interactionSource = interaction,
                indication = null,
                onValueChange = { next ->
                    haptics.segmentTick()
                    onCheckedChange(next)
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        SolSwitchVisual(checked = checked, enabled = enabled, pressed = pressed, tone = tone)
    }
}

/** 全站唯一复选框视觉内核（18dp 精细框 + `D.microShape` + 弹簧对勾），由 [SolCheckbox] 与 `GaliaisCheckbox` 共用。 */
@Composable
fun SolCheckboxVisual(
    checked: Boolean,
    enabled: Boolean = true,
    tone: SolTone = SolTone.Accent,
    modifier: Modifier = Modifier,
) {
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val solid = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Solid, enabled = enabled)
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val bgState = animateColorAsState(
        targetValue = if (checked) solid.container else solid.container.copy(alpha = 0f),
        animationSpec = tween(dur),
        label = "solCheckBg",
    )
    val borderState = animateColorAsState(
        targetValue = if (checked) solid.container.copy(alpha = 0f) else g.borderStrong.copy(alpha = if (g.dark) 0.84f else 0.74f),
        animationSpec = tween(dur),
        label = "solCheckBorder",
    )
    val markScaleState = animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = if (reducedMotion) tween(0) else spring(dampingRatio = 0.82f, stiffness = 860f),
        label = "solCheckMark",
    )
    Box(
        modifier = modifier
            .size(SolControlSpec.ChoiceVisualSize)
            .alpha(if (enabled) 1f else 0.44f)
            .solAnimatedSurface(shape = d.microShape, backgroundColor = bgState, borderColor = borderState, borderWidth = 1.5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = GaliaisIcons.Check,
            contentDescription = null,
            tint = solid.content,
            modifier = Modifier
                .size(SolControlSpec.CheckboxIconSize)
                .graphicsLayer {
                    val s = markScaleState.value
                    scaleX = s
                    scaleY = s
                    alpha = s.coerceIn(0f, 1f)
                },
        )
    }
}

/** 语义复选框（对标 Base UI `Checkbox`）：单一精修内核 + 单行标签与辅助说明，整行触控无障碍。 */
@Composable
fun SolCheckbox(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    description: String? = null,
    enabled: Boolean = true,
    tone: SolTone = SolTone.Accent,
) {
    val g = G
    val d = D
    val haptics = rememberSolbraidHaptics()
    val interaction = remember { MutableInteractionSource() }

    Row(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.50f)
            .solPressScale(interaction, enabled = enabled, pressedScale = 0.97f)
            .clip(d.controlShape)
            .semantics { if (!enabled) disabled() }
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Checkbox,
                interactionSource = interaction,
                indication = null,
                onValueChange = { next ->
                    haptics.clockTick()
                    onCheckedChange(next)
                },
            )
            .padding(vertical = 4.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(SolSpacing.Sm),
    ) {
        SolCheckboxVisual(checked = checked, enabled = enabled, tone = tone)
        if (!label.isNullOrBlank()) {
            Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                SolSingleLineText(
                    text = label,
                    color = g.ink,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                )
                if (!description.isNullOrBlank()) {
                    SolSingleLineText(
                        text = description,
                        color = g.inkMuted,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
}

/** 全站唯一单选框视觉内核（单 Canvas 零重组绘制：18dp 圆环 + 7dp 反白中心点），由 [SolRadio] 与 `GaliaisRadio` 共用。 */
@Composable
fun SolRadioVisual(
    selected: Boolean,
    enabled: Boolean = true,
    tone: SolTone = SolTone.Accent,
    modifier: Modifier = Modifier,
) {
    val g = G
    val reducedMotion = LocalReducedMotion.current
    val solid = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Solid, enabled = enabled)
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val fillState = animateColorAsState(
        targetValue = if (selected) solid.container else solid.container.copy(alpha = 0f),
        animationSpec = tween(dur),
        label = "solRadioFill",
    )
    val borderState = animateColorAsState(
        targetValue = if (selected) solid.container.copy(alpha = 0f) else g.borderStrong.copy(alpha = if (g.dark) 0.84f else 0.74f),
        animationSpec = tween(dur),
        label = "solRadioBorder",
    )
    val dotScaleState = animateFloatAsState(
        targetValue = if (selected) 1f else 0f,
        animationSpec = if (reducedMotion) tween(0) else spring(dampingRatio = 0.82f, stiffness = 860f),
        label = "solRadioDot",
    )
    Canvas(
        modifier = modifier
            .size(SolControlSpec.ChoiceVisualSize)
            .alpha(if (enabled) 1f else 0.44f),
    ) {
        val radius = size.minDimension / 2f
        val fill = fillState.value
        if (fill.alpha > 0f) {
            drawCircle(color = fill, radius = radius)
        }
        val border = borderState.value
        if (border.alpha > 0f) {
            val bw = 1.5.dp.toPx()
            drawCircle(
                color = border,
                radius = (radius - bw / 2f).coerceAtLeast(0f),
                style = Stroke(width = bw),
            )
        }
        val dotScale = dotScaleState.value
        if (dotScale > 0.02f) {
            drawCircle(
                color = solid.content,
                radius = (SolControlSpec.RadioInnerDotSize.toPx() / 2f) * dotScale,
            )
        }
    }
}

/** 语义单选框（对标 Base UI `RadioGroup` 项）：单一精修内核 + 触觉刻度 + 整行触控。 */
@Composable
fun SolRadio(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    enabled: Boolean = true,
    tone: SolTone = SolTone.Accent,
) {
    val g = G
    val d = D
    val haptics = rememberSolbraidHaptics()
    val interaction = remember { MutableInteractionSource() }

    Row(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.50f)
            .solPressScale(interaction, enabled = enabled, pressedScale = 0.97f)
            .clip(d.controlShape)
            .semantics {
                this.selected = selected
                if (!enabled) disabled()
            }
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                interactionSource = interaction,
                indication = null,
                onClick = {
                    haptics.segmentTick()
                    onClick()
                },
            )
            .padding(vertical = 4.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(SolSpacing.Sm),
    ) {
        SolRadioVisual(selected = selected, enabled = enabled, tone = tone)
        if (!label.isNullOrBlank()) {
            SolSingleLineText(
                text = label,
                color = g.ink,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            )
        }
    }
}

@Immutable
data class SolSegmentItem<T>(
    val value: T,
    val label: String,
    val icon: ImageVector? = null,
    val badge: String? = null,
)

/** 抗挤压分段控制器（对标 Base UI `ToggleGroup` + shadcn `Tabs`）：等宽态采用零子组合滑动指示器，滚动态采用零重组表面渐变。 */
@Composable
fun <T> SolSegmentedControl(
    items: List<SolSegmentItem<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    scrollable: Boolean = false,
) {
    if (items.isEmpty()) return
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberSolbraidHaptics()
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val outerShape = d.segmentedShape
    val innerShape = d.segmentedInnerShape
    val innerRadius = d.segmentedInnerRadius
    val segTokens = resolveSolSegmentedTokens(g, d)
    val activeBg = segTokens.activeBg
    val activeBorder = segTokens.activeBorder
    val gap = SolControlSpec.SegmentedItemGap

    if (!scrollable) {
        val selectedIndex = items.indexOfFirst { it.value == selected }
        val animatedIndexState = animateFloatAsState(
            targetValue = selectedIndex.coerceAtLeast(0).toFloat(),
            animationSpec = if (reducedMotion) tween(0) else spring(dampingRatio = 0.92f, stiffness = 780f),
            label = "solSegIdx",
        )
        Row(
            modifier = modifier
                .fillMaxWidth()
                .clip(outerShape)
                .background(segTokens.trackBg)
                .border(d.hairline, segTokens.trackBorder, outerShape)
                .padding(SolControlSpec.SegmentedTrackPadding)
                .drawBehind {
                    if (selectedIndex >= 0 && size.width > 0f && size.height > 0f) {
                        val (leftPx, slotW) = computeSlidingIndicatorBoundsPx(
                            containerWidthPx = size.width,
                            slotCount = items.size,
                            gapPx = gap.toPx(),
                            animatedIndex = animatedIndexState.value,
                        )
                        if (slotW > 0f) {
                            val rPx = innerRadius.toPx().coerceAtMost(minOf(slotW, size.height) / 2f)
                            val cr = CornerRadius(rPx, rPx)
                            val tl = Offset(leftPx, 0f)
                            val sz = Size(slotW, size.height)
                            drawRoundRect(color = activeBg, topLeft = tl, size = sz, cornerRadius = cr)
                            if (activeBorder.alpha > 0f) {
                                drawRoundRect(color = activeBorder, topLeft = tl, size = sz, cornerRadius = cr, style = Stroke(width = d.hairline.toPx()))
                            }
                        }
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(gap),
        ) {
            items.forEach { item ->
                val isSelected = item.value == selected
                val fgState = animateColorAsState(if (isSelected) segTokens.activeFg else segTokens.inactiveFg, tween(dur), label = "solSegFg")
                val badgeFgState = animateColorAsState(if (isSelected) g.accent else g.inkSubtle, tween(dur), label = "solSegBadge")
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = SolControlSpec.SegmentedItemHeight)
                        .clip(innerShape)
                        .semantics { this.selected = isSelected }
                        .selectable(
                            selected = isSelected,
                            role = Role.Tab,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {
                                if (!isSelected) {
                                    haptics.segmentTick()
                                    onSelect(item.value)
                                }
                            },
                        )
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                ) {
                    if (item.icon != null) {
                        Icon(item.icon, contentDescription = null, tint = fgState.value, modifier = Modifier.size(14.dp))
                    }
                    SolAnimatedSingleLineText(
                        text = item.label,
                        colorState = fgState,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    if (!item.badge.isNullOrBlank()) {
                        SolAnimatedSingleLineText(
                            text = item.badge,
                            colorState = badgeFgState,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            tabularNumbers = true,
                        )
                    }
                }
            }
        }
        return
    }

    val scrollSelectedIndex = items.indexOfFirst { it.value == selected }
    val scrollAnimatedIndex = animateFloatAsState(
        targetValue = scrollSelectedIndex.coerceAtLeast(0).toFloat(),
        animationSpec = if (reducedMotion) tween(0) else spring(dampingRatio = 0.92f, stiffness = 780f),
        label = "solSegScrollIdx",
    )
    val scrollGeom = remember { SolVariableTabGeometry() }

    Layout(
        modifier = modifier
            .clip(outerShape)
            .background(segTokens.trackBg)
            .border(d.hairline, segTokens.trackBorder, outerShape)
            .padding(SolControlSpec.SegmentedTrackPadding)
            .horizontalScroll(rememberScrollState())
            .drawBehind {
                if (scrollSelectedIndex >= 0 && size.width > 0f && size.height > 0f) {
                    val (leftPx, slotW) = computeVariableSlidingIndicatorBoundsPx(
                        itemLeftsPx = scrollGeom.lefts,
                        itemWidthsPx = scrollGeom.widths,
                        animatedIndex = scrollAnimatedIndex.value,
                    )
                    if (slotW > 0f) {
                        val rPx = innerRadius.toPx().coerceAtMost(minOf(slotW, size.height) / 2f)
                        val cr = CornerRadius(rPx, rPx)
                        val tl = Offset(leftPx, 0f)
                        val sz = Size(slotW, size.height)
                        drawRoundRect(color = activeBg, topLeft = tl, size = sz, cornerRadius = cr)
                        if (activeBorder.alpha > 0f) {
                            drawRoundRect(color = activeBorder, topLeft = tl, size = sz, cornerRadius = cr, style = Stroke(width = d.hairline.toPx()))
                        }
                    }
                }
            },
        content = {
            items.forEach { item ->
                val isSelected = item.value == selected
                val fgState = animateColorAsState(if (isSelected) segTokens.activeFg else segTokens.inactiveFg, tween(dur), label = "solSegScrollFg")
                val badgeFgState = animateColorAsState(if (isSelected) g.accent else g.inkSubtle, tween(dur), label = "solSegScrollBadge")
                Row(
                    modifier = Modifier
                        .defaultMinSize(minHeight = SolControlSpec.SegmentedItemHeight)
                        .clip(innerShape)
                        .semantics { this.selected = isSelected }
                        .selectable(
                            selected = isSelected,
                            role = Role.Tab,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {
                                if (!isSelected) {
                                    haptics.segmentTick()
                                    onSelect(item.value)
                                }
                            },
                        )
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                ) {
                    if (item.icon != null) {
                        Icon(item.icon, contentDescription = null, tint = fgState.value, modifier = Modifier.size(14.dp))
                    }
                    SolAnimatedSingleLineText(
                        text = item.label,
                        colorState = fgState,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    if (!item.badge.isNullOrBlank()) {
                        SolAnimatedSingleLineText(
                            text = item.badge,
                            colorState = badgeFgState,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            tabularNumbers = true,
                        )
                    }
                }
            }
        },
    ) { measurables, constraints ->
        val gapPx = gap.roundToPx()
        val loose = constraints.copy(minWidth = 0, maxWidth = Constraints.Infinity, minHeight = 0)
        val placeables = measurables.map { it.measure(loose) }
        val count = placeables.size
        val rowH = placeables.maxOfOrNull { it.height } ?: 0
        val lefts = if (scrollGeom.lefts.size == count) scrollGeom.lefts else FloatArray(count).also { scrollGeom.lefts = it }
        val widths = if (scrollGeom.widths.size == count) scrollGeom.widths else FloatArray(count).also { scrollGeom.widths = it }
        var x = 0
        for (i in 0 until count) {
            lefts[i] = x.toFloat()
            widths[i] = placeables[i].width.toFloat()
            x += placeables[i].width
            if (i < count - 1) x += gapPx
        }
        layout(x.coerceAtLeast(constraints.minWidth), rowH) {
            for (i in 0 until count) {
                val p = placeables[i]
                p.placeRelative(lefts[i].roundToInt(), (rowH - p.height) / 2)
            }
        }
    }
}

private class SolVariableTabGeometry {
    var lefts = FloatArray(0)
    var widths = FloatArray(0)
}

/** 轻量横向滚动底线标签栏（对标 shadcn `Tabs` / Base UI `Tabs`）：固定字重 + 单一弹簧滑动底线，切换零残影零跳动。 */
@Composable
fun <T> SolTabs(
    items: List<SolSegmentItem<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val g = G
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberSolbraidHaptics()
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val selectedIndex = items.indexOfFirst { it.value == selected }
    val animatedIndex = animateFloatAsState(
        targetValue = selectedIndex.coerceAtLeast(0).toFloat(),
        animationSpec = if (reducedMotion) tween(0) else spring(dampingRatio = 0.92f, stiffness = 780f),
        label = "solTabSliderIdx",
    )
    val tabGeom = remember { SolVariableTabGeometry() }
    val gap = 4.dp

    Column(modifier = modifier.fillMaxWidth()) {
        Layout(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .drawBehind {
                    if (selectedIndex >= 0 && size.width > 0f && size.height > 0f) {
                        val (leftPx, slotW) = computeVariableSlidingIndicatorBoundsPx(
                            itemLeftsPx = tabGeom.lefts,
                            itemWidthsPx = tabGeom.widths,
                            animatedIndex = animatedIndex.value,
                        )
                        if (slotW > 0f) {
                            val barH = 2.dp.toPx()
                            val barW = (slotW - 16.dp.toPx()).coerceIn(20.dp.toPx().coerceAtMost(slotW), slotW)
                            val barX = leftPx + (slotW - barW) / 2f
                            drawRoundRect(
                                color = g.accent,
                                topLeft = Offset(barX, size.height - barH),
                                size = Size(barW, barH),
                                cornerRadius = CornerRadius(barH / 2f, barH / 2f),
                            )
                        }
                    }
                },
            content = {
                items.forEach { item ->
                    val isSelected = item.value == selected
                    val fg by animateColorAsState(if (isSelected) g.ink else g.inkMuted, tween(dur), label = "solTabFg")
                    val iconTint by animateColorAsState(if (isSelected) g.accent else g.inkMuted, tween(dur), label = "solTabIcon")
                    Row(
                        modifier = Modifier
                            .semantics { this.selected = isSelected }
                            .selectable(
                                selected = isSelected,
                                role = Role.Tab,
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {
                                    if (!isSelected) {
                                        haptics.segmentTick()
                                        onSelect(item.value)
                                    }
                                },
                            )
                            .padding(horizontal = 10.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        if (item.icon != null) {
                            Icon(item.icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(14.dp))
                        }
                        SolSingleLineText(
                            text = item.label,
                            color = fg,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        if (!item.badge.isNullOrBlank()) {
                            SolBadge(
                                text = item.badge,
                                tone = if (isSelected) SolTone.Accent else SolTone.Neutral,
                                tabularNumbers = true,
                            )
                        }
                    }
                }
            },
        ) { measurables, constraints ->
            val gapPx = gap.roundToPx()
            val loose = constraints.copy(minWidth = 0, maxWidth = Constraints.Infinity, minHeight = 0)
            val placeables = measurables.map { it.measure(loose) }
            val count = placeables.size
            val rowH = placeables.maxOfOrNull { it.height } ?: 0
            val lefts = if (tabGeom.lefts.size == count) tabGeom.lefts else FloatArray(count).also { tabGeom.lefts = it }
            val widths = if (tabGeom.widths.size == count) tabGeom.widths else FloatArray(count).also { tabGeom.widths = it }
            var x = 0
            for (i in 0 until count) {
                lefts[i] = x.toFloat()
                widths[i] = placeables[i].width.toFloat()
                x += placeables[i].width
                if (i < count - 1) x += gapPx
            }
            layout(x.coerceAtLeast(constraints.minWidth), rowH) {
                for (i in 0 until count) {
                    val p = placeables[i]
                    p.placeRelative(lefts[i].roundToInt(), (rowH - p.height) / 2)
                }
            }
        }
        Hairline()
    }
}

@Immutable
data class SolStepItem(
    val id: String,
    val title: String,
    val subtitle: String = "",
)

/** 多步进度指示器（对标 Cilo `Stepper` + beUI `Adaptive Stepper`）：自动处理完成/当前/失败/待办状态。 */
@Composable
fun SolStepper(
    steps: List<SolStepItem>,
    activeIndex: Int,
    modifier: Modifier = Modifier,
    failed: Boolean = false,
    onStepClick: ((Int, SolStepItem) -> Unit)? = null,
) {
    if (steps.isEmpty()) return
    val g = G
    val d = D
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(d.space(SolSpacing.Xs)),
    ) {
        steps.forEachIndexed { idx, step ->
            val status = resolveSolStepStatus(idx, activeIndex, failed)
            val tone = solStatusTone(status)
            val colors = rememberSolToneColors(tone = tone, variant = if (status == SolStatusKind.Pending) SolButtonVariant.Outline else SolButtonVariant.Tonal)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(d.shape(10.dp))
                    .let { if (onStepClick != null) it.clickable(role = Role.Button) { onStepClick(idx, step) } else it }
                    .padding(horizontal = 6.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(SolSpacing.Sm),
            ) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(colors.container)
                        .let { m -> colors.border?.let { m.border(d.hairline, it, CircleShape) } ?: m },
                    contentAlignment = Alignment.Center,
                ) {
                    if (status == SolStatusKind.Completed) {
                        Icon(GaliaisIcons.Check, contentDescription = null, tint = colors.content, modifier = Modifier.size(12.dp))
                    } else if (status == SolStatusKind.Failed) {
                        Icon(GaliaisIcons.Close, contentDescription = null, tint = colors.content, modifier = Modifier.size(12.dp))
                    } else {
                        SolSingleLineText(
                            text = "${idx + 1}",
                            color = colors.content,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            tabularNumbers = true,
                        )
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    SolSingleLineText(
                        text = step.title,
                        color = if (status == SolStatusKind.Pending) g.inkMuted else g.ink,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (idx == activeIndex) FontWeight.SemiBold else FontWeight.Medium,
                    )
                    if (step.subtitle.isNotBlank()) {
                        SolSingleLineText(
                            text = step.subtitle,
                            color = g.inkSubtle,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
        }
    }
}

/** 横向可滚路径面包屑（对标 shadcn `Breadcrumb` + beUI `Animated Breadcrumb`），自动折叠超长层级。 */
@Composable
fun SolBreadcrumb(
    segments: List<String>,
    onSelect: (index: Int, segment: String) -> Unit,
    modifier: Modifier = Modifier,
    maxVisible: Int = 5,
) {
    val entries = remember(segments, maxVisible) { resolveSolBreadcrumbEntries(segments, maxVisible) }
    if (entries.isEmpty()) return
    val g = G
    val d = D
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        entries.forEachIndexed { idx, entry ->
            val isLast = idx == entries.lastIndex
            val clickable = !isLast && !entry.isEllipsis
            Box(
                modifier = Modifier
                    .clip(d.shape(6.dp))
                    .let { if (clickable) it.clickable(role = Role.Button) { onSelect(entry.originalIndex, entry.label) } else it }
                    .padding(horizontal = 5.dp, vertical = 3.dp),
            ) {
                SolSingleLineText(
                    text = entry.label,
                    color = if (isLast) g.ink else g.inkMuted,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = if (isLast) FontWeight.SemiBold else FontWeight.Medium,
                )
            }
            if (!isLast) {
                Icon(
                    imageVector = GaliaisIcons.ChevronRight,
                    contentDescription = null,
                    tint = g.inkSubtle,
                    modifier = Modifier.size(11.dp),
                )
            }
        }
    }
}

@Immutable
data class SolMenuAction(
    val id: String,
    val label: String,
    val icon: ImageVector? = null,
    val shortcut: String? = null,
    val tone: SolTone = SolTone.Neutral,
    val checked: Boolean = false,
    val enabled: Boolean = true,
    val dividerBefore: Boolean = false,
    val onClick: () -> Unit,
)

/** 结构化语义弹出菜单（基于 [SolPopover]，对标 Base UI `Menu` / shadcn `DropdownMenu`）。 */
@Composable
fun SolMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    items: List<SolMenuAction>,
    modifier: Modifier = Modifier,
    alignment: Alignment = Alignment.TopEnd,
    offset: IntOffset = IntOffset(0, 0),
) {
    val g = G
    val d = D
    val haptics = rememberSolbraidHaptics()
    SolPopover(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        alignment = alignment,
        offset = offset,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(SolControlSpec.MenuContainerPadding),
            verticalArrangement = Arrangement.spacedBy(SolControlSpec.MenuItemGap),
        ) {
            items.forEach { item ->
                if (item.dividerBefore) {
                    Hairline(Modifier.padding(horizontal = 10.dp, vertical = 3.dp))
                }
                val fg = when {
                    !item.enabled -> g.inkSubtle
                    item.tone == SolTone.Danger -> g.danger
                    item.tone == SolTone.Accent -> g.accent
                    else -> g.ink
                }
                val interaction = remember { MutableInteractionSource() }
                val pressed by interaction.collectIsPressedAsState()
                val pressedBg = if (item.tone == SolTone.Danger) g.dangerTint.copy(alpha = 0.65f) else g.surfaceSubtle.copy(alpha = 0.84f)
                val rowBgState = animateColorAsState(
                    targetValue = if (item.enabled && pressed) pressedBg else g.surfaceSubtle.copy(alpha = 0f),
                    animationSpec = tween(SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, LocalReducedMotion.current)),
                    label = "solMenuRowBg",
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = SolControlSpec.MenuRowMinHeight)
                        .alpha(if (item.enabled) 1f else 0.50f)
                        .solAnimatedSurface(shape = d.menuRowShape, backgroundColor = rowBgState)
                        .clickable(
                            enabled = item.enabled,
                            interactionSource = interaction,
                            indication = null,
                            role = Role.Button,
                        ) {
                            if (item.tone == SolTone.Danger) haptics.reject() else haptics.clockTick()
                            onDismissRequest()
                            item.onClick()
                        }
                        .padding(horizontal = SolControlSpec.MenuRowHorizontalPadding, vertical = SolControlSpec.MenuRowVerticalPadding),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                ) {
                    if (item.icon != null) {
                        Box(Modifier.size(SolControlSpec.MenuIconSlotSize), contentAlignment = Alignment.Center) {
                            Icon(item.icon, contentDescription = null, tint = if (item.tone == SolTone.Neutral && !item.checked) g.inkMuted else fg, modifier = Modifier.size(SolControlSpec.MenuIconSize))
                        }
                    }
                    SolSingleLineText(
                        text = item.label,
                        color = fg,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (item.checked) FontWeight.SemiBold else FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                    )
                    if (!item.shortcut.isNullOrBlank()) {
                        SolKbd(keys = item.shortcut)
                    }
                    if (item.checked) {
                        Icon(GaliaisIcons.Check, contentDescription = "已选中", tint = g.accent, modifier = Modifier.size(15.dp))
                    }
                }
            }
        }
    }
}
