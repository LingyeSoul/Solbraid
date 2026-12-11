package com.galiais.agent.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import kotlin.math.roundToInt
import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.ui.ds.SolAnimatedSingleLineText
import com.galiais.agent.ui.ds.SolCheckboxVisual
import com.galiais.agent.ui.ds.SolControlSpec
import com.galiais.agent.ui.ds.SolLinearProgress
import com.galiais.agent.ui.ds.SolRadioVisual
import com.galiais.agent.ui.ds.SolSlider
import com.galiais.agent.ui.ds.SolSwitchVisual
import com.galiais.agent.ui.ds.computeSlidingIndicatorBoundsPx
import com.galiais.agent.ui.ds.computeVariableSlidingIndicatorBoundsPx
import com.galiais.agent.ui.ds.resolveSolPopoverSurfaceTokens
import com.galiais.agent.ui.ds.resolveSolSegmentedTokens
import com.galiais.agent.ui.ds.solAnimatedSurface
import com.galiais.agent.ui.ds.SolMotionTokens
import com.galiais.agent.ui.ds.solPressScale
import com.galiais.agent.ui.ds.solVerticalScrollFade

/** 标记当前处于浮层容器（底部抽屉、对话框、悬浮气泡或父卡片内部），子卡片自动降级为轻填充细框以保持清晰扁平层级。 */
val LocalFlatCardContext = compositionLocalOf { false }

/**
 * 扁平无阴影卡片：通过表面色阶与精细描边区分层级（零投影、零假高光、零硬影偏移）。
 * 显式传入 [background] 时视为语义着色卡片；在抽屉/弹窗/父卡片内自动切换为柔和内嵌层。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CrispCard(
    modifier: Modifier = Modifier,
    radius: Dp = Dp.Unspecified,
    background: Color = Color.Unspecified,
    borderColor: Color = Color.Unspecified,
    padding: PaddingValues? = null,
    groupPosition: CardGroupPos = CardGroupPos.SINGLE,
    flat: Boolean = LocalFlatCardContext.current,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val d = D
    val g = G
    val shape = when {
        radius != Dp.Unspecified -> d.shape(radius)
        groupPosition != CardGroupPos.SINGLE -> d.cardShapeFor(groupPosition)
        else -> d.cardShape
    }
    val tinted = background != Color.Unspecified
    val bg: Color
    val border: Color?
    val strokeWidth: Dp
    if (tinted) {
        bg = background
        border = borderColor.takeIf { it != Color.Unspecified }
        strokeWidth = d.borderWidth
    } else if (flat) {
        bg = when (d.cardStyle) {
            "filled", "grouped_expressive" -> g.surfaceFilled
            else -> if (g.dark) lerp(g.surface, g.surfaceSubtle, 0.40f) else lerp(g.surface, g.surfaceSubtle, 0.35f)
        }
        border = borderColor.takeIf { it != Color.Unspecified }
            ?: if (d.cardStyle == "hardware_tactile") g.borderStrong.copy(alpha = 0.85f) else g.border.copy(alpha = if (g.dark) 0.78f else 0.72f)
        strokeWidth = if (d.cardStyle == "hardware_tactile") 1.dp else 0.65.dp
    } else when (d.cardStyle) {
        "filled" -> {
            bg = g.surfaceFilled
            border = borderColor.takeIf { it != Color.Unspecified }
            strokeWidth = d.hairline
        }
        "grouped_expressive" -> {
            bg = g.surfaceFilled
            border = borderColor.takeIf { it != Color.Unspecified }
                ?: g.border.copy(alpha = if (g.dark) 0.45f else 0.52f)
            strokeWidth = d.hairline
        }
        "outlined" -> {
            bg = g.canvas
            border = borderColor.takeIf { it != Color.Unspecified }
                ?: g.borderStrong.copy(alpha = if (g.dark) 0.72f else 0.64f)
            strokeWidth = 1.dp
        }
        "elevated" -> {
            bg = if (g.dark) g.surfaceElevated else Color.White
            border = borderColor.takeIf { it != Color.Unspecified }
                ?: g.borderStrong.copy(alpha = if (g.dark) 0.68f else 0.60f)
            strokeWidth = 0.9.dp
        }
        "hardware_tactile" -> {
            bg = g.surface
            border = if (borderColor != Color.Unspecified) borderColor else g.borderStrong
            strokeWidth = 1.25.dp
        }
        else -> {
            // glass_hairline（默认）：干净扁平表面 + 极细边框
            bg = g.surface
            border = if (borderColor != Color.Unspecified) borderColor else g.border.copy(alpha = if (g.dark) 0.86f else 0.80f)
            strokeWidth = d.borderWidth
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = bg,
        border = border?.let { BorderStroke(strokeWidth, it) },
        shadowElevation = 0.dp,
        tonalElevation = 0.dp,
    ) {
        val clickModifier = if (onClick != null || onLongClick != null) {
            Modifier.combinedClickable(onClick = onClick ?: {}, onLongClick = onLongClick)
        } else Modifier
        CompositionLocalProvider(LocalFlatCardContext provides true) {
            Column(
                clickModifier
                    .fillMaxWidth()
                    .padding(padding ?: PaddingValues(horizontal = d.space(16.dp), vertical = d.space(14.dp))),
                content = content,
            )
        }
    }
}

@Composable
fun Hairline(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier,
        thickness = D.hairline,
        color = G.border.copy(alpha = if (G.dark) 0.82f else 0.72f),
    )
}

/** 页头下的分隔线：编辑风用细线，Material 3 用无分隔的平面层次。 */
@Composable
fun HeaderDivider() {
    if (!D.material) Hairline()
}

/** 固定 2dp 高度的顶栏底部分隔/加载槽位：对极短加载防抖 160ms，彻底杜绝进页瞬间闪出进度条与页面抖动。 */
@Composable
fun HeaderProgressSlot(loading: Boolean, modifier: Modifier = Modifier) {
    val showBar = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    LaunchedEffect(loading) {
        if (loading) {
            kotlinx.coroutines.delay(160)
            showBar.value = true
        } else {
            showBar.value = false
        }
    }
    Box(modifier.fillMaxWidth().height(2.dp), contentAlignment = Alignment.BottomCenter) {
        HeaderDivider()
        if (showBar.value) {
            GaliaisProgressBar(modifier = Modifier.fillMaxWidth(), thin = true)
        }
    }
}

/** 统一语义状态枚举（方案 A：FA7 Pro+ / Pro 双层 Duotone 极简微章，形状 + 语义图标 + 柔和色阶协同表达）。 */
enum class StatusVisual {
    RUNNING,
    SUCCESS,
    WARNING,
    DANGER,
    STOPPED,
    SKIPPED,
    PENDING,
}

/** Duotone 轨道微弧旋转 / 真实进度环：progress 非空时按真实比例绘制，为空时采用全局 60 FPS VSync 锁相硬件图层旋转（0 Canvas 重绘，失焦/退后台自动 0Hz）。 */
@Composable
fun StatusProgressArc(
    color: Color,
    size: Dp = 14.dp,
    progress: Float? = null,
    strokeWidth: Dp = 1.9.dp,
    modifier: Modifier = Modifier,
) {
    val trackColor = remember(color) { color.copy(alpha = 0.24f) }
    if (progress != null) {
        val animatedProgress by animateFloatAsState(
            targetValue = progress.coerceIn(0.06f, 1f),
            animationSpec = tween(260),
            label = "statusArcProgress",
        )
        Canvas(modifier = modifier.size(size)) {
            val stroke = Stroke(width = strokeWidth.toPx(), cap = StrokeCap.Round)
            val pad = stroke.width / 2f
            val arcSize = androidx.compose.ui.geometry.Size(this.size.width - stroke.width, this.size.height - stroke.width)
            val topLeft = Offset(pad, pad)
            drawArc(color = trackColor, startAngle = 0f, sweepAngle = 360f, useCenter = false, topLeft = topLeft, size = arcSize, style = stroke)
            drawArc(color = color, startAngle = -90f, sweepAngle = animatedProgress * 360f, useCenter = false, topLeft = topLeft, size = arcSize, style = stroke)
        }
    } else {
        val animateNow = rememberAmbientAnimationActive(active = true)
        val clockMs = if (animateNow) {
            rememberAmbientElapsedMsState(smoothMotion = true, active = true)
        } else {
            null
        }
        Canvas(
            modifier = modifier
                .size(size)
                .then(
                    if (clockMs != null) {
                        Modifier.graphicsLayer {
                            rotationZ = AmbientAnimationClock.phaseOf(clockMs.value, 950) * 360f
                        }
                    } else {
                        Modifier
                    },
                ),
        ) {
            val stroke = Stroke(width = strokeWidth.toPx(), cap = StrokeCap.Round)
            val pad = stroke.width / 2f
            val arcSize = androidx.compose.ui.geometry.Size(this.size.width - stroke.width, this.size.height - stroke.width)
            val topLeft = Offset(pad, pad)
            drawArc(color = trackColor, startAngle = 0f, sweepAngle = 360f, useCenter = false, topLeft = topLeft, size = arcSize, style = stroke)
            drawArc(color = color, startAngle = -90f, sweepAngle = 115f, useCenter = false, topLeft = topLeft, size = arcSize, style = stroke)
        }
    }
}

/** 统一 Duotone 语义状态微章（无边框轻盈嵌入行内、列表与胶囊）。 */
@Composable
fun StatusGlyph(
    visual: StatusVisual,
    color: Color,
    size: Dp = 15.dp,
    progress: Float? = null,
    modifier: Modifier = Modifier,
) {
    when (visual) {
        StatusVisual.RUNNING -> StatusProgressArc(
            color = color,
            size = (size - 1.dp).coerceAtLeast(10.dp),
            progress = progress,
            strokeWidth = if (size <= 13.dp) 1.7.dp else 1.9.dp,
            modifier = modifier,
        )
        StatusVisual.SUCCESS -> Icon(GaliaisIcons.CheckCircle, contentDescription = null, tint = color, modifier = modifier.size(size))
        StatusVisual.WARNING -> Icon(GaliaisIcons.AlertTriangle, contentDescription = null, tint = color, modifier = modifier.size(size))
        StatusVisual.DANGER -> Icon(GaliaisIcons.XCircle, contentDescription = null, tint = color, modifier = modifier.size(size))
        StatusVisual.STOPPED -> Icon(GaliaisIcons.PowerOff, contentDescription = null, tint = color, modifier = modifier.size(size))
        StatusVisual.SKIPPED -> Icon(GaliaisIcons.MinusCircle, contentDescription = null, tint = color, modifier = modifier.size(size))
        StatusVisual.PENDING -> Icon(GaliaisIcons.CirclePending, contentDescription = null, tint = color, modifier = modifier.size(size))
    }
}

/** 语义状态徽章：与当前按钮圆角体系同频，柔和浅底 + 0.65dp 细边 + Duotone 微章或进度环 + 文本。 */
@Composable
fun StatusBadge(
    label: String,
    visual: StatusVisual,
    color: Color,
    background: Color,
    progress: Float? = null,
    textColor: Color = color,
    borderAlpha: Float = 0.20f,
    modifier: Modifier = Modifier,
) {
    val shape = D.chipShape
    val showBorder = background == G.surface || background == G.surfaceSubtle
    val resolvedAlpha = if (G.dark) (borderAlpha + 0.08f).coerceAtMost(0.45f) else borderAlpha
    Row(
        modifier = modifier
            .clip(shape)
            .background(background)
            .let { if (showBorder) it.border(D.hairline, G.border.copy(alpha = resolvedAlpha + 0.35f), shape) else it }
            .padding(horizontal = 8.5.dp, vertical = 3.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        StatusGlyph(visual = visual, color = color, size = 13.dp, progress = progress)
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = textColor,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/** 图表图例专用圆角色条（替代孤立小圆点，与分段进度条语言呼应）。 */
@Composable
fun ColorSwatchPill(color: Color, modifier: Modifier = Modifier) {
    Box(modifier.width(10.dp).height(5.dp).clip(RoundedCornerShape(999.dp)).background(color))
}

/** 兼容旧调用的运行态微弧指示器（已升级为 Duotone 细轨道旋转环，不再是闪烁圆点）。 */
@Composable
fun PulsingDot(color: Color, size: Dp = 7.dp) {
    StatusProgressArc(
        color = color,
        size = (size + 5.dp).coerceIn(11.dp, 15.dp),
        strokeWidth = 1.75.dp,
    )
}

/**
 * 解析引擎语义强调色与不透明柔底色（`alpha == 1f`）：
 * 保证 Codex / Claude / Antigravity / Pi 及任意自定义插件引擎在全部浅/深色主题下
 * 文字与柔底色均满足 WCAG AA（≥4.5:1）对比度，且二次 `.copy(alpha=...)` 不会反相爆蓝/泛灰。
 */
internal fun resolveAgentAccentAndTint(
    engineId: String,
    rawAccentHex: Long?,
    colors: GaliaisColors,
): Pair<Color, Color> = when (engineId) {
    "codex" -> colors.codex to colors.codexTint
    "claude" -> colors.claude to colors.claudeTint
    else -> {
        val seed = rawAccentHex?.let { Color(it.toInt()) } ?: colors.accent
        val lch = ColorEngine.toOklch(seed.toArgb().toLong())
        val baseAccent = if (colors.dark) {
            if (ColorEngine.relativeLuminance(seed) >= 0.20) seed
            else ColorEngine.tone(lch.h, lch.c.coerceAtMost(0.20), 72.0)
        } else {
            if (ColorEngine.relativeLuminance(seed) <= 0.24) seed
            else ColorEngine.tone(lch.h, lch.c, 45.0)
        }
        val tint = lerp(colors.surface, baseAccent, if (colors.dark) 0.18f else 0.11f).copy(alpha = 1f)
        val onSurface = ColorEngine.ensureTextContrast(baseAccent, colors.surface, minRatio = 4.5, preferDarker = !colors.dark)
        val accent = ColorEngine.ensureTextContrast(onSurface, tint, minRatio = 4.5, preferDarker = !colors.dark)
        accent to tint
    }
}

@Composable
fun agentAccent(engine: EngineKind): Color {
    val colors = G
    val hex = remember(engine.id) { AgentCatalog.find(engine.id)?.accentHex }
    return remember(engine.id, hex, colors) { resolveAgentAccentAndTint(engine.id, hex, colors).first }
}

@Composable
fun agentTint(engine: EngineKind): Color {
    val colors = G
    val hex = remember(engine.id) { AgentCatalog.find(engine.id)?.accentHex }
    return remember(engine.id, hex, colors) { resolveAgentAccentAndTint(engine.id, hex, colors).second }
}

@Composable
fun EngineLabel(engine: EngineKind, modifier: Modifier = Modifier) {
    val fg = agentAccent(engine)
    val bg = agentTint(engine)
    Row(
        modifier = modifier.clip(D.microShape).background(bg).padding(start = 4.dp, end = 7.dp, top = 2.5.dp, bottom = 2.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        AgentAppIcon(engine = engine, size = 15.dp)
        Text(
            engine.label,
            style = MaterialTheme.typography.labelSmall,
            color = fg,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun TagPill(
    text: String,
    modifier: Modifier = Modifier,
    fg: Color = G.inkMuted,
    bg: Color = G.surfaceSubtle,
    border: Color? = null,
    onClick: (() -> Unit)? = null,
) {
    val g = G
    val d = D
    if (onClick == null) {
        // 静态元数据徽标零协程快路径：0 InteractionSource、0 动画器、0 LaunchedEffect，大幅降低 LazyColumn 滚动分配
        val shape = d.microShape
        val staticBorder = border ?: when {
            bg == g.surface -> g.border.copy(alpha = 0.78f)
            else -> Color.Transparent
        }
        Box(
            modifier = modifier
                .clip(shape)
                .background(bg)
                .let { if (staticBorder.alpha > 0f) it.border(d.hairline, staticBorder, shape) else it }
                .padding(horizontal = 7.dp, vertical = 2.5.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text,
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.Medium,
                color = fg,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
        return
    }
    // 可点击交互微钮：R1 controlShape + 按压缩放 + 触觉反馈
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberSolbraidHaptics()
    val shape = d.controlShape
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val resolvedBgState = animateColorAsState(
        targetValue = if (pressed) lerp(bg, if (g.dark) Color.White else g.ink, 0.08f) else bg,
        animationSpec = tween(dur),
        label = "tagBg",
    )
    val targetBorder = border ?: when {
        bg == g.accent -> g.border.copy(alpha = 0f)
        bg == g.surfaceSubtle -> g.border.copy(alpha = 0.72f)
        bg == g.surface -> g.border.copy(alpha = 0.78f)
        else -> g.border.copy(alpha = 0f)
    }
    val resolvedBorderState = animateColorAsState(targetBorder, tween(dur), label = "tagBorder")
    Box(
        modifier = modifier
            .solPressScale(interaction, enabled = true, pressedScale = 0.96f)
            .defaultMinSize(minHeight = 30.dp)
            .solAnimatedSurface(shape = shape, backgroundColor = resolvedBgState, borderColor = resolvedBorderState, borderWidth = d.hairline)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button) {
                haptics.clockTick()
                onClick()
            }
            .padding(horizontal = 10.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
            fontWeight = FontWeight.SemiBold,
            color = fg,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 可选中的筛选芯片：与按钮同源圆角与微按压反馈，未选轻盈细边、选中语义高亮。 */
@Composable
fun SelectableChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    role: Role = Role.Tab,
    warningAccent: Boolean = false,
) {
    val g = G
    val d = D
    val tonal = d.buttonStyle == "tonal_soft"
    val targetFg = when {
        (d.material || tonal) && selected -> g.onAccentContainer
        selected -> g.onAccent
        warningAccent -> g.warning
        else -> g.inkMuted
    }
    val targetBg = when {
        (d.material || tonal) && selected -> g.accentContainer
        selected -> g.accent
        warningAccent -> g.warningTint
        d.material -> g.accentContainer.copy(alpha = 0f)
        else -> lerp(g.surface, g.surfaceSubtle, if (g.dark) 0.55f else 0.50f)
    }
    val targetBorder = when {
        warningAccent && !selected -> g.warning.copy(alpha = 0.50f)
        selected && (d.material || tonal) -> g.accent.copy(alpha = if (g.dark) 0.36f else 0.24f)
        selected -> g.border.copy(alpha = 0f)
        else -> g.border.copy(alpha = if (g.dark) 0.78f else 0.86f)
    }
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberSolbraidHaptics()
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val fgState = animateColorAsState(targetFg, tween(dur), label = "chipFg")
    val bgState = animateColorAsState(targetBg, tween(dur), label = "chipBg")
    val borderState = animateColorAsState(targetBorder, tween(dur), label = "chipBorder")
    val shape = d.chipShape
    val interaction = remember { MutableInteractionSource() }
    val onChipActivate = {
        haptics.segmentTick()
        onClick()
    }
    val selectionMod = if (role == Role.Checkbox || role == Role.Switch) {
        Modifier
            .semantics { if (!enabled) disabled() }
            .toggleable(value = selected, enabled = enabled, interactionSource = interaction, indication = null, role = role, onValueChange = { onChipActivate() })
    } else {
        Modifier
            .semantics {
                this.selected = selected
                if (!enabled) disabled()
            }
            .selectable(selected = selected, enabled = enabled, interactionSource = interaction, indication = null, role = role, onClick = onChipActivate)
    }
    Box(
        modifier = modifier
            .solPressScale(interaction, enabled = enabled, pressedScale = 0.965f)
            .defaultMinSize(minWidth = 44.dp, minHeight = 32.dp)
            .alpha(if (enabled) 1f else 0.52f)
            .solAnimatedSurface(shape = shape, backgroundColor = bgState, borderColor = borderState, borderWidth = 0.75.dp)
            .then(selectionMod)
            .padding(horizontal = 11.5.dp, vertical = 5.5.dp),
        contentAlignment = Alignment.Center,
    ) {
        // 保持固定字重（FontWeight.Medium）、等宽数字（tnum）与 Draw 期动态着色（0 重组）
        SolAnimatedSingleLineText(
            text = text,
            colorState = fgState,
            style = if (d.material) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            tabularNumbers = true,
        )
    }
}

/** 扁平无阴影触控按钮底层：通过纯色阶变化与轻盈按压反馈传达交互状态，无投影与假高光。 */
@Composable
private fun GaliaisButtonSurface(
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    shape: RoundedCornerShape,
    containerColor: Color,
    contentColor: Color,
    borderColor: Color?,
    borderWidth: Dp,
    minHeight: Dp,
    contentPadding: PaddingValues,
    content: @Composable RowScope.() -> Unit,
) {
    val g = G
    val reducedMotion = LocalReducedMotion.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val bgState = animateColorAsState(
        targetValue = when {
            !enabled -> g.surfaceSubtle.copy(alpha = if (g.dark) 0.45f else 0.62f)
            pressed -> lerp(containerColor, if (g.dark) Color.White else g.ink, 0.08f)
            else -> containerColor
        },
        animationSpec = tween(dur),
        label = "btnBg",
    )
    val fg by animateColorAsState(
        targetValue = if (enabled) contentColor else g.inkSubtle,
        animationSpec = tween(dur),
        label = "btnFg",
    )
    val borderState = animateColorAsState(
        targetValue = when {
            !enabled -> g.border.copy(alpha = 0.42f)
            else -> borderColor ?: g.border.copy(alpha = 0f)
        },
        animationSpec = tween(dur),
        label = "btnBorder",
    )

    CompositionLocalProvider(LocalContentColor provides fg) {
        Row(
            modifier = modifier
                .solPressScale(interaction, enabled = enabled, pressedScale = 0.975f)
                .heightIn(min = minHeight)
                .solAnimatedSurface(shape = shape, backgroundColor = bgState, borderColor = borderState, borderWidth = borderWidth)
                .clickable(
                    enabled = enabled,
                    interactionSource = interaction,
                    indication = null,
                    role = Role.Button,
                    onClick = onClick,
                )
                .padding(contentPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
            content = content,
        )
    }
}

@Composable
fun PrimaryPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    solid: Boolean = false,
) {
    val d = D
    val g = G
    val tonal = !solid && d.buttonStyle == "tonal_soft"
    val tactile = d.buttonStyle == "chamfer_tactile"
    val container = if (tonal) g.accentContainer else g.accent
    val content = if (tonal) g.onAccentContainer else g.onAccent
    val border = when {
        tactile -> g.borderStrong
        else -> null
    }
    GaliaisButtonSurface(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = d.buttonShape,
        containerColor = container,
        contentColor = content,
        borderColor = border,
        borderWidth = if (tactile) 1.dp else 0.75.dp,
        minHeight = d.space(40.dp).coerceIn(38.dp, 42.dp),
        contentPadding = PaddingValues(horizontal = 15.dp, vertical = 8.dp),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(15.5.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun SecondaryPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    danger: Boolean = false,
    icon: ImageVector? = null,
) {
    val d = D
    val g = G
    val tactile = d.buttonStyle == "chamfer_tactile"
    val container = when {
        danger -> g.dangerTint
        g.dark -> g.surfaceSubtle
        else -> lerp(g.surface, g.surfaceSubtle, 0.76f)
    }
    val content = when {
        danger -> g.danger
        d.material -> g.accent
        else -> g.ink
    }
    val border = when {
        danger -> null
        tactile -> g.borderStrong
        else -> g.border.copy(alpha = if (g.dark) 0.70f else 0.65f)
    }
    GaliaisButtonSurface(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = d.buttonShape,
        containerColor = container,
        contentColor = content,
        borderColor = border,
        borderWidth = if (tactile) 1.dp else 0.65.dp,
        minHeight = d.space(40.dp).coerceIn(38.dp, 42.dp),
        contentPadding = PaddingValues(horizontal = 15.dp, vertical = 8.dp),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(15.5.dp))
            Spacer(Modifier.width(5.5.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    if (D.material) {
        Text(
            text,
            style = MaterialTheme.typography.titleSmall,
            color = G.accent,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier.padding(start = 4.dp, top = 12.dp, bottom = 4.dp),
        )
    } else {
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            color = G.inkMuted,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.25.sp,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier.padding(start = 4.dp, top = 10.dp, bottom = 4.dp),
        )
    }
}

@Composable
fun galiaisTextFieldColors(): TextFieldColors = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = G.accent,
    unfocusedBorderColor = G.border.copy(alpha = if (G.dark) 0.90f else 0.92f),
    disabledBorderColor = G.border.copy(alpha = 0.45f),
    errorBorderColor = G.danger,
    focusedLabelColor = G.accent,
    unfocusedLabelColor = G.inkMuted,
    disabledLabelColor = G.inkSubtle,
    errorLabelColor = G.danger,
    focusedPlaceholderColor = G.inkSubtle,
    unfocusedPlaceholderColor = G.inkSubtle,
    focusedTextColor = G.ink,
    unfocusedTextColor = G.ink,
    disabledTextColor = G.inkSubtle,
    cursorColor = G.accent,
    focusedContainerColor = if (D.material) Color.Transparent else G.surface,
    unfocusedContainerColor = if (D.material) Color.Transparent else lerp(G.surface, G.surfaceSubtle, if (G.dark) 0.46f else 0.44f),
    disabledContainerColor = if (D.material) Color.Transparent else G.surfaceSubtle.copy(alpha = 0.35f),
)

/** 统一扁平色阶文本输入框：自动应用主题圆角（D.fieldShape）、扁平色阶底色与聚焦强调边框。 */
@Composable
fun GaliaisTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    textStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    label: (@Composable () -> Unit)? = null,
    placeholder: (@Composable () -> Unit)? = null,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    prefix: (@Composable () -> Unit)? = null,
    suffix: (@Composable () -> Unit)? = null,
    supportingText: (@Composable () -> Unit)? = null,
    isError: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    minLines: Int = 1,
    shape: Shape = D.fieldShape,
    colors: TextFieldColors = galiaisTextFieldColors(),
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        enabled = enabled,
        readOnly = readOnly,
        textStyle = textStyle,
        label = label,
        placeholder = placeholder,
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
        prefix = prefix,
        suffix = suffix,
        supportingText = supportingText,
        isError = isError,
        visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        singleLine = singleLine,
        maxLines = maxLines,
        minLines = minLines,
        shape = shape,
        colors = colors,
    )
}

/**
 * 统一分段标签栏：
 * - `fillWidth = true`：零 `BoxWithConstraints` 子组合，采用归一化浮点索引 + GPU `drawBehind` 滑动指示器 + 文本色彩同步过渡，
 *   宽度变化不触发指示器飞入、不抖动、无双项闪烁；
 * - `fillWidth = false`：采用零重组绘制层 `solAnimatedSurface` 平滑渐变，固定字重避免相邻项横移。
 */
@Composable
fun <T> SegmentedPillBar(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    fillWidth: Boolean = true,
    compact: Boolean = false,
) {
    if (options.isEmpty()) return
    val material = D.material
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberSolbraidHaptics()
    val outer = D.segmentedShape
    val inner = D.segmentedInnerShape
    val innerRadius = D.segmentedInnerRadius
    val segTokens = resolveSolSegmentedTokens(G, D)
    val trackBg = segTokens.trackBg
    val trackBorder = segTokens.trackBorder
    val activeBg = segTokens.activeBg
    val activeFg = segTokens.activeFg
    val activeBorder = segTokens.activeBorder
    val itemHeight = if (compact) SolControlSpec.SegmentedCompactHeight else SolControlSpec.SegmentedItemHeight
    val gap = SolControlSpec.SegmentedItemGap
    val hasLongFourTabLabel = fillWidth && options.size >= 4 && options.any { it.second.length >= 7 }
    val hPad = when {
        !fillWidth -> if (compact) 11.dp else 14.dp
        options.size >= 5 || hasLongFourTabLabel -> 2.dp
        options.size == 4 -> 4.dp
        else -> 8.dp
    }
    val textSize = when {
        compact -> 11.5.sp
        options.size >= 5 || hasLongFourTabLabel -> 11.sp
        options.size == 4 -> 12.sp
        else -> 12.5.sp
    }
    val labelFontFamily = MaterialTheme.typography.labelMedium.fontFamily
    val colorDur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)

    if (fillWidth) {
        val selectedIndex = options.indexOfFirst { it.first == selected }
        val animatedIndexState = animateFloatAsState(
            targetValue = selectedIndex.coerceAtLeast(0).toFloat(),
            animationSpec = if (reducedMotion) tween(0) else spring(dampingRatio = 0.92f, stiffness = 780f),
            label = "segSliderIdx",
        )
        val count = options.size
        Row(
            modifier = modifier
                .fillMaxWidth()
                .alpha(if (enabled) 1f else 0.5f)
                .clip(outer)
                .background(trackBg)
                .border(if (material) 0.85.dp else 0.75.dp, trackBorder, outer)
                .padding(3.dp)
                .drawBehind {
                    if (selectedIndex >= 0 && size.width > 0f && size.height > 0f) {
                        val (leftPx, slotW) = computeSlidingIndicatorBoundsPx(
                            containerWidthPx = size.width,
                            slotCount = count,
                            gapPx = gap.toPx(),
                            animatedIndex = animatedIndexState.value,
                        )
                        if (slotW > 0f) {
                            val rPx = innerRadius.toPx().coerceAtMost(minOf(slotW, size.height) / 2f)
                            val cr = CornerRadius(rPx, rPx)
                            val tl = Offset(leftPx, 0f)
                            val sz = androidx.compose.ui.geometry.Size(slotW, size.height)
                            drawRoundRect(color = activeBg, topLeft = tl, size = sz, cornerRadius = cr)
                            if (activeBorder.alpha > 0f) {
                                drawRoundRect(color = activeBorder, topLeft = tl, size = sz, cornerRadius = cr, style = Stroke(width = 0.75.dp.toPx()))
                            }
                        }
                    }
                },
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val itemTextStyle = remember(labelFontFamily, textSize) {
                TextStyle(
                    fontFamily = labelFontFamily,
                    fontSize = textSize,
                    lineHeight = (textSize.value + 3f).sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                )
            }
            options.forEach { (value, label) ->
                val active = value == selected
                val interaction = remember { MutableInteractionSource() }
                val fgState = animateColorAsState(
                    targetValue = if (active) activeFg else G.inkMuted,
                    animationSpec = tween(colorDur),
                    label = "segFg",
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = itemHeight)
                        .clip(inner)
                        .selectable(
                            selected = active,
                            enabled = enabled,
                            interactionSource = interaction,
                            indication = null,
                            role = Role.Tab,
                        ) {
                            if (!active) {
                                haptics.segmentTick()
                                onSelect(value)
                            }
                        }
                        .padding(horizontal = hPad, vertical = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    SolAnimatedSingleLineText(
                        text = label,
                        colorState = fgState,
                        style = itemTextStyle,
                    )
                }
            }
        }
        return
    }

    val wrapSelectedIndex = options.indexOfFirst { it.first == selected }
    val wrapAnimatedIndex = animateFloatAsState(
        targetValue = wrapSelectedIndex.coerceAtLeast(0).toFloat(),
        animationSpec = if (reducedMotion) tween(0) else spring(dampingRatio = 0.92f, stiffness = 780f),
        label = "segWrapSliderIdx",
    )
    val wrapLefts = remember { VariableTabGeometry() }

    Layout(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.5f)
            .clip(outer)
            .background(trackBg)
            .border(if (material) 0.85.dp else 0.75.dp, trackBorder, outer)
            .padding(3.dp)
            .drawBehind {
                if (wrapSelectedIndex >= 0 && size.width > 0f && size.height > 0f) {
                    val (leftPx, slotW) = computeVariableSlidingIndicatorBoundsPx(
                        itemLeftsPx = wrapLefts.lefts,
                        itemWidthsPx = wrapLefts.widths,
                        animatedIndex = wrapAnimatedIndex.value,
                    )
                    if (slotW > 0f) {
                        val rPx = innerRadius.toPx().coerceAtMost(minOf(slotW, size.height) / 2f)
                        val cr = CornerRadius(rPx, rPx)
                        val tl = Offset(leftPx, 0f)
                        val sz = androidx.compose.ui.geometry.Size(slotW, size.height)
                        drawRoundRect(color = activeBg, topLeft = tl, size = sz, cornerRadius = cr)
                        if (activeBorder.alpha > 0f) {
                            drawRoundRect(color = activeBorder, topLeft = tl, size = sz, cornerRadius = cr, style = Stroke(width = 0.75.dp.toPx()))
                        }
                    }
                }
            },
        content = {
            val wrapTextStyle = remember(labelFontFamily, textSize) {
                TextStyle(
                    fontFamily = labelFontFamily,
                    fontSize = textSize,
                    lineHeight = (textSize.value + 3f).sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                )
            }
            options.forEach { (value, label) ->
                val active = value == selected
                val interaction = remember { MutableInteractionSource() }
                val fgState = animateColorAsState(if (active) activeFg else G.inkMuted, tween(colorDur), label = "segWrapFg")
                Box(
                    modifier = Modifier
                        .defaultMinSize(minHeight = itemHeight)
                        .clip(inner)
                        .selectable(
                            selected = active,
                            enabled = enabled,
                            interactionSource = interaction,
                            indication = null,
                            role = Role.Tab,
                        ) {
                            if (!active) {
                                haptics.segmentTick()
                                onSelect(value)
                            }
                        }
                        .padding(horizontal = hPad, vertical = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    SolAnimatedSingleLineText(
                        text = label,
                        colorState = fgState,
                        style = wrapTextStyle,
                    )
                }
            }
        },
    ) { measurables, constraints ->
        val gapPx = gap.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val placeables = measurables.map { it.measure(loose) }
        val count = placeables.size
        val rowH = placeables.maxOfOrNull { it.height } ?: 0
        val lefts = if (wrapLefts.lefts.size == count) wrapLefts.lefts else FloatArray(count).also { wrapLefts.lefts = it }
        val widths = if (wrapLefts.widths.size == count) wrapLefts.widths else FloatArray(count).also { wrapLefts.widths = it }
        var x = 0
        for (i in 0 until count) {
            lefts[i] = x.toFloat()
            widths[i] = placeables[i].width.toFloat()
            x += placeables[i].width
            if (i < count - 1) x += gapPx
        }
        val totalW = x.coerceIn(constraints.minWidth, constraints.maxWidth)
        layout(totalW, rowH) {
            for (i in 0 until count) {
                val p = placeables[i]
                p.placeRelative(lefts[i].roundToInt(), (rowH - p.height) / 2)
            }
        }
    }
}

private class VariableTabGeometry {
    var lefts = FloatArray(0)
    var widths = FloatArray(0)
}

/**
 * 统一横向可滚动分段标签栏（适用于 5 个及以上分类/子页，如资源库、主题分类、多产物切换）：
 * - 与 [SegmentedPillBar] 完全同源的视觉令牌与单一弹簧滑动指示器（`computeVariableSlidingIndicatorBoundsPx` + GPU `drawBehind`），
 *   彻底杜绝旧版 `LazyRow` + 独立渐隐导致的双胶囊/灰底残影；
 * - 宽屏下自动均分填满轨道无右侧留白，窄屏溢出时平滑居中滚动并在可滚侧叠加柔和边缘溶出。
 */
@Composable
fun <T> GaliaisScrollableTabBar(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    if (options.isEmpty()) return
    val scrollState = rememberScrollState()
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberSolbraidHaptics()
    val selectedIndex = remember(options, selected) { options.indexOfFirst { it.first == selected } }
    val animatedIndexState = animateFloatAsState(
        targetValue = selectedIndex.coerceAtLeast(0).toFloat(),
        animationSpec = if (reducedMotion) tween(0) else spring(dampingRatio = 0.92f, stiffness = 780f),
        label = "scrTabSliderIdx",
    )
    val geometry = remember { VariableTabGeometry() }
    var viewportWidthPx by remember { mutableIntStateOf(0) }

    LaunchedEffect(selectedIndex, options.size, viewportWidthPx, scrollState.maxValue) {
        if (selectedIndex in geometry.lefts.indices && selectedIndex in geometry.widths.indices && viewportWidthPx > 0 && scrollState.maxValue > 0 && scrollState.maxValue < Int.MAX_VALUE) {
            val center = geometry.lefts[selectedIndex] + geometry.widths[selectedIndex] / 2f
            val target = (center - viewportWidthPx / 2f).roundToInt().coerceIn(0, scrollState.maxValue)
            if (kotlin.math.abs(scrollState.value - target) > 2) {
                if (reducedMotion) scrollState.scrollTo(target) else scrollState.animateScrollTo(target)
            }
        }
    }

    val material = D.material
    val outer = D.segmentedShape
    val inner = D.segmentedInnerShape
    val innerRadius = D.segmentedInnerRadius
    val segTokens = resolveSolSegmentedTokens(G, D)
    val trackBg = segTokens.trackBg
    val trackBorder = segTokens.trackBorder
    val activeBg = segTokens.activeBg
    val activeFg = segTokens.activeFg
    val activeBorder = segTokens.activeBorder
    val gap = SolControlSpec.SegmentedItemGap
    val labelFontFamily = MaterialTheme.typography.labelMedium.fontFamily
    val colorDur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val tabTextStyle = remember(labelFontFamily) {
        TextStyle(
            fontFamily = labelFontFamily,
            fontSize = 12.sp,
            lineHeight = 15.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.5f)
            .clip(outer)
            .background(trackBg)
            .border(if (material) 0.85.dp else 0.75.dp, trackBorder, outer)
            .padding(3.dp)
            .onSizeChanged { viewportWidthPx = it.width }
            .drawWithCache {
                // 不透明轨道底色直接用缓存渐变覆盖替代 CompositingStrategy.Offscreen，免去离屏 GPU FBO 分配
                val fadePx = 14.dp.toPx().coerceAtMost(size.width * 0.16f)
                val transparentTrack = trackBg.copy(alpha = 0f)
                val startBrush = if (fadePx > 1f) {
                    Brush.horizontalGradient(
                        0f to trackBg,
                        1f to transparentTrack,
                        startX = 0f,
                        endX = fadePx,
                    )
                } else null
                val endStartX = (size.width - fadePx).coerceAtLeast(0f)
                val endBrush = if (fadePx > 1f) {
                    Brush.horizontalGradient(
                        0f to transparentTrack,
                        1f to trackBg,
                        startX = endStartX,
                        endX = size.width,
                    )
                } else null
                onDrawWithContent {
                    drawContent()
                    val maxV = scrollState.maxValue
                    if (maxV > 0 && maxV < Int.MAX_VALUE && fadePx > 1f) {
                        if (scrollState.value > 0 && startBrush != null) {
                            val s = (scrollState.value.toFloat() / fadePx).coerceIn(0f, 1f)
                            drawRect(
                                brush = startBrush,
                                topLeft = Offset.Zero,
                                size = androidx.compose.ui.geometry.Size(fadePx, size.height),
                                alpha = 0.88f * s,
                            )
                        }
                        val remaining = maxV - scrollState.value
                        if (remaining > 0 && endBrush != null) {
                            val s = (remaining.toFloat() / fadePx).coerceIn(0f, 1f)
                            drawRect(
                                brush = endBrush,
                                topLeft = Offset(endStartX, 0f),
                                size = androidx.compose.ui.geometry.Size(fadePx, size.height),
                                alpha = 0.88f * s,
                            )
                        }
                    }
                }
            },
    ) {
        Layout(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(scrollState)
                .drawBehind {
                    if (selectedIndex >= 0 && size.width > 0f && size.height > 0f) {
                        val (leftPx, slotW) = computeVariableSlidingIndicatorBoundsPx(
                            itemLeftsPx = geometry.lefts,
                            itemWidthsPx = geometry.widths,
                            animatedIndex = animatedIndexState.value,
                        )
                        if (slotW > 0f) {
                            val rPx = innerRadius.toPx().coerceAtMost(minOf(slotW, size.height) / 2f)
                            val cr = CornerRadius(rPx, rPx)
                            val tl = Offset(leftPx, 0f)
                            val sz = androidx.compose.ui.geometry.Size(slotW, size.height)
                            drawRoundRect(color = activeBg, topLeft = tl, size = sz, cornerRadius = cr)
                            if (activeBorder.alpha > 0f) {
                                drawRoundRect(color = activeBorder, topLeft = tl, size = sz, cornerRadius = cr, style = Stroke(width = 0.75.dp.toPx()))
                            }
                        }
                    }
                },
            content = {
                options.forEach { (value, label) ->
                    val active = value == selected
                    val interaction = remember { MutableInteractionSource() }
                    val fgState = animateColorAsState(if (active) activeFg else G.inkMuted, tween(colorDur), label = "scrTabFg")
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minHeight = SolControlSpec.SegmentedItemHeight)
                            .clip(inner)
                            .selectable(
                                selected = active,
                                enabled = enabled,
                                interactionSource = interaction,
                                indication = null,
                                role = Role.Tab,
                            ) {
                                if (!active) {
                                    haptics.segmentTick()
                                    onSelect(value)
                                }
                            }
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        SolAnimatedSingleLineText(
                            text = label,
                            colorState = fgState,
                            style = tabTextStyle,
                        )
                    }
                }
            },
        ) { measurables, constraints ->
            val gapPx = gap.roundToPx()
            val loose = constraints.copy(minWidth = 0, maxWidth = androidx.compose.ui.unit.Constraints.Infinity, minHeight = 0)
            val count = measurables.size
            val naturalWidths = measurables.map { it.maxIntrinsicWidth(androidx.compose.ui.unit.Constraints.Infinity) }
            val totalGap = if (count > 1) gapPx * (count - 1) else 0
            val naturalSum = naturalWidths.sum() + totalGap
            val targetFillW = viewportWidthPx.coerceAtLeast(constraints.minWidth)
            val placeables = if (count > 0 && targetFillW > naturalSum) {
                val extra = targetFillW - naturalSum
                val baseExtra = extra / count
                val rem = extra % count
                measurables.mapIndexed { idx, m ->
                    val w = naturalWidths[idx] + baseExtra + if (idx < rem) 1 else 0
                    m.measure(loose.copy(minWidth = w, maxWidth = w))
                }
            } else {
                measurables.map { it.measure(loose) }
            }
            val rowH = placeables.maxOfOrNull { it.height } ?: 0
            val lefts = if (geometry.lefts.size == count) geometry.lefts else FloatArray(count).also { geometry.lefts = it }
            val widths = if (geometry.widths.size == count) geometry.widths else FloatArray(count).also { geometry.widths = it }
            var x = 0
            for (i in 0 until count) {
                lefts[i] = x.toFloat()
                widths[i] = placeables[i].width.toFloat()
                x += placeables[i].width
                if (i < count - 1) x += gapPx
            }
            val totalW = x.coerceAtLeast(constraints.minWidth)
            layout(totalW, rowH) {
                for (i in 0 until count) {
                    val p = placeables[i]
                    p.placeRelative(lefts[i].roundToInt(), (rowH - p.height) / 2)
                }
            }
        }
    }
}

/**
 * 全站统一自绘设计系统开关（单一真源代理至 [SolSwitchVisual]，遵循 `SolControlSpec` 42×24dp 轨道 + 18dp 滑块 + 3dp 呼吸边距）。
 */
@Composable
fun GaliaisSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val d = D
    val haptics = rememberSolbraidHaptics()
    val trackShape = if (d.cardStyle == "hardware_tactile") d.shape(5.dp) else CircleShape
    if (onCheckedChange != null) {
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
                    interactionSource = interaction,
                    indication = null,
                    role = Role.Switch,
                    onValueChange = { next ->
                        haptics.segmentTick()
                        onCheckedChange(next)
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            SolSwitchVisual(checked = checked, enabled = enabled, pressed = pressed)
        }
    } else {
        SolSwitchVisual(checked = checked, enabled = enabled, modifier = modifier)
    }
}

/**
 * 全站统一自绘设计系统复选框（单一真源代理至 [SolCheckboxVisual]，遵循 `SolControlSpec` 18dp 精细框 / 36dp 触控热区）。
 */
@Composable
fun GaliaisCheckbox(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)? = null,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val d = D
    val haptics = rememberSolbraidHaptics()
    if (onCheckedChange != null) {
        val interaction = remember { MutableInteractionSource() }
        Box(
            modifier = modifier
                .size(SolControlSpec.ChoiceTouchSize)
                .solPressScale(interaction, enabled = enabled, pressedScale = 0.90f)
                .clip(d.controlShape)
                .semantics { if (!enabled) disabled() }
                .toggleable(
                    value = checked,
                    enabled = enabled,
                    interactionSource = interaction,
                    indication = null,
                    role = Role.Checkbox,
                    onValueChange = { next ->
                        haptics.clockTick()
                        onCheckedChange(next)
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            SolCheckboxVisual(checked = checked, enabled = enabled)
        }
    } else {
        SolCheckboxVisual(checked = checked, enabled = enabled, modifier = modifier)
    }
}

/**
 * 全站统一自绘设计系统单选框（单一真源代理至 [SolRadioVisual]，遵循 `SolControlSpec` 18dp 实心填充环 + 7dp 反白芯 / 36dp 触控热区）。
 */
@Composable
fun GaliaisRadio(
    selected: Boolean,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val d = D
    val haptics = rememberSolbraidHaptics()
    if (onClick != null) {
        val interaction = remember { MutableInteractionSource() }
        Box(
            modifier = modifier
                .size(SolControlSpec.ChoiceTouchSize)
                .solPressScale(interaction, enabled = enabled, pressedScale = 0.90f)
                .clip(d.controlShape)
                .semantics {
                    this.selected = selected
                    if (!enabled) disabled()
                }
                .selectable(
                    selected = selected,
                    enabled = enabled,
                    interactionSource = interaction,
                    indication = null,
                    role = Role.RadioButton,
                    onClick = {
                        haptics.segmentTick()
                        onClick()
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            SolRadioVisual(selected = selected, enabled = enabled)
        }
    } else {
        SolRadioVisual(selected = selected, enabled = enabled, modifier = modifier)
    }
}

/** 全站统一自绘滑块（代理至 [SolSlider]，替代裸 Material 3 带断层/停止圆点的 `Slider`）。 */
@Composable
fun GaliaisSlider(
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
    SolSlider(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        enabled = enabled,
        valueRange = valueRange,
        steps = steps,
        onValueChangeFinished = onValueChangeFinished,
        activeColor = activeColor,
        inactiveTrackColor = inactiveTrackColor,
    )
}

@Composable
fun GaliaisProgressBar(
    modifier: Modifier = Modifier,
    thin: Boolean = true,
    progress: Float? = null,
    color: Color = G.accent,
    trackColor: Color = if (D.material) G.accentContainer else G.surfaceSubtle,
    shape: Shape = if (thin) RectangleShape else CircleShape,
) {
    SolLinearProgress(
        progress = progress,
        modifier = modifier,
        color = color,
        trackColor = trackColor,
        height = if (thin) 2.dp else 6.dp,
        shape = shape,
    )
}

/** 主操作悬浮按钮：统一自绘表面（含按压微缩放、触觉反馈、高对比主色与清晰边界，全主题零裸 M3 FAB 割裂）。 */
@Composable
fun PrimaryFab(text: String, icon: ImageVector, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val g = G
    val d = D
    val haptics = rememberSolbraidHaptics()
    val interaction = remember { MutableInteractionSource() }
    val useContainer = d.material || d.buttonStyle == "tonal_soft"
    val container = if (useContainer) g.accentContainer else g.accent
    val contentColor = if (useContainer) g.onAccentContainer else g.onAccent
    val borderColor = if (useContainer) {
        g.accent.copy(alpha = if (g.dark) 0.36f else 0.22f)
    } else {
        g.borderStrong.copy(alpha = if (g.dark) 0.32f else 0.14f)
    }
    Surface(
        onClick = {
            haptics.confirm()
            onClick()
        },
        interactionSource = interaction,
        modifier = modifier
            .solPressScale(interaction, enabled = true, pressedScale = 0.95f)
            .semantics { contentDescription = text },
        shape = d.fabShape,
        color = container,
        contentColor = contentColor,
        border = BorderStroke(if (d.cardStyle == "hardware_tactile") 1.1.dp else 0.75.dp, borderColor),
        shadowElevation = 0.dp,
        tonalElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .defaultMinSize(minHeight = 44.dp)
                .padding(horizontal = 16.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * 拦截内部滚动容器向上滑到底部后的负向余量，避免 Material3 1.5 ModalBottomSheet 的
 * AnchoredDraggable 收到上冲嵌套滚动增量引发抖动（b/486562294），同时完全保留向下拖拽关闭手势。
 */
private val BottomSheetUpwardOverscrollGuard = object : NestedScrollConnection {
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
        if (available.y < 0f) Offset(0f, available.y) else Offset.Zero

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity =
        if (available.y < 0f) Velocity(0f, available.y) else Velocity.Zero
}

/** 底部抽屉：统一形状、底色与拖动手柄，并关闭系统默认 DialogWindow 切窗动画/双重 dim 以保持 120Hz 丝滑。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GaliaisSheet(onDismissRequest: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    KeepHighRefreshWhile(state.isVisible && state.targetValue != state.currentValue)
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        modifier = Modifier.statusBarsPadding(),
        sheetState = state,
        shape = D.sheetShape,
        containerColor = G.surface,
        contentColor = G.ink,
        tonalElevation = 0.dp,
        scrimColor = Color.Black.copy(alpha = if (G.dark) 0.56f else 0.34f),
        // Material3 1.5 默认 modalWindowInsets 包含 Top 状态栏并通过 SheetWindowInsets(state) 动态读取 offset，
        // 当抽屉内容高度接近屏幕高度时会形成 offset ↔ 顶部内边距 ↔ 实测高度 ↔ Expanded 锚点 的高频上下振荡闭环；
        // 外层使用静态 statusBarsPadding() 避让状态栏，内容区关闭动态 insets（底部由各抽屉内部显式处理 navigationBarsPadding/imePadding）。
        contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
        dragHandle = {
            Box(
                modifier = Modifier.padding(top = 10.dp, bottom = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .width(34.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(G.borderStrong.copy(alpha = if (G.dark) 0.65f else 0.55f)),
                )
            }
        },
    ) {
        SyncTransparentModalDialogWindow()
        CompositionLocalProvider(LocalFlatCardContext provides true) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .nestedScroll(BottomSheetUpwardOverscrollGuard),
                content = content,
            )
        }
    }
}

@Composable
fun GaliaisSnackbarHost(hostState: SnackbarHostState) {
    SnackbarHost(hostState) { data ->
        Surface(
            modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .fillMaxWidth(),
            shape = D.shape(if (D.material) 10.dp else 12.dp),
            color = G.inverseSurface,
            contentColor = G.inverseOnSurface,
            border = BorderStroke(0.75.dp, G.borderStrong.copy(alpha = if (G.dark) 0.45f else 0.24f)),
            shadowElevation = 0.dp,
            tonalElevation = 0.dp,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = data.visuals.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = G.inverseOnSurface,
                    modifier = Modifier.weight(1f),
                )
                data.visuals.actionLabel?.let { actionLabel ->
                    Text(
                        text = actionLabel,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = G.inverseOnSurface,
                        modifier = Modifier
                            .clip(D.shape(8.dp))
                            .background(G.inverseOnSurface.copy(alpha = 0.14f))
                            .clickable(role = Role.Button) { data.performAction() }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
                if (data.visuals.withDismissAction) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .semantics { contentDescription = "关闭" }
                            .clickable(role = Role.Button) { data.dismiss() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            GaliaisIcons.Close,
                            contentDescription = null,
                            tint = G.inverseOnSurface.copy(alpha = 0.72f),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
    }
}

/** 代码正文：可选行号栏（不随横向滚动），字号随代码字号令牌缩放。 */
@Composable
fun CodeContent(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    baseSize: Float = 12.5f,
    contentPadding: Dp = 12.dp,
    softWrap: Boolean = false,
) {
    val d = D
    val fontSize = d.codeSize(baseSize)
    val lineHeight = d.codeSize(baseSize * 1.52f)
    if (text.length > 8_000 || text.text.count { it == '\n' } >= 80) {
        LazyCodeContent(text, modifier, baseSize, contentPadding, softWrap)
        return
    }
    val totalLines = remember(text.text) { text.text.count { it == '\n' } + 1 }
    val expandedLongState = remember { androidx.compose.runtime.mutableStateOf(false) }
    val expandedLong = expandedLongState.value
    val collapseLimit = 80
    val shouldCollapse = totalLines > collapseLimit && !expandedLong
    val displayText = remember(text, shouldCollapse) {
        if (!shouldCollapse) text
        else {
            var cut = 0
            var seen = 0
            val raw = text.text
            while (cut < raw.length && seen < collapseLimit) {
                val nl = raw.indexOf('\n', cut)
                if (nl < 0) { cut = raw.length; break }
                cut = nl + 1
                seen++
            }
            text.subSequence(0, cut.coerceAtMost(text.length))
        }
    }
    val shownLines = if (shouldCollapse) collapseLimit else totalLines
    val gutterText = remember(shownLines) { (1..shownLines).joinToString("\n") }
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth()) {
            if (d.codeLineNumbers && !softWrap) {
                Text(
                    gutterText,
                    fontFamily = Mono,
                    fontSize = fontSize,
                    lineHeight = lineHeight,
                    color = G.codeMuted.copy(alpha = 0.7f),
                    textAlign = TextAlign.End,
                    modifier = Modifier.padding(start = contentPadding, top = contentPadding, bottom = contentPadding, end = 4.dp),
                )
            }
            Box(Modifier.weight(1f).let { m -> if (softWrap) m else m.horizontalScroll(rememberScrollState()) }) {
                Text(
                    displayText,
                    fontFamily = Mono,
                    fontSize = fontSize,
                    lineHeight = lineHeight,
                    softWrap = softWrap,
                    modifier = Modifier.padding(contentPadding),
                )
            }
        }
        if (totalLines > collapseLimit) {
            Hairline()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(G.codeHeader.copy(alpha = 0.55f))
                    .clickable { expandedLongState.value = !expandedLongState.value }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (expandedLong) "收起长代码（仅显示前 $collapseLimit 行）" else "展开全部 $totalLines 行代码（剩余 ${totalLines - collapseLimit} 行）",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = G.accent,
                )
            }
        }
    }
}

/** 统一的二级子页面脚手架：同时适配 Material 3 顶栏层次与 GALIAIS 极细分割线顶栏。 */
@Composable
fun SubPageScaffold(
    title: String,
    onBack: () -> Unit,
    snackbar: SnackbarHostState? = null,
    loading: Boolean = false,
    scrollable: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
    actions: @Composable RowScope.() -> Unit = {},
    floatingActionButton: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val scrollState = rememberScrollState()
    val showTopDivider by remember(scrollable) { derivedStateOf { scrollable && scrollState.value > 0 } }
    Scaffold(
        containerColor = Color.Transparent,
        modifier = Modifier.fillMaxSize().galiaisCanvasBackground(),
        snackbarHost = { snackbar?.let { GaliaisSnackbarHost(it) } },
        floatingActionButton = floatingActionButton,
        topBar = {
            Column(Modifier.fillMaxWidth()) {
                GaliaisTopBar(
                    title = title,
                    onBack = onBack,
                    loading = loading,
                    applyStatusBarPadding = true,
                    actions = actions,
                )
                if (showTopDivider) Hairline()
            }
        },
    ) { padding ->
        val layoutDirection = LocalLayoutDirection.current
        val padStart = padding.calculateStartPadding(layoutDirection)
        val padTop = padding.calculateTopPadding()
        val padEnd = padding.calculateEndPadding(layoutDirection)
        val navBottom = padding.calculateBottomPadding()
        val consumedOuterInsets = PaddingValues(
            start = padStart,
            top = padTop,
            end = padEnd,
            bottom = if (scrollable) 0.dp else navBottom,
        )
        val baseMod = Modifier
            .fillMaxSize()
            .padding(start = padStart, top = padTop, end = padEnd, bottom = if (scrollable) 0.dp else navBottom)
            .consumeWindowInsets(consumedOuterInsets)
            .imePadding()
        if (scrollable) {
            Column(
                modifier = baseMod
                    .solVerticalScrollFade(
                        state = scrollState,
                        topFadeHeight = 0.dp,
                        bottomFadeHeight = if (navBottom > 0.dp) 12.dp else 0.dp,
                    )
                    .verticalScroll(scrollState)
                    .padding(
                        start = contentPadding.calculateStartPadding(layoutDirection),
                        top = contentPadding.calculateTopPadding(),
                        end = contentPadding.calculateEndPadding(layoutDirection),
                        bottom = contentPadding.calculateBottomPadding() + navBottom + 12.dp,
                    ),
                verticalArrangement = Arrangement.spacedBy(D.space(10.dp)),
                content = content,
            )
        } else {
            Column(
                modifier = baseMod.padding(contentPadding),
                verticalArrangement = Arrangement.spacedBy(D.space(10.dp)),
                content = content,
            )
        }
    }
}

/** 设置页分类导航行：带着色图标角标、标题、实时状态摘要、可选右侧角标与右箭头。 */
@Composable
fun SettingsNavRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    iconTint: Color = G.accent,
    iconBg: Color = G.accentContainer,
    badge: String? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = D.space(12.dp)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val iconShape = D.shape(if (D.material) 11.dp else 9.dp)
        val iconBorderColor = if (iconBg == G.surfaceSubtle) G.border.copy(alpha = 0.72f) else iconTint.copy(alpha = if (G.dark) 0.22f else 0.14f)
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(iconShape)
                .background(iconBg)
                .border(0.65.dp, iconBorderColor, iconShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(17.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.5.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = G.ink,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = G.inkMuted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (badge != null) {
            TagPill(badge, fg = iconTint, bg = iconBg)
        }
        Icon(GaliaisIcons.ChevronRight, contentDescription = null, tint = G.inkSubtle, modifier = Modifier.size(16.dp))
    }
}

/** 整行可点的设置开关行，支持可选左侧图标；内置宽裕图文间距、省略防挤压与触觉反馈。 */
@Composable
fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    val haptics = rememberSolbraidHaptics()
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 44.dp)
            .clip(D.shape(10.dp))
            .toggleable(
                value = checked,
                enabled = enabled,
                interactionSource = interaction,
                indication = null,
                role = Role.Switch,
                onValueChange = { next ->
                    haptics.segmentTick()
                    onCheckedChange(next)
                },
            )
            .padding(horizontal = 2.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (icon != null) {
            val iconShape = D.shape(if (D.material) 11.dp else 9.dp)
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(iconShape)
                    .background(G.surfaceSubtle)
                    .border(0.65.dp, G.border.copy(alpha = 0.72f), iconShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(17.dp))
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = if (enabled) G.ink else G.inkSubtle,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = G.inkMuted,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        GaliaisSwitch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

/** 主题自适应搜索栏（编辑风极细描边；Material 3 为 tonal 填充搜索条）。 */
@Composable
fun SearchBar(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = D.shape(if (D.material) 28.dp else 11.dp)
    val reducedMotion = LocalReducedMotion.current
    val searchDur = SolMotionTokens.resolveDuration(SolMotionTokens.MICRO_MS, reducedMotion)
    val bg by animateColorAsState(
        targetValue = when {
            D.material -> MaterialTheme.colorScheme.surfaceContainerHigh
            focused -> G.surface
            else -> lerp(G.surface, G.surfaceSubtle, if (G.dark) 0.46f else 0.44f)
        },
        animationSpec = tween(searchDur),
        label = "searchBg",
    )
    val borderColor by animateColorAsState(
        targetValue = when {
            focused -> G.accent
            D.material -> G.border.copy(alpha = 0f)
            else -> G.border.copy(alpha = if (G.dark) 0.85f else 0.88f)
        },
        animationSpec = tween(searchDur),
        label = "searchBorder",
    )
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = bg,
        border = if (borderColor.alpha <= 0.005f) null else BorderStroke(if (focused) D.borderFocused else D.borderWidth, borderColor),
        shadowElevation = 0.dp,
        tonalElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 42.dp).padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(GaliaisIcons.Search, contentDescription = null, tint = if (focused) G.accent else G.inkMuted, modifier = Modifier.size(18.dp))
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) {
                    Text(placeholder, style = MaterialTheme.typography.bodyMedium, color = G.inkSubtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = G.ink),
                    cursorBrush = SolidColor(G.accent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { focused = it.isFocused }
                        .semantics { contentDescription = placeholder },
                )
            }
            if (value.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .semantics { contentDescription = "清除搜索" }
                        .clickable(role = Role.Button) { onValueChange("") },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier.size(22.dp).clip(CircleShape).background(G.surfaceSubtle),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(GaliaisIcons.Close, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(12.dp))
                    }
                }
            }
        }
    }
}

/** Scroll to the latest message; running turns show animated dots and idle turns show a down arrow with tactile press feedback. */
@Composable
fun ScrollToBottomFab(onClick: () -> Unit, modifier: Modifier = Modifier, running: Boolean = false) {
    val haptics = rememberSolbraidHaptics()
    val interaction = remember { MutableInteractionSource() }
    Surface(
        onClick = {
            haptics.threshold()
            onClick()
        },
        interactionSource = interaction,
        modifier = modifier
            .size(40.dp)
            .solPressScale(interaction, enabled = true, pressedScale = 0.92f)
            .testTag("scroll-to-latest")
            .semantics {
                contentDescription = "回到底部"
                stateDescription = if (running) "任务运行中" else "回到底部"
            },
        shape = CircleShape,
        color = if (D.material) MaterialTheme.colorScheme.secondaryContainer else G.surfaceElevated,
        contentColor = if (D.material) MaterialTheme.colorScheme.onSecondaryContainer else G.ink,
        border = BorderStroke(0.85.dp, G.borderStrong.copy(alpha = if (G.dark) 0.72f else 0.56f)),
        shadowElevation = 0.dp,
        tonalElevation = 0.dp,
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (running) {
                TypingWaveDots(G.accent, dotSize = 4.5.dp, modifier = Modifier.testTag("scroll-running-dots"))
            } else {
                Icon(GaliaisIcons.ArrowDown, contentDescription = null, modifier = Modifier.size(17.dp).testTag("scroll-idle-arrow"))
            }
        }
    }
}


/**
 * 统一主题适配的下拉/上下文悬浮菜单（遵循 Solbraid Design System v2.0 Popover 规范）：
 * - 普通上下文菜单（`matchAnchorWidth = false`）按内容自然宽度紧凑包裹（`164..248dp` + `IntrinsicSize.Max`），
 *   零全屏灰罩、自动右缘对齐触发按钮、严格同心圆角（`popupRadius` / `menuRowRadius`）与克制物理影；
 * - 表单下拉选择器（`matchAnchorWidth = true`）严格对齐触发框宽度。
 */
@Composable
fun GaliaisDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset(0.dp, 4.dp),
    matchAnchorWidth: Boolean = false,
    preferAbove: Boolean = false,
    alignEnd: Boolean = false,
    minWidth: Dp = SolControlSpec.MenuMinWidth,
    maxWidth: Dp = SolControlSpec.MenuMaxWidth,
    maxHeight: Dp? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    GaliaisAnchoredPopover(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        preferAbove = preferAbove,
        alignEnd = alignEnd,
        matchAnchorWidth = matchAnchorWidth,
        shrinkWrapWidth = !matchAnchorWidth,
        minWidth = minWidth,
        maxWidth = maxWidth,
        contentPadding = PaddingValues(vertical = 3.dp),
        maxHeight = maxHeight,
        content = content,
    )
}

/** 悬浮菜单内缩分割线（左右内缩 10dp，避免分割线顶穿菜单外框）。 */
@Composable
fun MenuDivider(modifier: Modifier = Modifier) {
    Hairline(modifier = modifier.padding(horizontal = 10.dp, vertical = 3.dp))
}

internal data class PopoverVerticalPlacement(val y: Int, val maxHeight: Int)

/** Share the same anchor-side budget between popup measurement and placement. */
internal fun popoverVerticalPlacement(
    anchorBounds: IntRect,
    windowHeight: Int,
    popupHeight: Int,
    maxHeight: Int,
    preferAbove: Boolean,
    marginPx: Int,
    gapPx: Int,
    topInsetPx: Int = 0,
): PopoverVerticalPlacement {
    val windowBottom = windowHeight.coerceAtLeast(0)
    val top = (topInsetPx + marginPx).coerceIn(0, windowBottom)
    val bottom = (windowBottom - marginPx).coerceIn(top, windowBottom)
    val availableHeight = bottom - top
    val above = (anchorBounds.top - gapPx - top).coerceIn(0, availableHeight)
    val below = (bottom - anchorBounds.bottom - gapPx).coerceIn(0, availableHeight)
    val heightLimit = maxHeight.coerceAtLeast(0)
    val desiredHeight = if (heightLimit == 0) 0 else popupHeight.coerceIn(1, heightLimit)
    val placeAbove = when {
        preferAbove && above >= desiredHeight -> true
        !preferAbove && below >= desiredHeight -> false
        above >= desiredHeight -> true
        below >= desiredHeight -> false
        above == below -> preferAbove
        else -> above > below
    }
    val budget = minOf(heightLimit, if (placeAbove) above else below)
    // Keep the current measurement visible while a smaller budget triggers remeasurement.
    val height = popupHeight.coerceIn(0, availableHeight)
    val desiredY = if (placeAbove) anchorBounds.top - gapPx - height else anchorBounds.bottom + gapPx
    return PopoverVerticalPlacement(
        y = desiredY.coerceIn(top, (bottom - height).coerceAtLeast(top)),
        maxHeight = budget,
    )
}

internal fun computePopoverSideBudget(
    anchorBounds: IntRect,
    windowHeight: Int,
    maxHeight: Int,
    marginPx: Int,
    gapPx: Int,
    topInsetPx: Int = 0,
): Int {
    val windowBottom = windowHeight.coerceAtLeast(0)
    val top = (topInsetPx + marginPx).coerceIn(0, windowBottom)
    val bottom = (windowBottom - marginPx).coerceIn(top, windowBottom)
    val availableHeight = bottom - top
    val above = (anchorBounds.top - gapPx - top).coerceIn(0, availableHeight)
    val below = (bottom - anchorBounds.bottom - gapPx).coerceIn(0, availableHeight)
    val largerSide = maxOf(above, below)
    val effectiveSide = if (largerSide > 0) largerSide else availableHeight
    return minOf(maxHeight.coerceAtLeast(0), effectiveSide)
}

private class PopoverAnchorHolder {
    var parentCoords: LayoutCoordinates? = null
    var lastWindowRect: IntRect? = null
}

private class InWindowPopoverEntry(
    val id: Any,
    val anchorHolder: PopoverAnchorHolder,
    preferAbove: Boolean,
    alignEnd: Boolean,
    matchAnchorWidth: Boolean,
    shrinkWrapWidth: Boolean,
    minWidth: Dp,
    maxWidth: Dp,
    contentPadding: PaddingValues,
    maxHeight: Dp?,
    onDismissRequest: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    var preferAbove by mutableStateOf(preferAbove)
    var alignEnd by mutableStateOf(alignEnd)
    var matchAnchorWidth by mutableStateOf(matchAnchorWidth)
    var shrinkWrapWidth by mutableStateOf(shrinkWrapWidth)
    var minWidth by mutableStateOf(minWidth)
    var maxWidth by mutableStateOf(maxWidth)
    var contentPadding by mutableStateOf(contentPadding)
    var maxHeight by mutableStateOf(maxHeight)
    var onDismissRequest by mutableStateOf(onDismissRequest)
    var content by mutableStateOf(content)
    var layoutTick by mutableIntStateOf(0)
}

@Stable
private class InWindowPopoverHostState(val windowView: android.view.View) {
    val entries = mutableStateListOf<InWindowPopoverEntry>()
    var hostCoords: LayoutCoordinates? = null
    var lastHostSize: IntSize = IntSize.Zero
    var hostLayoutTick by mutableIntStateOf(0)

    fun upsert(entry: InWindowPopoverEntry) {
        if (entries.none { it === entry }) entries.add(entry)
    }

    fun remove(entry: InWindowPopoverEntry) {
        entries.remove(entry)
    }
}

private val LocalInWindowPopoverHost = compositionLocalOf<InWindowPopoverHostState?> { null }

/**
 * 同窗口浮层宿主：将锚点悬浮菜单直接渲染在当前 Activity 窗口顶层，
 * 避免独立 focusable PopupWindow 抢占窗口焦点导致软键盘瞬间收起与底部栏跳动割裂。
 */
@Composable
fun InWindowPopoverHost(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val view = LocalView.current
    val host = remember(view) { InWindowPopoverHostState(view) }
    val modalHost = remember(view) { InWindowModalHostState(view) }
    CompositionLocalProvider(
        LocalInWindowPopoverHost provides host,
        LocalInWindowModalHost provides modalHost,
    ) {
        Box(
            modifier = modifier.onGloballyPositioned { coords ->
                host.hostCoords = coords
                if (host.entries.isNotEmpty() && coords.size != host.lastHostSize) {
                    host.lastHostSize = coords.size
                    host.hostLayoutTick++
                }
            },
        ) {
            content()
            if (host.entries.isNotEmpty()) {
                val topEntry = host.entries.last()
                val topIndex = host.entries.lastIndex
                BackHandler(enabled = modalHost.entries.isEmpty()) { topEntry.onDismissRequest() }
                host.entries.forEachIndexed { idx, entry ->
                    key(entry.id) {
                        InWindowAnchoredPopoverLayer(
                            host = host,
                            entry = entry,
                            stackDepth = (topIndex - idx).coerceAtLeast(0),
                        )
                    }
                }
            }
            InWindowModalOverlay(modalHost)
        }
    }
}

@Composable
private fun InWindowAnchoredPopoverLayer(
    host: InWindowPopoverHostState,
    entry: InWindowPopoverEntry,
    stackDepth: Int = 0,
) {
    val density = LocalDensity.current
    val gapPx = with(density) { 6.dp.roundToPx() }
    val marginPx = with(density) { 12.dp.roundToPx() }
    val rightSnapThresholdPx = with(density) { 76.dp.roundToPx() }
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val requestedMaxHeight = (entry.maxHeight ?: (screenHeight * 0.62f).coerceIn(180.dp, 460.dp)).coerceAtLeast(0.dp)
    val requestedMaxHeightPx = with(density) { requestedMaxHeight.roundToPx() }
    val topInsetPx = WindowInsets.safeDrawing.getTop(density)
    val bottomInsetPx = maxOf(WindowInsets.safeDrawing.getBottom(density), WindowInsets.ime.getBottom(density))
    val reducedMotion = LocalReducedMotion.current
    val popProgress = remember(entry.id) { androidx.compose.animation.core.Animatable(if (reducedMotion) 1f else 0f) }
    LaunchedEffect(entry.id, reducedMotion) {
        if (reducedMotion) popProgress.snapTo(1f)
        else popProgress.animateTo(1f, tween(durationMillis = SolMotionTokens.MICRO_MS, easing = GaliaisMotion.SnappyEaseOut))
    }
    val liftPx = with(density) { (if (entry.preferAbove) 6.dp else -6.dp).toPx() }
    var resolvedPivotX by remember(entry.id) {
        mutableStateOf(
            when {
                entry.matchAnchorWidth -> 0.5f
                entry.alignEnd -> 0.88f
                else -> 0.12f
            },
        )
    }

    Box(Modifier.fillMaxSize()) {
        // 透明点击屏障（规范：锚定轻浮层绝不施加全屏灰罩，仅拦截外部点击且不夺走输入框焦点）。
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(entry.id) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        entry.onDismissRequest()
                    }
                },
        )
        Layout(
            modifier = Modifier.fillMaxSize(),
            content = {
                Box(
                    modifier = Modifier
                        .popupMenuStackDepth(stackDepth)
                        .graphicsLayer {
                            val p = popProgress.value
                            alpha = p
                            val s = 0.94f + 0.06f * p
                            scaleX = s
                            scaleY = s
                            translationY = liftPx * (1f - p)
                            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(
                                pivotFractionX = resolvedPivotX,
                                pivotFractionY = if (entry.preferAbove) 1f else 0f,
                            )
                        }
                        .pointerInput(entry.id) {
                            // 阻断浮层内部空白区域向后方透明屏障冒泡，同时不消费事件，内部点击与滚动完全正常。
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false)
                            }
                        },
                ) {
                    GaliaisAnchoredPopoverSurface(
                        minWidth = entry.minWidth,
                        maxWidth = entry.maxWidth,
                        matchAnchorWidth = entry.matchAnchorWidth,
                        shrinkWrapWidth = entry.shrinkWrapWidth,
                        contentPadding = entry.contentPadding,
                        maxScrollHeight = null,
                        inPopupWindow = false,
                        content = entry.content,
                    )
                }
            },
        ) { measurables, constraints ->
            // 读取布局版本以响应 IME 动画或窗口尺寸变化，仅触发布局重算不触发重组。
            entry.layoutTick
            host.hostLayoutTick
            val hostCoords = host.hostCoords
            val anchorCoords = entry.anchorHolder.parentCoords
            val windowWidth = constraints.maxWidth
            val windowHeight = constraints.maxHeight
            if (hostCoords == null || !hostCoords.isAttached || anchorCoords == null || !anchorCoords.isAttached ||
                windowWidth <= 0 || windowHeight <= 0
            ) {
                return@Layout layout(windowWidth.coerceAtLeast(0), windowHeight.coerceAtLeast(0)) {}
            }
            val box = hostCoords.localBoundingBoxOf(anchorCoords, clipBounds = false)
            val anchorBounds = IntRect(
                left = box.left.roundToInt(),
                top = box.top.roundToInt(),
                right = box.right.roundToInt(),
                bottom = box.bottom.roundToInt(),
            )
            val visibleBottomPx = (windowHeight - bottomInsetPx).coerceAtLeast(0)
            val effectiveWindowHeight = minOf(windowHeight, visibleBottomPx)
            val sideBudget = computePopoverSideBudget(
                anchorBounds = anchorBounds,
                windowHeight = effectiveWindowHeight,
                maxHeight = requestedMaxHeightPx,
                marginPx = marginPx,
                gapPx = gapPx,
                topInsetPx = topInsetPx,
            ).coerceAtLeast(1)
            val maxW = (windowWidth - 2 * marginPx).coerceAtLeast(1)
            val minW = with(density) { entry.minWidth.roundToPx() }.coerceIn(0, maxW)
            val matchedW = anchorBounds.width.coerceIn(minW, maxW)
            val measureConstraints = if (entry.matchAnchorWidth && anchorBounds.width > 0) {
                constraints.copy(minWidth = matchedW, maxWidth = matchedW, minHeight = 0, maxHeight = sideBudget)
            } else {
                constraints.copy(minWidth = 0, maxWidth = maxW, minHeight = 0, maxHeight = sideBudget)
            }
            val placeable = measurables.first().measure(measureConstraints)
            val autoAlignEnd = !entry.matchAnchorWidth && !entry.alignEnd &&
                anchorBounds.width < (windowWidth * 0.45f).roundToInt() &&
                ((anchorBounds.left + anchorBounds.right) / 2) > (windowWidth / 2)
            val effectiveAlignEnd = entry.alignEnd || autoAlignEnd
            val targetPivot = when {
                entry.matchAnchorWidth -> 0.5f
                effectiveAlignEnd -> 0.88f
                else -> 0.12f
            }
            if (resolvedPivotX != targetPivot) resolvedPivotX = targetPivot
            val snapToRightEdge = effectiveAlignEnd &&
                placeable.width >= (windowWidth * 0.65f).roundToInt() &&
                (windowWidth - anchorBounds.right) <= rightSnapThresholdPx
            val desiredX = when {
                entry.matchAnchorWidth -> anchorBounds.left
                snapToRightEdge -> windowWidth - placeable.width - marginPx
                effectiveAlignEnd -> anchorBounds.right - placeable.width
                else -> anchorBounds.left
            }
            val maxX = (windowWidth - placeable.width - marginPx).coerceAtLeast(marginPx)
            val x = desiredX.coerceIn(marginPx, maxX)
            val placement = popoverVerticalPlacement(
                anchorBounds = anchorBounds,
                windowHeight = effectiveWindowHeight,
                popupHeight = placeable.height,
                maxHeight = requestedMaxHeightPx,
                preferAbove = entry.preferAbove,
                marginPx = marginPx,
                gapPx = gapPx,
                topInsetPx = topInsetPx,
            )
            layout(windowWidth, windowHeight) {
                placeable.placeRelative(x, placement.y)
            }
        }
    }
}

@Composable
private fun GaliaisAnchoredPopoverSurface(
    minWidth: Dp,
    maxWidth: Dp,
    matchAnchorWidth: Boolean = false,
    shrinkWrapWidth: Boolean = false,
    contentPadding: PaddingValues,
    maxScrollHeight: Dp?,
    inPopupWindow: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    val g = G
    val d = D
    val isHardware = d.cardStyle == "hardware_tactile"
    val tokens = resolveSolPopoverSurfaceTokens(g)

    val widthMod = if (matchAnchorWidth && !inPopupWindow) {
        Modifier.fillMaxWidth()
    } else {
        Modifier.widthIn(min = minWidth, max = maxWidth)
    }
    val outerMod = Modifier
        .then(if (inPopupWindow) Modifier.padding(horizontal = 4.dp, vertical = 4.dp) else Modifier)
        .then(widthMod)
        .analyticalGlassShadow(
            cornerRadius = d.popupRadius,
            blurRadius = 14.dp,
            offsetY = 4.dp,
            color = tokens.shadowColor,
            enabled = !inPopupWindow && !isHardware,
        )

    Surface(
        modifier = outerMod,
        shape = d.popupShape,
        color = tokens.background,
        border = BorderStroke(
            if (isHardware) 1.15.dp else 0.8.dp,
            tokens.border,
        ),
        shadowElevation = if (inPopupWindow) (if (isHardware) 2.dp else 8.dp) else 0.dp,
        tonalElevation = 0.dp,
    ) {
        CompositionLocalProvider(LocalFlatCardContext provides true) {
            Box(
                modifier = Modifier
                    .then(if (maxScrollHeight != null) Modifier.heightIn(max = maxScrollHeight) else Modifier)
                    .verticalScroll(rememberScrollState()),
            ) {
                Column(
                    modifier = Modifier
                        .then(
                            when {
                                matchAnchorWidth && !inPopupWindow -> Modifier.fillMaxWidth()
                                shrinkWrapWidth -> Modifier.width(IntrinsicSize.Max)
                                else -> Modifier.fillMaxWidth()
                            },
                        )
                        .padding(contentPadding),
                    verticalArrangement = Arrangement.spacedBy(SolControlSpec.MenuItemGap),
                    content = content,
                )
            }
        }
    }
}

/**
 * 紧贴锚点的主题悬浮卡（用于聊天底部 `+`、权限、模型切换与上下文用量浮窗）：
 * 优先挂载到同窗口 [InWindowPopoverHost]（切换模型/权限时不关闭软键盘、不跳动），
 * 在独立 Dialog/BottomSheet 窗口内自动回退到原生 `Popup`。
 */
@Composable
fun GaliaisAnchoredPopover(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    preferAbove: Boolean = true,
    alignEnd: Boolean = false,
    matchAnchorWidth: Boolean = false,
    shrinkWrapWidth: Boolean = false,
    minWidth: Dp = SolControlSpec.MenuMinWidth,
    maxWidth: Dp = 304.dp,
    contentPadding: PaddingValues = PaddingValues(SolControlSpec.MenuContainerPadding),
    maxHeight: Dp? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val host = LocalInWindowPopoverHost.current
    val currentView = LocalView.current
    val useInWindow = host != null && host.windowView === currentView
    if (useInWindow) {
        val anchorHolder = remember { PopoverAnchorHolder() }
        val expandedState = rememberUpdatedState(expanded)
        val entry = remember {
            InWindowPopoverEntry(
                id = Any(),
                anchorHolder = anchorHolder,
                preferAbove = preferAbove,
                alignEnd = alignEnd,
                matchAnchorWidth = matchAnchorWidth,
                shrinkWrapWidth = shrinkWrapWidth,
                minWidth = minWidth,
                maxWidth = maxWidth,
                contentPadding = contentPadding,
                maxHeight = maxHeight,
                onDismissRequest = onDismissRequest,
                content = content,
            )
        }
        Spacer(
            Modifier
                .size(0.dp)
                .onGloballyPositioned { coords ->
                    val parent = coords.parentLayoutCoordinates
                    anchorHolder.parentCoords = parent
                    if (expandedState.value && parent != null && parent.isAttached) {
                        val rootBox = host.hostCoords?.takeIf { it.isAttached }?.localBoundingBoxOf(parent, clipBounds = false)
                        val rect = rootBox?.let {
                            IntRect(it.left.roundToInt(), it.top.roundToInt(), it.right.roundToInt(), it.bottom.roundToInt())
                        }
                        if (rect != anchorHolder.lastWindowRect) {
                            anchorHolder.lastWindowRect = rect
                            entry.layoutTick++
                        }
                    }
                },
        )
        if (expanded) {
            SideEffect {
                entry.preferAbove = preferAbove
                entry.alignEnd = alignEnd
                entry.matchAnchorWidth = matchAnchorWidth
                entry.shrinkWrapWidth = shrinkWrapWidth
                entry.minWidth = minWidth
                entry.maxWidth = maxWidth
                entry.contentPadding = contentPadding
                entry.maxHeight = maxHeight
                entry.onDismissRequest = onDismissRequest
                entry.content = content
            }
            DisposableEffect(host, entry) {
                host.upsert(entry)
                onDispose { host.remove(entry) }
            }
        }
        return
    }
    var fallbackAnchorWidthPx by remember { mutableIntStateOf(0) }
    Spacer(
        Modifier
            .size(0.dp)
            .onGloballyPositioned { coords ->
                val w = coords.parentLayoutCoordinates?.size?.width ?: 0
                if (w > 0 && w != fallbackAnchorWidthPx) fallbackAnchorWidthPx = w
            },
    )
    if (!expanded) return
    val density = LocalDensity.current
    val gapPx = with(density) { 6.dp.roundToPx() }
    val marginPx = with(density) { 12.dp.roundToPx() }
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val screenWidth = LocalConfiguration.current.screenWidthDp.dp
    val requestedMaxHeight = (maxHeight ?: (screenHeight * 0.62f).coerceIn(180.dp, 460.dp)).coerceAtLeast(0.dp)
    val requestedMaxHeightPx = with(density) { requestedMaxHeight.roundToPx() }
    val windowHeightPx = LocalWindowInfo.current.containerSize.height.takeIf { it > 0 }
        ?: with(density) { screenHeight.roundToPx() }
    val topInsetPx = WindowInsets.safeDrawing.getTop(density)
    val bottomInsetPx = maxOf(WindowInsets.safeDrawing.getBottom(density), WindowInsets.ime.getBottom(density))
    val visibleBottomPx = (windowHeightPx - bottomInsetPx).coerceAtLeast(0)
    val heightBudgetPx = remember(preferAbove, requestedMaxHeightPx, visibleBottomPx, topInsetPx, marginPx) {
        mutableIntStateOf(minOf(requestedMaxHeightPx, (visibleBottomPx - topInsetPx - 2 * marginPx).coerceAtLeast(0)))
    }
    val provider = remember(preferAbove, alignEnd, matchAnchorWidth, gapPx, marginPx, requestedMaxHeightPx, visibleBottomPx, topInsetPx, heightBudgetPx) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect,
                windowSize: IntSize,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize,
            ): IntOffset {
                val autoEnd = !matchAnchorWidth && !alignEnd &&
                    anchorBounds.width < (windowSize.width * 0.45f).roundToInt() &&
                    ((anchorBounds.left + anchorBounds.right) / 2) > (windowSize.width / 2)
                val desiredX = when {
                    matchAnchorWidth -> anchorBounds.left
                    alignEnd || autoEnd -> anchorBounds.right - popupContentSize.width
                    else -> anchorBounds.left
                }
                val maxX = (windowSize.width - popupContentSize.width - marginPx).coerceAtLeast(marginPx)
                val x = desiredX.coerceIn(marginPx, maxX)
                val placement = popoverVerticalPlacement(
                    anchorBounds = anchorBounds,
                    // Popup's visible frame may already exclude the IME: intersect, never subtract twice.
                    windowHeight = minOf(windowSize.height, visibleBottomPx),
                    popupHeight = popupContentSize.height,
                    maxHeight = requestedMaxHeightPx,
                    preferAbove = preferAbove,
                    marginPx = marginPx,
                    gapPx = gapPx,
                    topInsetPx = topInsetPx,
                )
                if (heightBudgetPx.intValue != placement.maxHeight) {
                    heightBudgetPx.intValue = placement.maxHeight
                }
                return IntOffset(x, placement.y)
            }
        }
    }
    Popup(
        popupPositionProvider = provider,
        onDismissRequest = onDismissRequest,
        properties = PopupProperties(focusable = true),
    ) {
        val resolvedMaxHeight = with(density) { heightBudgetPx.intValue.toDp() }
        val maxScreenPopupWidth = (screenWidth - 24.dp).coerceAtLeast(minWidth)
        val matchedDp = if (matchAnchorWidth && fallbackAnchorWidthPx > 0) {
            with(density) { fallbackAnchorWidthPx.toDp() }.coerceIn(minWidth, maxScreenPopupWidth)
        } else null
        GaliaisAnchoredPopoverSurface(
            minWidth = matchedDp ?: minWidth,
            maxWidth = matchedDp ?: maxWidth,
            matchAnchorWidth = false,
            shrinkWrapWidth = shrinkWrapWidth && matchedDp == null,
            contentPadding = contentPadding,
            maxScrollHeight = resolvedMaxHeight.coerceAtLeast(120.dp),
            inPopupWindow = true,
            content = content,
        )
    }
}

/** 统一规范悬浮菜单项：同心圆角（`D.menuRowShape`）、固定 18dp 图标对齐槽、按压态柔和底色与触觉反馈。 */
@Composable
fun GaliaisMenuRow(
    title: String,
    onClick: () -> Unit,
    subtitle: String? = null,
    icon: ImageVector? = null,
    selected: Boolean = false,
    danger: Boolean = false,
    tintOverride: Color = Color.Unspecified,
    enabled: Boolean = true,
    trailing: @Composable (() -> Unit)? = null,
) {
    val g = G
    val d = D
    val haptics = rememberSolbraidHaptics()
    val reducedMotion = LocalReducedMotion.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val rowShape = d.menuRowShape
    val fg = when {
        !enabled -> g.inkSubtle
        tintOverride != Color.Unspecified -> tintOverride
        danger -> g.danger
        selected -> g.onAccentContainer
        else -> g.ink
    }
    val selectedBg = g.accentContainer.copy(alpha = if (g.dark) 0.48f else 0.68f)
    val pressedBg = if (danger) g.dangerTint.copy(alpha = if (g.dark) 0.65f else 0.72f) else g.surfaceSubtle.copy(alpha = if (g.dark) 0.80f else 0.88f)
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val bgState = animateColorAsState(
        targetValue = when {
            enabled && pressed -> pressedBg
            selected -> selectedBg
            else -> g.surfaceSubtle.copy(alpha = 0f)
        },
        animationSpec = tween(dur),
        label = "menuRowBg",
    )
    val borderState = animateColorAsState(
        targetValue = if (selected) g.accent.copy(alpha = if (g.dark) 0.34f else 0.24f) else g.accent.copy(alpha = 0f),
        animationSpec = tween(dur),
        label = "menuRowBorder",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = SolControlSpec.MenuRowMinHeight)
            .solAnimatedSurface(shape = rowShape, backgroundColor = bgState, borderColor = borderState, borderWidth = 0.75.dp)
            .clickable(
                enabled = enabled,
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = {
                    if (danger) haptics.reject() else haptics.clockTick()
                    onClick()
                },
            )
            .padding(horizontal = SolControlSpec.MenuRowHorizontalPadding, vertical = SolControlSpec.MenuRowVerticalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        if (icon != null) {
            Box(Modifier.size(SolControlSpec.MenuIconSlotSize), contentAlignment = Alignment.Center) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = if (tintOverride != Color.Unspecified || danger || selected) fg else g.inkMuted,
                    modifier = Modifier.size(SolControlSpec.MenuIconSize),
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.5.sp, lineHeight = 18.sp),
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = fg,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (selected) fg.copy(alpha = 0.74f) else g.inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailing != null) {
            trailing()
        } else if (selected) {
            Icon(GaliaisIcons.Check, contentDescription = null, tint = if (tintOverride != Color.Unspecified) fg else g.accent, modifier = Modifier.size(15.dp))
        }
    }
}
