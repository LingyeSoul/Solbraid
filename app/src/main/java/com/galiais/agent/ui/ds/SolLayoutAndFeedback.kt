package com.galiais.agent.ui.ds

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.ui.AmbientAnimationClock
import com.galiais.agent.ui.CardGroupPos
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.Hairline
import com.galiais.agent.ui.LocalReducedMotion
import com.galiais.agent.ui.Mono
import com.galiais.agent.ui.rememberAmbientAnimationActive
import com.galiais.agent.ui.rememberAmbientElapsedMsState
import com.galiais.agent.ui.rememberSolbraidHaptics

/**
 * Solbraid 内置组件库 Layer 2（复合卡片、折叠器、语义横幅、快捷键徽标、空态与量表 Meter）：
 * 遵循 Base UI + shadcn/ui + Cilo 的复合槽位（Compound Slots）范式。
 */

/** 复合结构卡片：统一承载 Header / Body / Footer 槽位，自动响应分组圆角与嵌套扁平上下文。 */
@Composable
fun SolCard(
    modifier: Modifier = Modifier,
    role: SolSurfaceRole = SolSurfaceRole.Card,
    groupPosition: CardGroupPos = CardGroupPos.SINGLE,
    borderColor: Color = Color.Unspecified,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    SolSurface(
        modifier = modifier.fillMaxWidth(),
        role = role,
        groupPosition = groupPosition,
        borderColor = borderColor,
        contentPadding = contentPadding,
        content = content,
    )
}

/**
 * 双层防挤压卡片头部：
 * - 第一行（信息行）：可选前缀图标 + 主副标题（`weight(1f)` 自动省略）+ 不可折行右侧统计/徽标；
 * - 第二行（可选动作条）：当传入 [actions] 时自动独立成行渲染为 [SolActionStrip]，彻底避免窄屏挤压。
 */
@Composable
fun SolCardHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    leading: @Composable (() -> Unit)? = null,
    trailing: @Composable (RowScope.() -> Unit)? = null,
    actions: @Composable (RowScope.() -> Unit)? = null,
    showBottomDivider: Boolean = false,
) {
    val d = D
    Column(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = d.space(SolSpacing.Md), vertical = d.space(10.dp)),
            verticalArrangement = Arrangement.spacedBy(d.space(SolSpacing.Xs)),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(d.space(SolSpacing.Sm)),
            ) {
                leading?.invoke()
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    SolSingleLineText(
                        text = title,
                        color = G.ink,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (!subtitle.isNullOrBlank()) {
                        SolSingleLineText(
                            text = subtitle,
                            color = G.inkMuted,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
                if (trailing != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(SolSpacing.Xs),
                        content = trailing,
                    )
                }
            }
            if (actions != null) {
                SolActionStrip(content = actions)
            }
        }
        if (showBottomDivider) {
            Hairline()
        }
    }
}

/** 复合卡片主体槽位（统一水平/垂直节奏）。 */
@Composable
fun SolCardBody(
    modifier: Modifier = Modifier,
    verticalSpacing: Dp = SolSpacing.Sm,
    content: @Composable ColumnScope.() -> Unit,
) {
    val d = D
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = d.space(SolSpacing.Md), vertical = d.space(10.dp)),
        verticalArrangement = Arrangement.spacedBy(d.space(verticalSpacing)),
        content = content,
    )
}

/** 复合卡片底栏槽位（默认带顶部极细分隔线与防挤压横向滚动支持）。 */
@Composable
fun SolCardFooter(
    modifier: Modifier = Modifier,
    showTopDivider: Boolean = true,
    wrap: Boolean = false,
    content: @Composable RowScope.() -> Unit,
) {
    val d = D
    Column(modifier = modifier.fillMaxWidth()) {
        if (showTopDivider) {
            Hairline()
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = d.space(SolSpacing.Md), vertical = d.space(SolSpacing.Sm)),
        ) {
            SolActionStrip(wrap = wrap, spacing = SolSpacing.Sm, content = content)
        }
    }
}

/**
 * 减弱动效友好折叠容器（吸收 Base UI `Collapsible` + beUI `Bouncy Accordion`）：
 * 折叠切换采用统一减速曲线与同步旋转箭头；开启 `LocalReducedMotion` 时瞬间展开/收起，无跳动残影。
 */
@Composable
fun SolDisclosure(
    title: String,
    modifier: Modifier = Modifier,
    state: SolDisclosureState = rememberSolDisclosureState(),
    subtitle: String? = null,
    leading: @Composable (() -> Unit)? = null,
    trailing: @Composable (RowScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberSolbraidHaptics()
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.EXPAND_MS, reducedMotion)
    val chevronAngle by animateFloatAsState(
        targetValue = if (state.expanded) 90f else 0f,
        animationSpec = tween(dur, easing = SolMotionTokens.EaseOut),
        label = "solDisclosureChevron",
    )

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(d.shape(10.dp))
                .semantics {
                    stateDescription = if (state.expanded) "已展开" else "已折叠"
                }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    role = Role.Button,
                    onClick = {
                        haptics.clockTick()
                        state.toggle()
                    },
                )
                .padding(horizontal = d.space(SolSpacing.Sm), vertical = d.space(SolSpacing.Sm)),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(d.space(SolSpacing.Sm)),
        ) {
            Icon(
                imageVector = GaliaisIcons.ChevronRight,
                contentDescription = null,
                tint = G.inkSubtle,
                modifier = Modifier
                    .size(15.dp)
                    .graphicsLayer { rotationZ = chevronAngle },
            )
            leading?.invoke()
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                SolSingleLineText(
                    text = title,
                    color = G.ink,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                )
                if (!subtitle.isNullOrBlank()) {
                    SolSingleLineText(
                        text = subtitle,
                        color = G.inkMuted,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
            if (trailing != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SolSpacing.Xs),
                    content = trailing,
                )
            }
        }
        if (reducedMotion) {
            if (state.expanded) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(top = d.space(SolSpacing.Xxs)),
                    content = content,
                )
            }
        } else {
            AnimatedVisibility(
                visible = state.expanded,
                enter = expandVertically(
                    animationSpec = tween(SolMotionTokens.EXPAND_MS, easing = SolMotionTokens.EaseOut),
                    expandFrom = Alignment.Top,
                ) + fadeIn(tween(SolMotionTokens.MICRO_MS)),
                exit = shrinkVertically(
                    animationSpec = tween(SolMotionTokens.POPOVER_MS, easing = SolMotionTokens.EaseExit),
                    shrinkTowards = Alignment.Top,
                ) + fadeOut(tween(SolMotionTokens.PRESS_MS)),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(top = d.space(SolSpacing.Xxs)),
                    content = content,
                )
            }
        }
    }
}

/** 语义警示/信息横幅（对标 shadcn `Alert` + SDUI `callout`）：自动配对柔底、细框与高对比度前景。 */
@Composable
fun SolCallout(
    title: String,
    modifier: Modifier = Modifier,
    body: String? = null,
    tone: SolTone = SolTone.Info,
    icon: ImageVector? = null,
    actions: @Composable (RowScope.() -> Unit)? = null,
) {
    val d = D
    val colors = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Tonal)
    val resolvedIcon = icon ?: when (tone) {
        SolTone.Success -> GaliaisIcons.CheckCircle
        SolTone.Warning -> GaliaisIcons.AlertTriangle
        SolTone.Danger -> GaliaisIcons.XCircle
        SolTone.Info, SolTone.Accent, SolTone.Neutral -> GaliaisIcons.Info
    }
    val shape = d.shape(12.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.container)
            .let { mod ->
                val border = colors.border
                if (border != null) mod.border(d.borderWidth, border, shape) else mod
            }
            .padding(horizontal = d.space(SolSpacing.Md), vertical = d.space(10.dp)),
        verticalArrangement = Arrangement.spacedBy(d.space(SolSpacing.Xs)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(d.space(SolSpacing.Sm)),
        ) {
            Icon(
                imageVector = resolvedIcon,
                contentDescription = null,
                tint = colors.content,
                modifier = Modifier.padding(top = 2.dp).size(16.dp),
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = title,
                    color = colors.content,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!body.isNullOrBlank()) {
                    Text(
                        text = body,
                        color = G.ink,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
        if (actions != null) {
            SolActionStrip(content = actions)
        }
    }
}

/** 等宽键帽徽章（对标 shadcn `Kbd` / affectUI `Kbd`）：适用于命令提示、快捷键与斜杠指令展示。 */
@Composable
fun SolKbd(
    keys: String,
    modifier: Modifier = Modifier,
) {
    val g = G
    val d = D
    val shape = d.shape(5.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(g.surfaceSubtle)
            .border(d.hairline, g.borderStrong.copy(alpha = if (g.dark) 0.70f else 0.78f), shape)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        SolSingleLineText(
            text = keys,
            color = g.inkMuted,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
            fontFamily = Mono,
            fontWeight = FontWeight.Medium,
        )
    }
}

/** 统一空状态视图（对标 shadcn `Empty` + affectUI `Empty State`）。 */
@Composable
fun SolEmptyState(
    title: String,
    modifier: Modifier = Modifier,
    description: String? = null,
    icon: ImageVector? = null,
    action: @Composable (() -> Unit)? = null,
) {
    val g = G
    val d = D
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = d.space(SolSpacing.Xl), vertical = d.space(SolSpacing.Xl)),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(d.space(SolSpacing.Sm)),
    ) {
        if (icon != null) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(d.shape(12.dp))
                    .background(g.surfaceSubtle)
                    .border(d.hairline, g.border, d.shape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = g.inkMuted,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        Text(
            text = title,
            color = g.ink,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        if (!description.isNullOrBlank()) {
            Text(
                text = description,
                color = g.inkMuted,
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
            )
        }
        if (action != null) {
            Box(Modifier.padding(top = d.space(SolSpacing.Xs))) {
                action()
            }
        }
    }
}

/** 量表形态：条形（上下文窗口 / 额度条）或环形（压缩微仪表）。 */
enum class SolMeterStyle {
    Bar,
    Ring,
}

/** 根据进度占比与告警阈值纯函数解析量表语义色阶（适用于 Token Budget / Context Window / 账号额度）。 */
fun resolveSolMeterTone(
    fraction: Float,
    warningAt: Float = 0.75f,
    dangerAt: Float = 0.90f,
    baseTone: SolTone = SolTone.Accent,
): SolTone {
    val clamped = if (fraction.isFinite()) fraction.coerceIn(0f, 1f) else 0f
    return when {
        clamped >= dangerAt -> SolTone.Danger
        clamped >= warningAt -> SolTone.Warning
        else -> baseTone
    }
}

/** 计算线性进度条填充像素宽度：0% 保持干净空轨（零圆点），极小非零值呈规整圆头胶囊。 */
fun computeSolProgressFillWidth(
    fraction: Float,
    totalWidthPx: Float,
    heightPx: Float,
): Float {
    if (!fraction.isFinite() || !totalWidthPx.isFinite() || !heightPx.isFinite() || totalWidthPx <= 0f) {
        return 0f
    }
    val clamped = fraction.coerceIn(0f, 1f)
    if (clamped <= 0.001f) return 0f
    val minCap = minOf(heightPx.coerceAtLeast(0f), totalWidthPx)
    return (totalWidthPx * clamped).coerceIn(minCap, totalWidthPx)
}

/** 计算不定态滑动胶囊段起止比例 [0f, 1f]，保持顺滑呼吸加速感且无分段圆点。 */
fun computeSolIndeterminateSpan(phase: Float): Pair<Float, Float> {
    val p = if (phase.isFinite()) ((phase % 1f) + 1f) % 1f else 0f
    val headT = (p / 0.72f).coerceIn(0f, 1f)
    val head = 1f - (1f - headT) * (1f - headT) * (1f - headT)
    val tailT = ((p - 0.22f) / 0.78f).coerceIn(0f, 1f)
    val tail = if (tailT < 0.5f) {
        4f * tailT * tailT * tailT
    } else {
        1f - ((-2f * tailT + 2f).let { it * it * it }) / 2f
    }
    val s = tail.coerceIn(0f, 1f)
    return s to head.coerceIn(s, 1f)
}

/**
 * 统一无断层圆角线性进度条（替代 Material 3 默认带右端停止圆点 `drawStopIndicator` 与 `gapSize` 断层的 `LinearProgressIndicator`）：
 * - 确定态：`progress != null`，全程无右端圆点、无轨道缺口，支持柔和落位插值与减弱动效零时长降级；
 * - 不定态：`progress == null`，通过全局节流 `AmbientAnimationClock` 在 Draw 阶段平滑扫过连续滑段（零重组、尊重系统减弱动效）。
 */
@Composable
fun SolLinearProgress(
    progress: Float? = null,
    modifier: Modifier = Modifier,
    color: Color = G.accent,
    trackColor: Color = G.surfaceSubtle,
    height: Dp = 5.dp,
    shape: Shape = CircleShape,
    animate: Boolean = true,
) {
    if (progress != null) {
        val target = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 0f
        val reducedMotion = LocalReducedMotion.current
        val animatedState = animateFloatAsState(
            targetValue = target,
            animationSpec = tween(
                durationMillis = if (animate) SolMotionTokens.resolveDuration(240, reducedMotion) else 0,
                easing = SolMotionTokens.EaseOut,
            ),
            label = "solLinearProgress",
        )
        Canvas(
            modifier = modifier
                .fillMaxWidth()
                .height(height)
                .clip(shape)
                .progressSemantics(target),
        ) {
            drawRect(color = trackColor)
            val fillW = computeSolProgressFillWidth(animatedState.value, this.size.width, this.size.height)
            if (fillW > 0f) {
                val radius = CornerRadius(this.size.height / 2f, this.size.height / 2f)
                drawRoundRect(
                    color = color,
                    size = Size(fillW, this.size.height),
                    cornerRadius = radius,
                )
            }
        }
    } else {
        val animateNow = rememberAmbientAnimationActive(active = true)
        val clockMs = if (animateNow) rememberAmbientElapsedMsState(smoothMotion = true, active = true) else null
        Canvas(
            modifier = modifier
                .fillMaxWidth()
                .height(height)
                .clip(shape)
                .progressSemantics(),
        ) {
            drawRect(color = trackColor)
            val (startFrac, endFrac) = if (clockMs != null) {
                computeSolIndeterminateSpan(AmbientAnimationClock.phaseOf(clockMs.value, 1350))
            } else {
                0.30f to 0.70f
            }
            val spanW = (this.size.width * (endFrac - startFrac)).coerceAtLeast(0f)
            if (spanW > 0.5f) {
                val radius = CornerRadius(this.size.height / 2f, this.size.height / 2f)
                drawRoundRect(
                    color = color,
                    topLeft = Offset(this.size.width * startFrac, 0f),
                    size = Size(spanW, this.size.height),
                    cornerRadius = radius,
                )
            }
        }
    }
}

/**
 * 已知区间量表（吸收 Base UI `Meter` + Cilo `Meter` + affectUI `Usage Meter`）：
 * 支持自动阈值变色、等宽数字读数、越界/不可用状态文案与条形/环形双形态。
 */
@Composable
fun SolMeter(
    fraction: Float,
    modifier: Modifier = Modifier,
    label: String? = null,
    valueText: String? = null,
    style: SolMeterStyle = SolMeterStyle.Bar,
    tone: SolTone = resolveSolMeterTone(fraction),
    barHeight: Dp = 6.dp,
    ringSize: Dp = 36.dp,
) {
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val clamped = if (fraction.isFinite()) fraction.coerceIn(0f, 1f) else 0f
    val animatedFraction by animateFloatAsState(
        targetValue = clamped,
        animationSpec = tween(
            durationMillis = SolMotionTokens.resolveDuration(SolMotionTokens.NAV_MS, reducedMotion),
            easing = SolMotionTokens.EaseOut,
        ),
        label = "solMeterFraction",
    )
    val fillTone = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Solid)
    val trackColor = g.border.copy(alpha = if (g.dark) 0.55f else 0.72f)

    when (style) {
        SolMeterStyle.Bar -> {
            Column(
                modifier = modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(d.space(SolSpacing.Xxs)),
            ) {
                if (!label.isNullOrBlank() || !valueText.isNullOrBlank()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(SolSpacing.Sm),
                    ) {
                        if (!label.isNullOrBlank()) {
                            SolSingleLineText(
                                text = label,
                                color = g.inkMuted,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (!valueText.isNullOrBlank()) {
                            SolSingleLineText(
                                text = valueText,
                                color = g.ink,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                tabularNumbers = true,
                            )
                        }
                    }
                }
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(barHeight)
                        .clip(RoundedCornerShape(999.dp))
                        .progressSemantics(clamped),
                ) {
                    val radius = CornerRadius(this.size.height / 2f, this.size.height / 2f)
                    drawRoundRect(color = trackColor, cornerRadius = radius)
                    val fillW = computeSolProgressFillWidth(animatedFraction, this.size.width, this.size.height)
                    if (fillW > 0f) {
                        drawRoundRect(
                            color = fillTone.container,
                            size = Size(fillW, this.size.height),
                            cornerRadius = radius,
                        )
                    }
                }
            }
        }
        SolMeterStyle.Ring -> {
            Row(
                modifier = modifier,
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(d.space(SolSpacing.Sm)),
            ) {
                Box(
                    modifier = Modifier
                        .size(ringSize)
                        .progressSemantics(clamped),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(Modifier.matchParentSize()) {
                        val strokePx = 3.dp.toPx()
                        val pad = strokePx / 2f
                        val arcSize = Size(this.size.width - strokePx, this.size.height - strokePx)
                        val stroke = Stroke(width = strokePx, cap = StrokeCap.Round)
                        drawArc(
                            color = trackColor,
                            startAngle = 0f,
                            sweepAngle = 360f,
                            useCenter = false,
                            topLeft = Offset(pad, pad),
                            size = arcSize,
                            style = stroke,
                        )
                        if (animatedFraction > 0.005f) {
                            drawArc(
                                color = fillTone.container,
                                startAngle = -90f,
                                sweepAngle = 360f * animatedFraction,
                                useCenter = false,
                                topLeft = Offset(pad, pad),
                                size = arcSize,
                                style = stroke,
                            )
                        }
                    }
                    if (!valueText.isNullOrBlank()) {
                        SolSingleLineText(
                            text = valueText,
                            color = g.ink,
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            fontWeight = FontWeight.SemiBold,
                            tabularNumbers = true,
                        )
                    }
                }
                if (!label.isNullOrBlank()) {
                    SolSingleLineText(
                        text = label,
                        color = g.inkMuted,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
}

/** 根据滚动偏移像素计算边缘渐隐强度 [0f, 1f]，未滚动或非有限值返回 0f 以完全旁路离屏合成。 */
fun computeSolScrollFadeStrength(offsetPx: Float, rampPx: Float): Float {
    if (!offsetPx.isFinite() || !rampPx.isFinite() || offsetPx <= 0.5f) return 0f
    return if (rampPx <= 0.5f) 1f else (offsetPx / rampPx).coerceIn(0f, 1f)
}

/**
 * 滚动视口边缘透明度溶出（`CompositingStrategy.Offscreen` + `BlendMode.DstIn`）：
 * - 在 Draw 阶段直接采样滚动距离，滚动全程零重组、未滚动或高度为 0dp 时自动切回 `CompositingStrategy.Auto`；
 * - 直接调制内容自身 Alpha，完整兼容纯色画布、纹理底图与 Nano Banana 3 / 自定义壁纸；
 * - 禁止在实心顶栏分隔线下方叠加顶部遮黑死区（默认 `topFadeHeight = 0.dp`），避免任何可见标题/正文上半部分被暗化或裁字；
 *   仅在显式需要边缘过渡（如内容滚入透明悬浮底栏下方）时按平滑单调曲线溶出，不设 0% 透明死带。
 */
fun Modifier.solScrollEdgeFade(
    topFadeHeight: Dp = 0.dp,
    bottomFadeHeight: Dp = 0.dp,
    topStrength: Density.() -> Float,
    bottomStrength: Density.() -> Float = { 0f },
): Modifier = this
    .graphicsLayer {
        val active = (topFadeHeight > 0.dp && topStrength() > 0.001f) ||
            (bottomFadeHeight > 0.dp && bottomStrength() > 0.001f)
        compositingStrategy = if (active) CompositingStrategy.Offscreen else CompositingStrategy.Auto
    }
    .drawWithContent {
        drawContent()
        val topS = if (topFadeHeight > 0.dp) {
            topStrength().takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        } else 0f
        if (topS > 0.001f && this.size.height > 2f) {
            val fadePx = topFadeHeight.toPx().coerceAtMost(this.size.height * 0.25f)
            if (fadePx > 1f) {
                drawRect(
                    brush = Brush.verticalGradient(
                        0.0f to Color.Black.copy(alpha = (1f - 0.72f * topS).coerceIn(0.28f, 1f)),
                        0.45f to Color.Black.copy(alpha = (1f - 0.22f * topS).coerceIn(0.78f, 1f)),
                        1.0f to Color.Black,
                        startY = 0f,
                        endY = fadePx,
                    ),
                    topLeft = Offset.Zero,
                    size = Size(this.size.width, fadePx),
                    blendMode = BlendMode.DstIn,
                )
            }
        }
        val botS = if (bottomFadeHeight > 0.dp) {
            bottomStrength().takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        } else 0f
        if (botS > 0.001f && this.size.height > 2f) {
            val fadePx = bottomFadeHeight.toPx().coerceAtMost(this.size.height * 0.25f)
            if (fadePx > 1f) {
                val startY = (this.size.height - fadePx).coerceAtLeast(0f)
                drawRect(
                    brush = Brush.verticalGradient(
                        0.0f to Color.Black,
                        0.55f to Color.Black.copy(alpha = (1f - 0.22f * botS).coerceIn(0.78f, 1f)),
                        1.0f to Color.Black.copy(alpha = (1f - 0.72f * botS).coerceIn(0.28f, 1f)),
                        startY = startY,
                        endY = this.size.height,
                    ),
                    topLeft = Offset(0f, startY),
                    size = Size(this.size.width, fadePx),
                    blendMode = BlendMode.DstIn,
                )
            }
        }
    }

/** 为垂直滚动容器提供零重组边缘渐隐（默认关闭顶部遮黑，杜绝实心顶栏下文字上半截被暗化遮挡）。 */
fun Modifier.solVerticalScrollFade(
    state: ScrollState,
    topFadeHeight: Dp = 0.dp,
    bottomFadeHeight: Dp = 0.dp,
    rampDistance: Dp = 24.dp,
): Modifier = solScrollEdgeFade(
    topFadeHeight = topFadeHeight,
    bottomFadeHeight = bottomFadeHeight,
    topStrength = { computeSolScrollFadeStrength(state.value.toFloat(), rampDistance.toPx()) },
    bottomStrength = {
        val maxVal = state.maxValue
        if (bottomFadeHeight <= 0.dp || maxVal <= 0 || maxVal == Int.MAX_VALUE) {
            0f
        } else {
            computeSolScrollFadeStrength((maxVal - state.value).coerceAtLeast(0).toFloat(), rampDistance.toPx())
        }
    },
)

/** 为 LazyColumn 提供零重组边缘渐隐（默认关闭顶部遮黑，避免首行文本被顶栏下方暗幕吞字）。 */
fun Modifier.solLazyListEdgeFade(
    state: LazyListState,
    topFadeHeight: Dp = 0.dp,
    bottomFadeHeight: Dp = 0.dp,
    rampDistance: Dp = 24.dp,
): Modifier = solScrollEdgeFade(
    topFadeHeight = topFadeHeight,
    bottomFadeHeight = bottomFadeHeight,
    topStrength = {
        val rampPx = rampDistance.toPx()
        val off = if (state.firstVisibleItemIndex > 0) rampPx else state.firstVisibleItemScrollOffset.toFloat()
        computeSolScrollFadeStrength(off, rampPx)
    },
    bottomStrength = { if (bottomFadeHeight > 0.dp && state.canScrollForward) 1f else 0f },
)

/** 为 LazyVerticalGrid 提供零重组边缘渐隐（默认关闭顶部遮黑）。 */
fun Modifier.solLazyGridEdgeFade(
    state: LazyGridState,
    topFadeHeight: Dp = 0.dp,
    bottomFadeHeight: Dp = 0.dp,
    rampDistance: Dp = 24.dp,
): Modifier = solScrollEdgeFade(
    topFadeHeight = topFadeHeight,
    bottomFadeHeight = bottomFadeHeight,
    topStrength = {
        val rampPx = rampDistance.toPx()
        val off = if (state.firstVisibleItemIndex > 0) rampPx else state.firstVisibleItemScrollOffset.toFloat()
        computeSolScrollFadeStrength(off, rampPx)
    },
    bottomStrength = { if (bottomFadeHeight > 0.dp && state.canScrollForward) 1f else 0f },
)
