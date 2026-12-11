package com.galiais.agent.ui.ds

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.CardGroupPos
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.LocalFlatCardContext
import com.galiais.agent.ui.LocalReducedMotion
import com.galiais.agent.ui.StatusProgressArc
import com.galiais.agent.ui.rememberSolbraidHaptics
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Solbraid 内置组件库 Layer 2（核心交互与表面组件）：
 * 吸收 shadcn/ui 变体矩阵、Base UI 状态语义与 beUI 触控反馈，全员遵循单行防挤压与减弱动效规范。
 */

/** 语义表面容器：自动适配宿主 7 维外观与 `LocalFlatCardContext` 嵌套降级，杜绝杂乱投影。 */
@Composable
fun SolSurface(
    modifier: Modifier = Modifier,
    role: SolSurfaceRole = SolSurfaceRole.Card,
    shape: Shape? = null,
    groupPosition: CardGroupPos = CardGroupPos.SINGLE,
    borderColor: Color = Color.Unspecified,
    flat: Boolean = LocalFlatCardContext.current,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val g = G
    val d = D
    val resolvedShape = shape ?: when (role) {
        SolSurfaceRole.Code -> d.codeShape
        SolSurfaceRole.Card -> d.cardShapeFor(groupPosition)
        else -> d.cardShape
    }
    val bg = when (role) {
        SolSurfaceRole.Canvas -> g.canvas
        SolSurfaceRole.Code -> g.codeBg
        SolSurfaceRole.Subtle -> g.surfaceSubtle
        SolSurfaceRole.Filled -> g.surfaceFilled
        SolSurfaceRole.Elevated -> if (g.dark) g.surfaceElevated else Color.White
        SolSurfaceRole.Card -> when {
            flat -> if (d.cardStyle == "filled" || d.cardStyle == "grouped_expressive") g.surfaceFilled
            else lerp(g.surface, g.surfaceSubtle, if (g.dark) 0.40f else 0.35f)
            d.cardStyle == "filled" || d.cardStyle == "grouped_expressive" -> g.surfaceFilled
            d.cardStyle == "outlined" -> g.canvas
            d.cardStyle == "elevated" -> if (g.dark) g.surfaceElevated else Color.White
            else -> g.surface
        }
    }
    val resolvedBorder: Color? = when {
        borderColor != Color.Unspecified -> borderColor
        role == SolSurfaceRole.Canvas -> null
        role == SolSurfaceRole.Code -> g.codeBorder
        role == SolSurfaceRole.Subtle -> g.border.copy(alpha = if (g.dark) 0.62f else 0.56f)
        role == SolSurfaceRole.Filled && d.cardStyle == "filled" -> null
        d.cardStyle == "hardware_tactile" -> g.borderStrong
        flat -> g.border.copy(alpha = if (g.dark) 0.78f else 0.72f)
        else -> g.border.copy(alpha = if (g.dark) 0.86f else 0.80f)
    }
    val strokeWidth = if (d.cardStyle == "hardware_tactile") 1.25.dp else d.borderWidth
    Surface(
        modifier = modifier,
        shape = resolvedShape,
        color = bg,
        border = resolvedBorder?.let { BorderStroke(strokeWidth, it) },
        shadowElevation = 0.dp,
        tonalElevation = 0.dp,
    ) {
        CompositionLocalProvider(LocalFlatCardContext provides true) {
            Column(
                modifier = Modifier.padding(contentPadding),
                content = content,
            )
        }
    }
}

/** 统一变体按钮（`SolButtonVariant × SolSize × SolTone`）：强制单行不竖排、自带触觉与减弱动效适配。 */
@Composable
fun SolButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: SolButtonVariant = SolButtonVariant.Solid,
    tone: SolTone = SolTone.Accent,
    size: SolSize = SolSize.Md,
    leadingIcon: ImageVector? = null,
    trailingIcon: ImageVector? = null,
    enabled: Boolean = true,
    loading: Boolean = false,
    hapticFeedback: Boolean = true,
    shape: Shape? = null,
) {
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberSolbraidHaptics()
    val interactive = enabled && !loading
    val resolvedTone = rememberSolToneColors(tone = tone, variant = variant, enabled = enabled)
    val resolvedShape = shape ?: if (size == SolSize.Xs || size == SolSize.Sm) d.chipShape else d.buttonShape

    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val colorDur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val bgState = animateColorAsState(
        targetValue = if (interactive && pressed) resolvedTone.pressedContainer else resolvedTone.container,
        animationSpec = tween(colorDur),
        label = "solBtnBg",
    )
    val borderState = animateColorAsState(
        targetValue = resolvedTone.border ?: g.border.copy(alpha = 0f),
        animationSpec = tween(colorDur),
        label = "solBtnBorder",
    )
    val fgState = animateColorAsState(
        targetValue = resolvedTone.content,
        animationSpec = tween(colorDur),
        label = "solBtnFg",
    )
    val textStyle = when (size) {
        SolSize.Xs -> MaterialTheme.typography.labelSmall
        SolSize.Sm, SolSize.Md -> MaterialTheme.typography.labelMedium
        SolSize.Lg -> MaterialTheme.typography.labelLarge
    }

    Row(
        modifier = modifier
            .solPressScale(interaction, enabled = interactive, pressedScale = if (size == SolSize.Lg) 0.97f else 0.955f)
            .defaultMinSize(minHeight = d.space(size.minHeight).coerceAtLeast(size.minHeight - 2.dp))
            .alpha(if (enabled) 1f else 0.54f)
            .solAnimatedSurface(shape = resolvedShape, backgroundColor = bgState, borderColor = borderState, borderWidth = d.hairline)
            .semantics {
                if (!enabled) disabled()
                if (loading) stateDescription = "处理中"
            }
            .clickable(
                enabled = interactive,
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = {
                    if (hapticFeedback) {
                        if (tone == SolTone.Danger) haptics.reject() else haptics.confirm()
                    }
                    onClick()
                },
            )
            .padding(horizontal = d.space(size.horizontalPadding), vertical = size.verticalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(size.contentGap, Alignment.CenterHorizontally),
    ) {
        if (loading) {
            StatusProgressArc(
                color = fgState.value,
                size = size.iconSize,
                strokeWidth = 1.7.dp,
            )
        } else if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = fgState.value,
                modifier = Modifier.size(size.iconSize),
            )
        }
        SolAnimatedSingleLineText(
            text = text,
            colorState = fgState,
            style = textStyle,
            fontWeight = FontWeight.SemiBold,
        )
        if (!loading && trailingIcon != null) {
            Icon(
                imageVector = trailingIcon,
                contentDescription = null,
                tint = fgState.value,
                modifier = Modifier.size(size.iconSize),
            )
        }
    }
}

/** 语义图标按钮：强制触控下限、无障碍 `contentDescription` 与统一按压微反馈。 */
@Composable
fun SolIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: SolButtonVariant = SolButtonVariant.Ghost,
    tone: SolTone = SolTone.Neutral,
    size: SolSize = SolSize.Md,
    enabled: Boolean = true,
    hapticFeedback: Boolean = false,
    shape: Shape? = null,
) {
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberSolbraidHaptics()
    val resolvedTone = rememberSolToneColors(tone = tone, variant = variant, enabled = enabled)
    val resolvedShape = shape ?: d.chipShape
    val boxSize = when (size) {
        SolSize.Xs -> 28.dp
        SolSize.Sm -> 34.dp
        SolSize.Md -> SolTouchTargets.IconButtonSize
        SolSize.Lg -> 46.dp
    }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val colorDur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val bgState = animateColorAsState(
        targetValue = if (enabled && pressed) resolvedTone.pressedContainer else resolvedTone.container,
        animationSpec = tween(colorDur),
        label = "solIconBtnBg",
    )
    val borderState = animateColorAsState(
        targetValue = resolvedTone.border ?: g.border.copy(alpha = 0f),
        animationSpec = tween(colorDur),
        label = "solIconBtnBorder",
    )
    val fg by animateColorAsState(
        targetValue = resolvedTone.content,
        animationSpec = tween(colorDur),
        label = "solIconBtnFg",
    )

    Box(
        modifier = modifier
            .solPressScale(interaction, enabled = enabled, pressedScale = 0.93f)
            .size(boxSize)
            .alpha(if (enabled) 1f else 0.50f)
            .solAnimatedSurface(shape = resolvedShape, backgroundColor = bgState, borderColor = borderState, borderWidth = d.hairline)
            .semantics {
                this.contentDescription = contentDescription
                if (!enabled) disabled()
            }
            .clickable(
                enabled = enabled,
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = {
                    if (hapticFeedback) haptics.clockTick()
                    onClick()
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = fg,
            modifier = Modifier.size(size.iconSize + 2.dp),
        )
    }
}

/**
 * 通用长按防误触按钮（吸收 beUI `Hold Action Button` + Inspora `Hold to Delete`）：
 * - 轻按（`< spec.holdDurationMs` 松手）：触发可选 [onTap]（如暂停或弹出长按提示）；
 * - 长按满 [SolHoldSpec.holdDurationMs]：按压底轨从左至右平滑填充，每秒给触觉节拍，满时立即触发 [onHoldComplete]；
 * - 拖离控件范围：立即复位取消，不触发任何动作；
 * - 内置 TalkBack [CustomAccessibilityAction] 保障无障碍可用性。
 */
@Composable
fun SolHoldActionButton(
    text: String,
    holdingText: String = text,
    onHoldComplete: () -> Unit,
    modifier: Modifier = Modifier,
    onTap: (() -> Unit)? = null,
    onProgressChange: ((Float) -> Unit)? = null,
    icon: ImageVector? = null,
    tone: SolTone = SolTone.Danger,
    size: SolSize = SolSize.Md,
    spec: SolHoldSpec = SolHoldSpec(),
    enabled: Boolean = true,
    accessibilityHoldLabel: String = text,
) {
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberSolbraidHaptics()
    val scope = rememberCoroutineScope()
    val latestOnHold by rememberUpdatedState(onHoldComplete)
    val latestOnTap by rememberUpdatedState(onTap)
    val latestOnProgress by rememberUpdatedState(onProgressChange)
    val latestEnabled by rememberUpdatedState(enabled)

    val tonalColors = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Tonal, enabled = enabled)
    val solidColors = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Solid, enabled = enabled)
    val shape = if (size == SolSize.Xs || size == SolSize.Sm) d.chipShape else d.buttonShape

    var progress by remember { mutableFloatStateOf(0f) }
    var holding by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose { latestOnProgress?.invoke(0f) }
    }

    val activeFg = if (progress > 0.55f) solidColors.content else tonalColors.content
    val textStyle = when (size) {
        SolSize.Xs -> MaterialTheme.typography.labelSmall
        SolSize.Sm, SolSize.Md -> MaterialTheme.typography.labelMedium
        SolSize.Lg -> MaterialTheme.typography.labelLarge
    }

    Box(
        modifier = modifier
            .defaultMinSize(minHeight = d.space(size.minHeight).coerceAtLeast(size.minHeight - 2.dp))
            .alpha(if (enabled) 1f else 0.52f)
            .clip(shape)
            .background(tonalColors.container)
            .let { mod ->
                val border = tonalColors.border
                if (border != null) mod.border(d.hairline, border, shape) else mod
            }
            .semantics(mergeDescendants = true) {
                role = Role.Button
                if (!enabled) disabled()
                stateDescription = if (holding) "长按确认中 ${(progress * 100).toInt()}%" else "轻按或长按确认"
                latestOnTap?.let { tap ->
                    onClick(label = text) {
                        if (latestEnabled) {
                            haptics.confirm()
                            tap()
                            true
                        } else {
                            false
                        }
                    }
                }
                customActions = listOf(
                    CustomAccessibilityAction(accessibilityHoldLabel) {
                        if (latestEnabled) {
                            haptics.reject()
                            latestOnHold()
                            true
                        } else {
                            false
                        }
                    },
                )
            }
            .pointerInput(spec, enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures(
                    onPress = {
                        holding = true
                        progress = 0f
                        latestOnProgress?.invoke(0f)
                        val startNs = System.nanoTime()
                        var completed = false
                        var lastTickBucket = 0L
                        val ticker = scope.launch {
                            while (true) {
                                delay(spec.frameStepMs)
                                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                                val frac = (elapsedMs.toFloat() / spec.holdDurationMs.toFloat()).coerceIn(0f, 1f)
                                progress = frac
                                latestOnProgress?.invoke(frac)
                                val bucket = elapsedMs / spec.tickIntervalMs
                                if (bucket > lastTickBucket && elapsedMs < spec.holdDurationMs) {
                                    lastTickBucket = bucket
                                    haptics.segmentTick()
                                }
                                if (elapsedMs >= spec.holdDurationMs) {
                                    completed = true
                                    haptics.reject()
                                    latestOnHold()
                                    break
                                }
                            }
                        }
                        val releasedInside = try {
                            tryAwaitRelease()
                        } finally {
                            ticker.cancel()
                            holding = false
                            progress = 0f
                            latestOnProgress?.invoke(0f)
                        }
                        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                        val outcome = resolveSolHoldOutcome(
                            heldMs = elapsedMs,
                            completedHold = completed,
                            releasedInside = releasedInside,
                            holdDurationMs = spec.holdDurationMs,
                        )
                        when (outcome) {
                            SolHoldOutcome.HOLD_COMPLETED -> if (!completed) {
                                haptics.reject()
                                latestOnHold()
                            }
                            SolHoldOutcome.TAP -> latestOnTap?.let { tap ->
                                haptics.confirm()
                                tap()
                            }
                            SolHoldOutcome.CANCELLED -> Unit
                        }
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        if (progress > 0f) {
            Canvas(Modifier.matchParentSize()) {
                val fillW = if (reducedMotion) this.size.width else this.size.width * progress
                drawRect(
                    color = solidColors.container.copy(alpha = if (reducedMotion) 0.25f + 0.65f * progress else 0.92f),
                    topLeft = Offset.Zero,
                    size = Size(fillW, this.size.height),
                )
            }
        }
        Row(
            modifier = Modifier.padding(horizontal = d.space(size.horizontalPadding), vertical = size.verticalPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(size.contentGap),
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = activeFg,
                    modifier = Modifier.size(size.iconSize),
                )
            }
            SolSingleLineText(
                text = if (holding) holdingText else text,
                color = activeFg,
                style = textStyle,
                fontWeight = FontWeight.SemiBold,
                tabularNumbers = true,
            )
        }
    }
}

/** 静态语义徽标（不可折行、自动对比度配对，支持可选前缀图标或状态点）。 */
@Composable
fun SolBadge(
    text: String,
    modifier: Modifier = Modifier,
    tone: SolTone = SolTone.Neutral,
    variant: SolButtonVariant = SolButtonVariant.Tonal,
    leadingIcon: ImageVector? = null,
    tabularNumbers: Boolean = false,
) {
    val d = D
    val resolved = rememberSolToneColors(tone = tone, variant = variant, enabled = true)
    val shape = d.microShape
    Row(
        modifier = modifier
            .clip(shape)
            .background(resolved.container)
            .let { mod ->
                val border = resolved.border
                if (border != null) mod.border(d.hairline, border, shape) else mod
            }
            .padding(horizontal = 7.dp, vertical = 2.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = resolved.content,
                modifier = Modifier.size(12.dp),
            )
        }
        SolSingleLineText(
            text = text,
            color = resolved.content,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            tabularNumbers = tabularNumbers,
        )
    }
}

/** 可交互紧凑动作/筛选芯片（强制单行防挤压，统一用于操作条、筛选栏与多选标签）。 */
@Composable
fun SolChip(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector? = null,
    selected: Boolean = false,
    tone: SolTone = if (selected) SolTone.Accent else SolTone.Neutral,
    size: SolSize = SolSize.Sm,
    enabled: Boolean = true,
    role: Role = Role.Button,
    tabularNumbers: Boolean = false,
) {
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val variant = if (selected) SolButtonVariant.Tonal else SolButtonVariant.Outline
    val resolved = rememberSolToneColors(tone = tone, variant = variant, enabled = enabled)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val bgState = animateColorAsState(
        targetValue = if (enabled && pressed) resolved.pressedContainer else resolved.container,
        animationSpec = tween(dur),
        label = "solChipBg",
    )
    val borderState = animateColorAsState(
        targetValue = resolved.border ?: g.border.copy(alpha = 0f),
        animationSpec = tween(dur),
        label = "solChipBorder",
    )
    val fgState = animateColorAsState(
        targetValue = resolved.content,
        animationSpec = tween(dur),
        label = "solChipFg",
    )
    val shape = d.chipShape
    val clickModifier = when (role) {
        Role.Checkbox, Role.Switch -> Modifier
            .semantics { if (!enabled) disabled() }
            .toggleable(
                value = selected,
                enabled = enabled,
                interactionSource = interaction,
                indication = null,
                role = role,
                onValueChange = { onClick() },
            )
        Role.Tab, Role.RadioButton -> Modifier
            .semantics {
                this.selected = selected
                if (!enabled) disabled()
            }
            .selectable(
                selected = selected,
                enabled = enabled,
                interactionSource = interaction,
                indication = null,
                role = role,
                onClick = onClick,
            )
        else -> Modifier
            .semantics { if (!enabled) disabled() }
            .clickable(
                enabled = enabled,
                interactionSource = interaction,
                indication = null,
                role = role,
                onClick = onClick,
            )
    }

    Row(
        modifier = modifier
            .solPressScale(interaction, enabled = enabled, pressedScale = 0.96f)
            .defaultMinSize(minHeight = size.minHeight.coerceAtMost(34.dp))
            .alpha(if (enabled) 1f else 0.52f)
            .solAnimatedSurface(shape = shape, backgroundColor = bgState, borderColor = borderState, borderWidth = d.hairline)
            .then(clickModifier)
            .padding(horizontal = size.horizontalPadding, vertical = size.verticalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(size.contentGap),
    ) {
        if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = fgState.value,
                modifier = Modifier.size(size.iconSize),
            )
        }
        SolAnimatedSingleLineText(
            text = text,
            colorState = fgState,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            tabularNumbers = tabularNumbers,
        )
    }
}

/**
 * 卡片专用抗挤压动作条：配合双行头部布局（标题行 + 动作条），
 * 默认支持平滑横向滚动，彻底避免窄屏或长统计数值把“复制”等按钮挤扁或截断。
 */
@Composable
fun SolActionStrip(
    modifier: Modifier = Modifier,
    wrap: Boolean = false,
    spacing: Dp = SolSpacing.Xs,
    content: @Composable RowScope.() -> Unit,
) {
    SolAdaptiveActionRow(
        modifier = modifier.fillMaxWidth(),
        wrap = wrap,
        spacing = spacing,
        content = content,
    )
}
