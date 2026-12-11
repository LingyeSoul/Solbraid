package com.galiais.agent.ui.ds

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.Locale
import com.galiais.agent.ui.AmbientAnimationClock
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.GaliaisModalHostDispatch
import com.galiais.agent.ui.GaliaisSheet
import com.galiais.agent.ui.Hairline
import com.galiais.agent.ui.StatusProgressArc
import com.galiais.agent.ui.rememberAmbientAnimationActive
import com.galiais.agent.ui.rememberAmbientElapsedMsState

/**
 * Solbraid 内置组件库补全包（Part 2）：
 * 头像与头像组、共享时钟骨架屏、上下文/Token 用量仪、顶部语义横幅，以及抗挤压弹窗/底部抽屉脚手架。
 */

/** 纯函数提取头像首字母缩写（中英文与多词兼容，最多 2 字符）。 */
fun extractSolAvatarInitials(name: String): String {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return "?"
    val parts = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
    return if (parts.size >= 2 && parts[0].first().code < 128 && parts[1].first().code < 128) {
        "${parts[0].first().uppercaseChar()}${parts[1].first().uppercaseChar()}"
    } else {
        trimmed.take(2).uppercase()
    }
}

/** 纯函数计算上下文/Token 占用比例并生成紧凑可读文本（如 `64K / 200K`）。 */
fun formatSolCompactTokenCount(tokens: Long): String {
    val safe = tokens.coerceAtLeast(0L)
    return when {
        safe >= 1_000_000L -> String.format(Locale.US, "%.1fM", safe / 1_000_000.0).replace(".0M", "M")
        safe >= 1_000L -> String.format(Locale.US, "%.1fK", safe / 1_000.0).replace(".0K", "K")
        else -> safe.toString()
    }
}

@Immutable
data class SolAvatarSpec(
    val id: String,
    val name: String,
    val tone: SolTone = SolTone.Accent,
    val icon: ImageVector? = null,
    val online: Boolean = false,
)

/** 语义头像组件（对标 Base UI `Avatar` / shadcn `Avatar`）：支持图标、缩写与在线微点。 */
@Composable
fun SolAvatar(
    name: String,
    modifier: Modifier = Modifier,
    size: Dp = 32.dp,
    tone: SolTone = SolTone.Accent,
    icon: ImageVector? = null,
    online: Boolean = false,
) {
    val g = G
    val resolved = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Tonal)
    Box(modifier = modifier.size(size), contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .clip(CircleShape)
                .background(resolved.container)
                .border(1.dp, resolved.border ?: g.border, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = name, tint = resolved.content, modifier = Modifier.size(size * 0.52f))
            } else {
                SolSingleLineText(
                    text = extractSolAvatarInitials(name),
                    color = resolved.content,
                    style = if (size <= 26.dp) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        if (online) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size((size * 0.28f).coerceIn(7.dp, 11.dp))
                    .clip(CircleShape)
                    .background(g.success)
                    .border(1.5.dp, g.surface, CircleShape),
            )
        }
    }
}

/** 重叠头像组（对标 beUI `Animated Avatar Group`）：适用于多 Agent 协作队列表达，自动折叠 `+N`。 */
@Composable
fun SolAvatarGroup(
    avatars: List<SolAvatarSpec>,
    modifier: Modifier = Modifier,
    maxVisible: Int = 4,
    avatarSize: Dp = 28.dp,
) {
    if (avatars.isEmpty()) return
    val visible = avatars.take(maxVisible.coerceAtLeast(1))
    val overflow = (avatars.size - visible.size).coerceAtLeast(0)
    val overlapStep = avatarSize * 0.68f
    val totalCount = visible.size + if (overflow > 0) 1 else 0
    val totalWidth = avatarSize + overlapStep * (totalCount - 1).coerceAtLeast(0)

    Box(modifier = modifier.width(totalWidth).height(avatarSize)) {
        visible.forEachIndexed { idx, spec ->
            SolAvatar(
                name = spec.name,
                size = avatarSize,
                tone = spec.tone,
                icon = spec.icon,
                online = spec.online,
                modifier = Modifier
                    .offset(x = overlapStep * idx)
                    .border(1.5.dp, G.surface, CircleShape),
            )
        }
        if (overflow > 0) {
            Box(
                modifier = Modifier
                    .offset(x = overlapStep * visible.size)
                    .size(avatarSize)
                    .clip(CircleShape)
                    .background(G.surfaceSubtle)
                    .border(1.5.dp, G.surface, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                SolSingleLineText(
                    text = "+$overflow",
                    color = G.inkMuted,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    tabularNumbers = true,
                )
            }
        }
    }
}

/**
 * 共享时钟微光骨架块（对标 shadcn `Skeleton` + affectUI `Shimmer Loader`）：
 * 全程订阅 `AmbientAnimationClock`（≤30 FPS 锁相，离页或 `LocalReducedMotion` 自动 0 FPS 静态占位）。
 */
@Composable
fun SolSkeleton(
    modifier: Modifier = Modifier,
    shape: Shape = D.shape(8.dp),
    animated: Boolean = true,
) {
    val g = G
    val animateNow = rememberAmbientAnimationActive(active = animated)
    val clockMs = if (animateNow) rememberAmbientElapsedMsState(smoothMotion = false, active = true) else null
    Box(
        modifier = modifier
            .clip(shape)
            .background(g.surfaceSubtle)
            .graphicsLayer {
                alpha = if (clockMs != null) {
                    0.50f + 0.42f * AmbientAnimationClock.breathOf(clockMs.value, 1_450)
                } else {
                    0.75f
                }
            },
    )
}

/**
 * AI 上下文窗口 / Token 预算仪表（对标 beUI `Context Meter` + affectUI `Token Budget / Context Window`）：
 * 自动在 ≥75% 切告警色、≥90% 切危险色并浮现可选「压缩上下文」快捷动作。
 */
@Composable
fun SolContextMeter(
    usedTokens: Long,
    maxTokens: Long,
    modifier: Modifier = Modifier,
    label: String = "上下文窗口",
    onCompactClick: (() -> Unit)? = null,
) {
    val safeMax = maxTokens.coerceAtLeast(1L)
    val fraction = (usedTokens.toFloat() / safeMax.toFloat()).coerceIn(0f, 1f)
    val pct = (fraction * 100f).toInt()
    val tone = resolveSolMeterTone(fraction, warningAt = 0.75f, dangerAt = 0.90f)
    val summary = "${formatSolCompactTokenCount(usedTokens)} / ${formatSolCompactTokenCount(safeMax)} ($pct%)"

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(D.space(SolSpacing.Xs)),
    ) {
        SolMeter(
            fraction = fraction,
            label = label,
            valueText = summary,
            tone = tone,
            barHeight = 6.dp,
        )
        if (onCompactClick != null && fraction >= 0.75f) {
            SolActionStrip {
                SolChip(
                    text = "压缩上下文",
                    leadingIcon = GaliaisIcons.Compress,
                    tone = tone,
                    selected = true,
                    size = SolSize.Xs,
                    onClick = onCompactClick,
                )
            }
        }
    }
}

/** 轻量页内状态横幅（适用于暂停态、重连中、配额告警、安全模式等持久提示条）。 */
@Composable
fun SolBanner(
    text: String,
    modifier: Modifier = Modifier,
    tone: SolTone = SolTone.Info,
    loading: Boolean = false,
    icon: ImageVector? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val d = D
    val resolved = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Tonal)
    val shape = d.shape(11.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(resolved.container)
            .let { m -> resolved.border?.let { m.border(d.hairline, it, shape) } ?: m }
            .padding(horizontal = d.space(10.dp), vertical = d.space(7.dp)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(SolSpacing.Sm),
    ) {
        if (loading) {
            StatusProgressArc(color = resolved.content, size = 14.dp, strokeWidth = 1.7.dp)
        } else {
            Icon(
                imageVector = icon ?: when (tone) {
                    SolTone.Success -> GaliaisIcons.CheckCircle
                    SolTone.Warning -> GaliaisIcons.AlertTriangle
                    SolTone.Danger -> GaliaisIcons.XCircle
                    else -> GaliaisIcons.Info
                },
                contentDescription = null,
                tint = resolved.content,
                modifier = Modifier.size(15.dp),
            )
        }
        SolSingleLineText(
            text = text,
            color = resolved.content,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f),
        )
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            SolButton(
                text = actionLabel,
                onClick = onAction,
                variant = SolButtonVariant.Solid,
                tone = tone,
                size = SolSize.Xs,
            )
        }
    }
}

/** 统一抗挤压对话框框架（对标 Base UI `Dialog` / shadcn `AlertDialog`）：底栏默认使用 `SolActionStrip`。 */
@Composable
fun SolDialogFrame(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    body: @Composable ColumnScope.() -> Unit,
    footer: @Composable RowScope.() -> Unit,
) {
    val d = D
    GaliaisModalHostDispatch(onDismissRequest = onDismiss) { requestDismiss ->
        Box(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = d.space(SolSpacing.Lg)),
        ) {
            SolSurface(
                modifier = Modifier.fillMaxWidth(),
                role = SolSurfaceRole.Elevated,
                shape = d.dialogShape,
            ) {
                SolCardHeader(
                    title = title,
                    subtitle = subtitle,
                    trailing = {
                        SolIconButton(
                            icon = GaliaisIcons.Close,
                            contentDescription = "关闭对话框",
                            onClick = requestDismiss,
                            size = SolSize.Sm,
                            variant = SolButtonVariant.Ghost,
                        )
                    },
                    showBottomDivider = true,
                )
                SolCardBody(
                    modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    content = body,
                )
                SolCardFooter(content = footer)
            }
        }
    }
}

/** 统一抗挤压底部抽屉脚手架（对标 Base UI `Drawer` / shadcn `Sheet`）：单层避让 `ime + navigationBars`。 */
@Composable
fun SolSheetFrame(
    title: String,
    onDismiss: () -> Unit,
    subtitle: String? = null,
    scrollable: Boolean = true,
    headerAction: @Composable (() -> Unit)? = null,
    footer: @Composable (RowScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val d = D
    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = d.space(SolSpacing.Lg), end = d.space(SolSpacing.Xs), top = 2.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(SolSpacing.Xs),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SolSingleLineText(
                        text = title,
                        color = G.ink,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = G.inkMuted,
                            maxLines = 2,
                        )
                    }
                }
                headerAction?.invoke()
                SolIconButton(
                    icon = GaliaisIcons.Close,
                    contentDescription = "关闭",
                    onClick = onDismiss,
                    size = SolSize.Sm,
                    variant = SolButtonVariant.Ghost,
                )
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .let { if (scrollable) it.verticalScroll(rememberScrollState()) else it }
                    .padding(horizontal = d.space(SolSpacing.Lg))
                    .padding(bottom = if (footer == null) 20.dp else 12.dp),
                verticalArrangement = Arrangement.spacedBy(d.space(10.dp)),
                content = content,
            )
            if (footer != null) {
                Hairline()
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = d.space(SolSpacing.Lg), vertical = d.space(SolSpacing.Md)),
                ) {
                    SolActionStrip(spacing = SolSpacing.Sm, content = footer)
                }
            }
        }
    }
}
