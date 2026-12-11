package com.galiais.agent.ui.ds

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.D
import com.galiais.agent.ui.GaliaisModalHostDispatch
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.Hairline
import com.galiais.agent.ui.LocalReducedMotion
import com.galiais.agent.ui.rememberSolbraidHaptics
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Solbraid 扩展包 A（Part 2）：可滑动清除的 Toast 通知栈与命令面板（Command Palette）。
 * 吸收 beUI `Animated Toast Stack` / `Command Palette`、Base UI `Toast` 与 shadcn `Command`。
 */

@Immutable
data class SolToastItem(
    val id: String,
    val title: String,
    val description: String = "",
    val tone: SolTone = SolTone.Neutral,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null,
    val durationMs: Long = 3_500L,
)

/** Headless Toast 通知栈控制器（有界最大可见条数 + 自动去重与定时消失）。 */
@Stable
class SolToastController(val maxVisible: Int = 3) {
    private val _items = mutableStateListOf<SolToastItem>()
    val items: List<SolToastItem> get() = _items

    fun show(item: SolToastItem) {
        _items.removeAll { it.id == item.id }
        _items.add(0, item)
        while (_items.size > maxVisible.coerceAtLeast(1)) {
            _items.removeAt(_items.lastIndex)
        }
    }

    fun dismiss(id: String) {
        _items.removeAll { it.id == id }
    }

    fun clear() {
        _items.clear()
    }
}

@Composable
fun rememberSolToastController(maxVisible: Int = 3): SolToastController =
    remember(maxVisible) { SolToastController(maxVisible) }

/** 可横向轻扫关闭的分层 Toast 堆叠容器（自动响应减弱动效与触觉阈值）。 */
@Composable
fun SolToastStack(
    controller: SolToastController,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberSolbraidHaptics()
    val items = controller.items
    if (items.isEmpty()) return

    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = D.space(SolSpacing.Md)),
        verticalArrangement = Arrangement.spacedBy(D.space(SolSpacing.Xs)),
    ) {
        items.forEachIndexed { index, item ->
            key(item.id) {
                LaunchedEffect(item.id, item.durationMs) {
                    if (item.durationMs > 0L) {
                        delay(item.durationMs)
                        controller.dismiss(item.id)
                    }
                }
                var dragX by remember(item.id) { mutableFloatStateOf(0f) }
                val scale = if (reducedMotion) 1f else (1f - index * 0.03f).coerceAtLeast(0.92f)
                val resolved = rememberSolToneColors(tone = item.tone, variant = SolButtonVariant.Tonal)
                val icon = when (item.tone) {
                    SolTone.Success -> GaliaisIcons.CheckCircle
                    SolTone.Warning -> GaliaisIcons.AlertTriangle
                    SolTone.Danger -> GaliaisIcons.XCircle
                    else -> GaliaisIcons.Info
                }
                val visibleState = remember(item.id) { MutableTransitionState(false) }.apply { targetState = true }

                AnimatedVisibility(
                    visibleState = visibleState,
                    enter = if (reducedMotion) fadeIn(tween(0))
                    else slideInVertically(tween(SolMotionTokens.POPOVER_MS, easing = SolMotionTokens.EaseOut)) { -it / 2 } + fadeIn(tween(SolMotionTokens.MICRO_MS)),
                    exit = if (reducedMotion) fadeOut(tween(0))
                    else slideOutVertically(tween(SolMotionTokens.PRESS_MS, easing = SolMotionTokens.EaseExit)) { -it / 2 } + fadeOut(tween(SolMotionTokens.PRESS_MS)),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .offset { IntOffset(dragX.roundToInt(), 0) }
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                alpha = (1f - abs(dragX) / 420f).coerceIn(0.35f, 1f)
                            }
                            .clip(D.shape(14.dp))
                            .background(G.surfaceElevated)
                            .border(D.borderWidth, resolved.border ?: G.borderStrong, D.shape(14.dp))
                            .pointerInput(item.id) {
                                detectHorizontalDragGestures(
                                    onDragEnd = {
                                        if (abs(dragX) > 130f) {
                                            haptics.threshold()
                                            controller.dismiss(item.id)
                                        }
                                        dragX = 0f
                                    },
                                    onDragCancel = { dragX = 0f },
                                    onHorizontalDrag = { _, dragAmount -> dragX += dragAmount },
                                )
                            }
                            .padding(horizontal = D.space(12.dp), vertical = D.space(10.dp)),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(SolSpacing.Sm),
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = resolved.content,
                            modifier = Modifier.size(16.dp),
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            SolSingleLineText(
                                text = item.title,
                                color = G.ink,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (item.description.isNotBlank()) {
                                SolSingleLineText(
                                    text = item.description,
                                    color = G.inkMuted,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                        if (!item.actionLabel.isNullOrBlank() && item.onAction != null) {
                            SolButton(
                                text = item.actionLabel,
                                onClick = {
                                    item.onAction.invoke()
                                    controller.dismiss(item.id)
                                },
                                variant = SolButtonVariant.Tonal,
                                tone = item.tone,
                                size = SolSize.Xs,
                            )
                        }
                        SolIconButton(
                            icon = GaliaisIcons.Close,
                            contentDescription = "关闭通知",
                            onClick = { controller.dismiss(item.id) },
                            size = SolSize.Xs,
                            variant = SolButtonVariant.Ghost,
                        )
                    }
                }
            }
        }
    }
}

@Immutable
data class SolCommandItem(
    val id: String,
    val title: String,
    val group: String = "常用",
    val subtitle: String = "",
    val shortcut: String? = null,
    val icon: ImageVector? = null,
    val keywords: String = "",
    val onExecute: () -> Unit = {},
)

/** 纯函数命令检索：按标题、分组、副标题与关键字过滤，并按分组有序归类。 */
fun filterSolCommands(
    items: List<SolCommandItem>,
    query: String,
): Map<String, List<SolCommandItem>> {
    val q = query.trim().lowercase()
    val matched = if (q.isEmpty()) {
        items
    } else {
        items.filter { c ->
            c.title.lowercase().contains(q) ||
                c.group.lowercase().contains(q) ||
                c.subtitle.lowercase().contains(q) ||
                c.keywords.lowercase().contains(q) ||
                c.id.lowercase().contains(q)
        }
    }
    return matched.groupBy { it.group.ifBlank { "常用" } }
}

/** 全局命令面板（对标 shadcn `Command` / beUI `Command Palette` / Beautiful UI `15 Search`）。 */
@Composable
fun SolCommandPalette(
    visible: Boolean,
    items: List<SolCommandItem>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "输入命令、页面或操作…",
) {
    if (!visible) return
    val g = G
    val d = D
    val haptics = rememberSolbraidHaptics()
    var query by remember { mutableStateOf("") }
    val grouped = remember(items, query) { filterSolCommands(items, query) }

    GaliaisModalHostDispatch(onDismissRequest = onDismiss) { requestDismiss ->
        Box(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = d.space(SolSpacing.Lg), vertical = d.space(SolSpacing.Xl)),
        ) {
            SolSurface(
                modifier = Modifier.fillMaxWidth(),
                role = SolSurfaceRole.Elevated,
                shape = d.dialogShape,
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = d.space(12.dp), vertical = d.space(10.dp)),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(SolSpacing.Sm),
                    ) {
                        SolTextInput(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = placeholder,
                            leadingIcon = GaliaisIcons.Search,
                            clearable = true,
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        SolIconButton(
                            icon = GaliaisIcons.Close,
                            contentDescription = "关闭命令面板",
                            onClick = requestDismiss,
                            size = SolSize.Sm,
                            variant = SolButtonVariant.Ghost,
                        )
                    }
                    Hairline()
                    if (grouped.isEmpty()) {
                        SolEmptyState(
                            title = "没有匹配的命令",
                            description = "尝试换个关键字，例如“主题”、“终端”或“新建”。",
                            icon = GaliaisIcons.Search,
                        )
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 360.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(vertical = d.space(SolSpacing.Xs)),
                        ) {
                            grouped.forEach { (groupName, cmds) ->
                                SolSingleLineText(
                                    text = groupName,
                                    color = g.inkSubtle,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(
                                        horizontal = d.space(14.dp),
                                        vertical = d.space(SolSpacing.Xs),
                                    ),
                                )
                                cmds.forEach { cmd ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable(role = Role.Button) {
                                                haptics.confirm()
                                                onDismiss()
                                                cmd.onExecute()
                                            }
                                            .padding(horizontal = d.space(14.dp), vertical = d.space(9.dp)),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(SolSpacing.Sm),
                                    ) {
                                        if (cmd.icon != null) {
                                            Icon(
                                                imageVector = cmd.icon,
                                                contentDescription = null,
                                                tint = g.inkMuted,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                            SolSingleLineText(
                                                text = cmd.title,
                                                color = g.ink,
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.Medium,
                                            )
                                            if (cmd.subtitle.isNotBlank()) {
                                                SolSingleLineText(
                                                    text = cmd.subtitle,
                                                    color = g.inkMuted,
                                                    style = MaterialTheme.typography.labelSmall,
                                                )
                                            }
                                        }
                                        if (!cmd.shortcut.isNullOrBlank()) {
                                            SolKbd(keys = cmd.shortcut)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
