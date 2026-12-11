package com.galiais.agent.ui.ds

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.AmbientAnimationClock
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.LocalReducedMotion
import com.galiais.agent.ui.StatusGlyph
import com.galiais.agent.ui.StatusProgressArc
import com.galiais.agent.ui.StatusVisual
import com.galiais.agent.ui.rememberAmbientAnimationActive
import com.galiais.agent.ui.rememberAmbientElapsedMsState
import kotlin.math.PI
import kotlin.math.sin

/**
 * Solbraid 内置组件库 Layer 3（AI-Native & 多 Agent 协作组件）：
 * 吸收 Beautiful UI 20 原语、affectUI 多代理编排、Cilo AI 指示器、Rare UI 微状态与 Libraries.dev 节制法则。
 */

/** 纯函数格式化耗时短文（供思考指示器、任务行等 `tnum` 展示）。 */
fun formatSolElapsedShort(elapsedMs: Long): String {
    val safe = elapsedMs.coerceAtLeast(0L)
    val sec = safe / 1_000L
    return when {
        sec < 60L -> "${sec}s"
        sec < 3_600L -> "${sec / 60L}m ${sec % 60L}s"
        else -> "${sec / 3_600L}h ${(sec % 3_600L) / 60L}m"
    }
}

/** 将 [SolStatusKind] 映射到宿主统一的 [StatusVisual] 与语义 [SolTone]。 */
fun solStatusVisual(status: SolStatusKind): StatusVisual = when (status) {
    SolStatusKind.Running -> StatusVisual.RUNNING
    SolStatusKind.Completed -> StatusVisual.SUCCESS
    SolStatusKind.Paused, SolStatusKind.WaitingApproval -> StatusVisual.WARNING
    SolStatusKind.Failed -> StatusVisual.DANGER
    SolStatusKind.Skipped -> StatusVisual.SKIPPED
    SolStatusKind.Pending -> StatusVisual.PENDING
}

fun solStatusTone(status: SolStatusKind): SolTone = when (status) {
    SolStatusKind.Running -> SolTone.Accent
    SolStatusKind.Completed -> SolTone.Success
    SolStatusKind.Paused, SolStatusKind.WaitingApproval -> SolTone.Warning
    SolStatusKind.Failed -> SolTone.Danger
    SolStatusKind.Skipped, SolStatusKind.Pending -> SolTone.Neutral
}

/**
 * 轻量化流光边框修饰符（吸收 Libraries.dev `Border Beam` + Cilo `Beam`）：
 * - 全程使用 Compose `SweepGradient` + 全局共享 [AmbientAnimationClock]（≤30 FPS 锁相），零 WebGL 与离屏耗电；
 * - 遵循节制法则：仅建议在等待 `> 3s` 且唯一活跃工作容器上开启；
 * - 开启 `LocalReducedMotion` 时自动降级为克制的静态高亮细框。
 */
fun Modifier.solBorderBeam(
    active: Boolean,
    cornerRadius: Dp = 14.dp,
    color: Color = Color.Unspecified,
    strokeWidth: Dp = 1.5.dp,
    periodMs: Int = 2_800,
): Modifier = composed {
    if (!active) return@composed this
    val resolvedColor = if (color != Color.Unspecified) color else G.accent
    val reducedMotion = LocalReducedMotion.current
    val animateNow = rememberAmbientAnimationActive(active = active)
    val clockMs = if (animateNow) rememberAmbientElapsedMsState(smoothMotion = false, active = true) else null
    val cornerPxRadius = D.radius(cornerRadius)

    drawWithContent {
        drawContent()
        val strokePx = strokeWidth.toPx()
        val half = strokePx / 2f
        val cr = CornerRadius(cornerPxRadius.toPx(), cornerPxRadius.toPx())
        val rectTopLeft = Offset(half, half)
        val rectSize = Size((size.width - strokePx).coerceAtLeast(0f), (size.height - strokePx).coerceAtLeast(0f))
        if (reducedMotion || clockMs == null) {
            drawRoundRect(
                color = resolvedColor.copy(alpha = 0.55f),
                topLeft = rectTopLeft,
                size = rectSize,
                cornerRadius = cr,
                style = Stroke(width = strokePx),
            )
        } else {
            val angle = AmbientAnimationClock.phaseOf(clockMs.value, periodMs) * 360f
            val brush = Brush.sweepGradient(
                0.00f to Color.Transparent,
                0.68f to Color.Transparent,
                0.86f to resolvedColor.copy(alpha = 0.45f),
                0.96f to resolvedColor,
                1.00f to Color.Transparent,
                center = center,
            )
            rotate(degrees = angle, pivot = center) {
                drawRoundRect(
                    brush = brush,
                    topLeft = rectTopLeft,
                    size = rectSize,
                    cornerRadius = cr,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round),
                )
            }
        }
    }
}

/** AI 思考指示器外观形态（对标 Libraries.dev `Thinking Orbs` / Cilo `Working Arc` / Rare UI `Inline AI Status`）。 */
enum class SolThinkingStyle {
    Orbs,
    WorkingArc,
    Shimmer,
}

/**
 * 语义化 AI 思考/运行状态指示器：
 * - 默认遵守 [SolAiEffectPolicy]：当 `respectPlacementPolicy = true` 且耗时 `< 2000ms` 时保持静默文本，避免短等待闪烁；
 * - 全程使用共享 [AmbientAnimationClock] 与等宽数字 `tnum` 计时，支持减弱动效自动降级。
 */
@Composable
fun SolThinkingIndicator(
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    elapsedMs: Long = SolAiEffectPolicy.THINKING_THRESHOLD_MS,
    style: SolThinkingStyle = SolThinkingStyle.Orbs,
    tone: SolTone = SolTone.Accent,
    respectPlacementPolicy: Boolean = true,
) {
    val g = G
    val reducedMotion = LocalReducedMotion.current
    val effectLevel = if (respectPlacementPolicy) {
        SolAiEffectPolicy.resolve(elapsedMs = elapsedMs, active = active, reducedMotion = reducedMotion)
    } else if (active && !reducedMotion) {
        SolAiEffectLevel.THINKING_INDICATOR
    } else {
        SolAiEffectLevel.NONE
    }
    val animateNow = rememberAmbientAnimationActive(active = effectLevel != SolAiEffectLevel.NONE)
    val clockMs = if (animateNow) rememberAmbientElapsedMsState(smoothMotion = false, active = true) else null
    val accent = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Solid).container

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(SolSpacing.Xs),
    ) {
        when (style) {
            SolThinkingStyle.Orbs -> {
                Canvas(Modifier.size(width = 20.dp, height = 10.dp)) {
                    val phase = if (clockMs != null) AmbientAnimationClock.phaseOf(clockMs.value, 1_100) else 0f
                    val r = 2.1.dp.toPx()
                    val cy = size.height / 2f
                    val xs = floatArrayOf(r + 1f, size.width / 2f, size.width - r - 1f)
                    for (i in 0..2) {
                        val wave = if (clockMs != null) {
                            ((sin((phase * 2.0 * PI) - i * 0.85) + 1.0) * 0.5).toFloat()
                        } else {
                            if (active) 0.72f else 0.35f
                        }
                        drawCircle(
                            color = accent.copy(alpha = 0.32f + 0.68f * wave),
                            radius = r * (0.82f + 0.25f * wave),
                            center = Offset(xs[i], cy),
                        )
                    }
                }
            }
            SolThinkingStyle.WorkingArc -> {
                if (active) {
                    StatusProgressArc(
                        color = accent,
                        size = 13.dp,
                        progress = if (effectLevel == SolAiEffectLevel.NONE) 0.35f else null,
                        strokeWidth = 1.7.dp,
                    )
                } else {
                    Icon(
                        imageVector = GaliaisIcons.CheckCircle,
                        contentDescription = null,
                        tint = g.success,
                        modifier = Modifier.size(13.dp),
                    )
                }
            }
            SolThinkingStyle.Shimmer -> {
                Icon(
                    imageVector = GaliaisIcons.Sparkles,
                    contentDescription = null,
                    tint = if (active) accent else g.inkSubtle,
                    modifier = Modifier.size(13.dp),
                )
            }
        }
        val textAlpha = if (style == SolThinkingStyle.Shimmer && clockMs != null) {
            0.52f + 0.48f * AmbientAnimationClock.breathOf(clockMs.value, 1_500)
        } else {
            1f
        }
        SolSingleLineText(
            text = label,
            color = if (active) g.ink else g.inkMuted,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            modifier = Modifier
                .weight(1f, fill = false)
                .graphicsLayer { alpha = textAlpha },
        )
        if (elapsedMs >= 1_000L) {
            SolSingleLineText(
                text = formatSolElapsedShort(elapsedMs),
                color = g.inkSubtle,
                style = MaterialTheme.typography.labelSmall,
                tabularNumbers = true,
            )
        }
    }
}

/**
 * 紧凑单行工具/代码操作胶囊（对标 Beautiful UI `05 Tool Chips` + shadcn `Tool`）：
 * 状态图标 + 工具名 + 可选紧凑计数，严格单行防挤压。
 */
@Composable
fun SolToolChip(
    name: String,
    modifier: Modifier = Modifier,
    status: SolStatusKind = SolStatusKind.Completed,
    meta: String? = null,
    icon: ImageVector? = null,
    onClick: (() -> Unit)? = null,
) {
    val g = G
    val d = D
    val tone = solStatusTone(status)
    val resolved = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Tonal)
    val shape = d.chipShape
    val interaction = remember { MutableInteractionSource() }

    Row(
        modifier = modifier
            .let { if (onClick != null) it.solPressScale(interaction, enabled = true, pressedScale = 0.96f) else it }
            .defaultMinSize(minHeight = 28.dp)
            .clip(shape)
            .background(if (status == SolStatusKind.Completed) g.surfaceSubtle else resolved.container)
            .border(
                d.hairline,
                if (status == SolStatusKind.Completed) g.border.copy(alpha = 0.72f) else (resolved.border ?: g.border),
                shape,
            )
            .let {
                if (onClick != null) {
                    it.clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
                } else {
                    it
                }
            }
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (icon != null && status != SolStatusKind.Running) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (status == SolStatusKind.Completed) g.inkMuted else resolved.content,
                modifier = Modifier.size(13.dp),
            )
        } else {
            StatusGlyph(
                visual = solStatusVisual(status),
                color = if (status == SolStatusKind.Completed) g.success else resolved.content,
                size = 13.dp,
            )
        }
        SolSingleLineText(
            text = name,
            color = if (status == SolStatusKind.Completed) g.ink else resolved.content,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (!meta.isNullOrBlank()) {
            SolSingleLineText(
                text = meta,
                color = g.inkSubtle,
                style = MaterialTheme.typography.labelSmall,
                tabularNumbers = true,
            )
        }
    }
}

/**
 * 结构化 Agent / 子代理任务行（对标 Beautiful UI `06 Task Rows` + affectUI `Agent Activity`）：
 * 状态微章 + 主副信息 + 右侧单行统计 + 可选进度条与独立第二行抗挤压操作条。
 */
@Composable
fun SolTaskRow(
    title: String,
    status: SolStatusKind,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    meta: String? = null,
    progress: Float? = null,
    onClick: (() -> Unit)? = null,
    actions: @Composable (RowScope.() -> Unit)? = null,
) {
    val g = G
    val d = D
    val tone = solStatusTone(status)
    val accent = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Solid).container
    val shape = d.shape(11.dp)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(g.surfaceSubtle.copy(alpha = if (g.dark) 0.52f else 0.62f))
            .border(d.hairline, g.border.copy(alpha = 0.68f), shape)
            .let { if (onClick != null) it.clickable(role = Role.Button, onClick = onClick) else it }
            .padding(horizontal = d.space(10.dp), vertical = d.space(8.dp)),
        verticalArrangement = Arrangement.spacedBy(d.space(SolSpacing.Xs)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(d.space(SolSpacing.Sm)),
        ) {
            StatusGlyph(
                visual = solStatusVisual(status),
                color = accent,
                size = 15.dp,
                progress = progress,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                SolSingleLineText(
                    text = title,
                    color = g.ink,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                )
                if (!subtitle.isNullOrBlank()) {
                    SolSingleLineText(
                        text = subtitle,
                        color = g.inkMuted,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
            if (!meta.isNullOrBlank()) {
                SolSingleLineText(
                    text = meta,
                    color = g.inkSubtle,
                    style = MaterialTheme.typography.labelSmall,
                    tabularNumbers = true,
                )
            }
        }
        if (progress != null) {
            SolMeter(
                fraction = progress,
                tone = tone,
                barHeight = 4.dp,
            )
        }
        if (actions != null) {
            SolActionStrip(content = actions)
        }
    }
}

/**
 * 人机协作审批框架（对标 Beautiful UI `04 Approval Card` + affectUI `Approval Gates`）：
 * 复合槽位结构：顶部权限/步骤标识（如 `1 / 3`）+ 主体详情槽位 + 抗挤压底部确认动作栏。
 */
@Composable
fun SolApprovalFrame(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    stepIndex: Int? = null,
    stepCount: Int? = null,
    tone: SolTone = SolTone.Warning,
    highlightBeam: Boolean = false,
    body: @Composable ColumnScope.() -> Unit,
    footer: @Composable RowScope.() -> Unit,
) {
    val resolvedAccent = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Solid).container
    SolCard(
        modifier = modifier.solBorderBeam(active = highlightBeam, color = resolvedAccent),
        role = SolSurfaceRole.Card,
        borderColor = resolvedAccent.copy(alpha = 0.42f),
    ) {
        SolCardHeader(
            title = title,
            subtitle = subtitle,
            leading = {
                Icon(
                    imageVector = GaliaisIcons.ShieldCheck,
                    contentDescription = null,
                    tint = resolvedAccent,
                    modifier = Modifier.size(16.dp),
                )
            },
            trailing = if (stepIndex != null && stepCount != null && stepCount > 1) {
                {
                    SolBadge(
                        text = "${stepIndex.coerceIn(1, stepCount)} / $stepCount",
                        tone = tone,
                        tabularNumbers = true,
                    )
                }
            } else {
                null
            },
            showBottomDivider = true,
        )
        SolCardBody(content = body)
        SolCardFooter(content = footer)
    }
}

/** 引用源条目数据模型（用于联网搜索结果、检索上下文与内联引用条）。 */
@Immutable
data class SolCitationItem(
    val id: String,
    val title: String,
    val domain: String = "",
    val badge: String? = null,
)

/** 紧凑横向滚动引用源条（对标 Beautiful UI `03/10` + Rare UI `Web Search` + shadcn `Sources`）。 */
@Composable
fun SolCitationStrip(
    items: List<SolCitationItem>,
    onSelect: (SolCitationItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val g = G
    val d = D
    val shape = d.chipShape
    SolActionStrip(modifier = modifier, wrap = false, spacing = SolSpacing.Xs) {
        items.forEachIndexed { idx, item ->
            Row(
                modifier = Modifier
                    .defaultMinSize(minHeight = 28.dp)
                    .clip(shape)
                    .background(g.surfaceSubtle)
                    .border(d.hairline, g.border.copy(alpha = 0.75f), shape)
                    .clickable(role = Role.Button) { onSelect(item) }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    imageVector = GaliaisIcons.Globe,
                    contentDescription = null,
                    tint = g.inkMuted,
                    modifier = Modifier.size(12.dp),
                )
                SolSingleLineText(
                    text = item.badge?.takeIf { it.isNotBlank() } ?: "${idx + 1}",
                    color = g.accent,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    tabularNumbers = true,
                )
                SolSingleLineText(
                    text = item.title,
                    color = g.ink,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                )
                if (item.domain.isNotBlank()) {
                    SolSingleLineText(
                        text = item.domain,
                        color = g.inkSubtle,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
}
