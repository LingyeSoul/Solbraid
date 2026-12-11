package com.galiais.agent.ui.ds

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.LocalReducedMotion
import com.galiais.agent.ui.Mono
import com.galiais.agent.ui.rememberSolbraidHaptics
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Solbraid 扩展包 A（Part 1）：表单、数值微调、OTP 验证码、可搜索组合选择与锚定浮层。
 * 吸收 Base UI `Field / Input / NumberField / OTPField / Combobox / Popover` 与 Cilo 架构。
 */

/** 纯函数数值步进并安全钳位到 `[min, max]`，避免浮点尾差与异常边界。 */
fun stepSolNumber(
    current: Double,
    deltaSteps: Int,
    min: Double = Double.NEGATIVE_INFINITY,
    max: Double = Double.POSITIVE_INFINITY,
    step: Double = 1.0,
): Double {
    val safeMin = if (min.isNaN()) Double.NEGATIVE_INFINITY else min
    val safeMax = if (max.isNaN()) Double.POSITIVE_INFINITY else max
    val lo = minOf(safeMin, safeMax)
    val hi = maxOf(safeMin, safeMax)
    val base = when {
        current.isFinite() -> current
        lo.isFinite() -> lo
        hi.isFinite() -> hi
        else -> 0.0
    }
    val safeStep = if (step > 0.0 && step.isFinite()) step else 1.0
    val raw = base + deltaSteps * safeStep
    val snapped = if (safeStep < 1.0) {
        val factor = 1.0 / safeStep
        val scaled = raw * factor
        if (scaled.isFinite()) scaled.roundToInt() / factor else raw
    } else {
        raw
    }
    return if (snapped.isNaN()) lo else snapped.coerceIn(lo, hi)
}

/** 纯函数清洗 OTP 验证码输入：默认仅保留数字并截断至指定位数。 */
fun sanitizeSolOtp(raw: String, length: Int, digitsOnly: Boolean = true): String {
    val safeLen = length.coerceIn(1, 12)
    val filtered = if (digitsOnly) raw.filter { it.isDigit() } else raw.filter { it.isLetterOrDigit() }
    return filtered.take(safeLen)
}

@Immutable
data class SolSelectOption(
    val id: String,
    val label: String,
    val description: String = "",
    val keywords: String = "",
    val badge: String? = null,
)

/** 纯函数过滤组合选择项（匹配标签、说明与关键字，忽略大小写）。 */
fun filterSolOptions(options: List<SolSelectOption>, query: String): List<SolSelectOption> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return options
    return options.filter { opt ->
        opt.label.lowercase().contains(q) ||
            opt.description.lowercase().contains(q) ||
            opt.keywords.lowercase().contains(q) ||
            opt.id.lowercase().contains(q)
    }
}

/** 统一表单字段框架（对标 Base UI `Field`）：标签 + 必填 `*` + 控件槽位 + 帮助/错误文案。 */
@Composable
fun SolField(
    label: String,
    modifier: Modifier = Modifier,
    required: Boolean = false,
    helperText: String? = null,
    errorText: String? = null,
    trailingLabel: @Composable (() -> Unit)? = null,
    control: @Composable () -> Unit,
) {
    val g = G
    val d = D
    Column(
        modifier = modifier
            .fillMaxWidth()
            .semantics {
                val err = errorText?.takeIf { it.isNotBlank() }
                if (err != null) error(err)
            },
        verticalArrangement = Arrangement.spacedBy(d.space(SolSpacing.Xs)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SolSpacing.Xs),
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                SolSingleLineText(
                    text = label,
                    color = if (!errorText.isNullOrBlank()) g.danger else g.ink,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (required) {
                    SolSingleLineText(
                        text = "*",
                        color = g.danger,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            trailingLabel?.invoke()
        }
        control()
        val message = errorText?.takeIf { it.isNotBlank() } ?: helperText?.takeIf { it.isNotBlank() }
        if (message != null) {
            Text(
                text = message,
                color = if (!errorText.isNullOrBlank()) g.danger else g.inkMuted,
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

/** 主题感知轻量输入框：支持前后图标、清除按钮、聚焦高亮描边、错误态与单/多行模式。 */
@Composable
fun SolTextInput(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    leadingIcon: ImageVector? = null,
    trailing: @Composable (() -> Unit)? = null,
    clearable: Boolean = false,
    enabled: Boolean = true,
    isError: Boolean = false,
    singleLine: Boolean = true,
    maxLines: Int = if (singleLine) 1 else 6,
    monospace: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
) {
    val g = G
    val d = D
    var focused by remember { mutableStateOf(false) }
    val shape = d.fieldShape
    val borderColor = when {
        isError -> g.danger
        focused -> g.accent
        else -> g.borderStrong.copy(alpha = if (g.dark) 0.72f else 0.78f)
    }
    val strokeW = if (focused || isError) d.borderFocused else d.borderWidth
    val textStyle = (if (monospace) MaterialTheme.typography.bodySmall.copy(fontFamily = Mono) else MaterialTheme.typography.bodyMedium)
        .copy(color = if (enabled) g.ink else g.inkSubtle)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = SolTouchTargets.StandardMinHeight)
            .alpha(if (enabled) 1f else 0.56f)
            .clip(shape)
            .background(if (g.dark) g.surfaceSubtle.copy(alpha = 0.72f) else g.surface)
            .border(strokeW, borderColor, shape)
            .padding(horizontal = d.space(11.dp), vertical = d.space(9.dp)),
        verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(SolSpacing.Sm),
    ) {
        if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = if (focused) g.accent else g.inkMuted,
                modifier = Modifier.size(16.dp),
            )
        }
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty() && placeholder.isNotEmpty()) {
                Text(
                    text = placeholder,
                    color = g.inkSubtle,
                    style = textStyle,
                    maxLines = if (singleLine) 1 else maxLines,
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                enabled = enabled,
                singleLine = singleLine,
                maxLines = maxLines,
                textStyle = textStyle,
                cursorBrush = SolidColor(g.accent),
                keyboardOptions = keyboardOptions,
                keyboardActions = keyboardActions,
                visualTransformation = visualTransformation,
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { focused = it.isFocused },
            )
        }
        if (clearable && enabled && value.isNotEmpty()) {
            SolIconButton(
                icon = GaliaisIcons.Close,
                contentDescription = "清空输入",
                onClick = { onValueChange("") },
                size = SolSize.Xs,
                variant = SolButtonVariant.Ghost,
            )
        }
        trailing?.invoke()
    }
}

/** 数值步进器（对标 Base UI / Cilo `Number Field`）：支持上下限钳位、等宽读数与触觉刻度。 */
@Composable
fun SolNumberField(
    value: Double,
    onValueChange: (Double) -> Unit,
    modifier: Modifier = Modifier,
    min: Double = 0.0,
    max: Double = 100.0,
    step: Double = 1.0,
    unit: String = "",
    enabled: Boolean = true,
    formatValue: (Double) -> String = { v ->
        if (!v.isFinite()) "0"
        else if (v % 1.0 == 0.0) v.toLong().toString()
        else String.format(Locale.US, "%.2f", v).trimEnd('0').trimEnd('.')
    },
) {
    val g = G
    val d = D
    val haptics = rememberSolbraidHaptics()
    val canDec = enabled && value > min + 1e-9
    val canInc = enabled && value < max - 1e-9
    val shape = d.fieldShape

    Row(
        modifier = modifier
            .defaultMinSize(minHeight = SolTouchTargets.StandardMinHeight)
            .clip(shape)
            .background(if (g.dark) g.surfaceSubtle.copy(alpha = 0.72f) else g.surface)
            .border(d.borderWidth, g.borderStrong.copy(alpha = 0.72f), shape)
            .padding(horizontal = 4.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(SolSpacing.Xs),
    ) {
        SolIconButton(
            icon = GaliaisIcons.MinusCircle,
            contentDescription = "减少",
            onClick = {
                haptics.segmentTick()
                onValueChange(stepSolNumber(value, -1, min, max, step))
            },
            enabled = canDec,
            size = SolSize.Sm,
            variant = SolButtonVariant.Ghost,
        )
        Box(
            modifier = Modifier
                .weight(1f, fill = false)
                .widthIn(min = 56.dp)
                .padding(horizontal = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            val display = buildString {
                append(formatValue(value))
                if (unit.isNotBlank()) {
                    append(" ")
                    append(unit)
                }
            }
            SolSingleLineText(
                text = display,
                color = if (enabled) g.ink else g.inkSubtle,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                tabularNumbers = true,
            )
        }
        SolIconButton(
            icon = GaliaisIcons.Add,
            contentDescription = "增加",
            onClick = {
                haptics.segmentTick()
                onValueChange(stepSolNumber(value, +1, min, max, step))
            },
            enabled = canInc,
            size = SolSize.Sm,
            variant = SolButtonVariant.Ghost,
        )
    }
}

/** 分格验证码输入框（对标 Base UI `OTP Field` / Rare UI `OTP Input`）：支持掩码与激活格高亮。 */
@Composable
fun SolOtpField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    length: Int = 6,
    digitsOnly: Boolean = true,
    masked: Boolean = false,
    enabled: Boolean = true,
    isError: Boolean = false,
) {
    val g = G
    val d = D
    val safeLen = length.coerceIn(4, 8)
    val sanitized = sanitizeSolOtp(value, safeLen, digitsOnly)
    var focused by remember { mutableStateOf(false) }

    BasicTextField(
        value = sanitized,
        onValueChange = { onValueChange(sanitizeSolOtp(it, safeLen, digitsOnly)) },
        enabled = enabled,
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (digitsOnly) KeyboardType.NumberPassword else KeyboardType.Ascii,
        ),
        modifier = modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .semantics { contentDescription = "验证码输入框，共 $safeLen 位" },
        decorationBox = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(SolSpacing.Xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (i in 0 until safeLen) {
                    val ch = sanitized.getOrNull(i)
                    val isActive = focused && (i == sanitized.length || (sanitized.length == safeLen && i == safeLen - 1))
                    val border = when {
                        isError -> g.danger
                        isActive -> g.accent
                        ch != null -> g.borderStrong
                        else -> g.border
                    }
                    val shape = d.shape(10.dp)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 44.dp)
                            .clip(shape)
                            .background(if (g.dark) g.surfaceSubtle else g.surface)
                            .border(if (isActive || isError) d.borderFocused else d.borderWidth, border, shape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = when {
                                ch == null -> ""
                                masked -> "•"
                                else -> ch.toString()
                            },
                            color = g.ink,
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontFamily = Mono,
                                fontWeight = FontWeight.SemiBold,
                                textAlign = TextAlign.Center,
                            ),
                            maxLines = 1,
                        )
                    }
                }
            }
        },
    )
}

/** 可搜索单选/多选组合框（对标 Base UI `Combobox` + affectUI `Tag Input`）：支持已选芯片条与实时过滤。 */
@Composable
fun SolCombobox(
    options: List<SolSelectOption>,
    selectedIds: Set<String>,
    onSelectionChange: (Set<String>) -> Unit,
    modifier: Modifier = Modifier,
    multiSelect: Boolean = false,
    placeholder: String = "搜索或选择…",
    emptyTitle: String = "未找到匹配项",
    maxListHeightDp: Int = 220,
) {
    val g = G
    val d = D
    val haptics = rememberSolbraidHaptics()
    var query by remember { mutableStateOf("") }
    val filtered = remember(options, query) { filterSolOptions(options, query) }
    val selectedOptions = remember(options, selectedIds) { options.filter { it.id in selectedIds } }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(d.space(SolSpacing.Sm)),
    ) {
        if (multiSelect && selectedOptions.isNotEmpty()) {
            SolActionStrip(wrap = true, spacing = SolSpacing.Xs) {
                selectedOptions.forEach { opt ->
                    SolChip(
                        text = opt.label,
                        selected = true,
                        tone = SolTone.Accent,
                        size = SolSize.Xs,
                        leadingIcon = GaliaisIcons.Close,
                        onClick = {
                            haptics.clockTick()
                            onSelectionChange(selectedIds - opt.id)
                        },
                    )
                }
            }
        }
        SolTextInput(
            value = query,
            onValueChange = { query = it },
            placeholder = placeholder,
            leadingIcon = GaliaisIcons.Search,
            clearable = true,
            singleLine = true,
        )
        SolSurface(role = SolSurfaceRole.Subtle, shape = d.shape(12.dp)) {
            if (filtered.isEmpty()) {
                SolEmptyState(title = emptyTitle, icon = GaliaisIcons.Search)
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = maxListHeightDp.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 4.dp),
                ) {
                    filtered.forEach { opt ->
                        val isSelected = opt.id in selectedIds
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(role = if (multiSelect) Role.Checkbox else Role.RadioButton) {
                                    haptics.segmentTick()
                                    val next = if (multiSelect) {
                                        if (isSelected) selectedIds - opt.id else selectedIds + opt.id
                                    } else {
                                        setOf(opt.id)
                                    }
                                    onSelectionChange(next)
                                }
                                .background(if (isSelected) g.accentContainer.copy(alpha = 0.45f) else Color.Transparent)
                                .padding(horizontal = d.space(12.dp), vertical = d.space(9.dp)),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(SolSpacing.Sm),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                SolSingleLineText(
                                    text = opt.label,
                                    color = if (isSelected) g.accent else g.ink,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                )
                                if (opt.description.isNotBlank()) {
                                    SolSingleLineText(
                                        text = opt.description,
                                        color = g.inkMuted,
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            }
                            if (!opt.badge.isNullOrBlank()) {
                                SolBadge(text = opt.badge, tone = SolTone.Neutral)
                            }
                            if (isSelected) {
                                Icon(
                                    imageVector = GaliaisIcons.Check,
                                    contentDescription = "已选中",
                                    tint = g.accent,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 锚定浮层原语（对标 Base UI `Popover` / `Tooltip`）：支持减弱动效瞬间显隐与点击外部关闭。 */
@Composable
fun SolPopover(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    alignment: Alignment = Alignment.TopStart,
    offset: IntOffset = IntOffset(0, 0),
    focusable: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (!expanded) return
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val isHardware = d.cardStyle == "hardware_tactile"
    val popTokens = resolveSolPopoverSurfaceTokens(g)
    val popShadow = if (isHardware) 2.dp else 8.dp
    Popup(
        alignment = alignment,
        offset = offset,
        onDismissRequest = onDismissRequest,
        properties = PopupProperties(focusable = focusable, dismissOnBackPress = true, dismissOnClickOutside = true),
    ) {
        val surfaceContent: @Composable () -> Unit = {
            SolSurface(
                modifier = modifier
                    .padding(4.dp)
                    .widthIn(min = SolControlSpec.MenuMinWidth, max = SolControlSpec.MenuMaxWidth)
                    .width(IntrinsicSize.Max)
                    .shadow(popShadow, d.popupShape, clip = false),
                role = SolSurfaceRole.Elevated,
                shape = d.popupShape,
                borderColor = popTokens.border,
                content = content,
            )
        }
        if (reducedMotion) {
            surfaceContent()
        } else {
            val visibleState = remember { MutableTransitionState(false) }.apply { targetState = true }
            AnimatedVisibility(
                visibleState = visibleState,
                enter = fadeIn(tween(SolMotionTokens.PRESS_MS)) + scaleIn(
                    tween(SolMotionTokens.MICRO_MS, easing = SolMotionTokens.EaseOut),
                    initialScale = 0.95f,
                ),
                exit = fadeOut(tween(SolMotionTokens.PRESS_MS)) + scaleOut(
                    tween(SolMotionTokens.PRESS_MS, easing = SolMotionTokens.EaseExit),
                    targetScale = 0.95f,
                ),
            ) {
                surfaceContent()
            }
        }
    }
}
