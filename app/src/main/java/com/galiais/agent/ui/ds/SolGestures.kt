package com.galiais.agent.ui.ds

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.LocalReducedMotion
import com.galiais.agent.ui.rememberSolbraidHaptics
import kotlin.math.roundToInt

/**
 * Solbraid 扩展包 B（Part 1）：手势物理交互原语（左滑显示操作托盘、拖拽排序列表、左右对比滑杆）。
 * 吸收 beUI `Swipeable List / Before After Slider / Sortable List` 与 Cilo `Sortable`。
 */

enum class SolSwipeSnap {
    CLOSED,
    OPEN,
}

/** 纯函数计算左滑托盘吸附目标态（左滑为负偏移，速度或位移越过阈值则展开）。 */
fun resolveSolSwipeSnap(
    offsetPx: Float,
    velocityPxPerSec: Float,
    revealWidthPx: Float,
): SolSwipeSnap {
    if (revealWidthPx <= 0f) return SolSwipeSnap.CLOSED
    return when {
        velocityPxPerSec <= -450f -> SolSwipeSnap.OPEN
        velocityPxPerSec >= 450f -> SolSwipeSnap.CLOSED
        -offsetPx >= revealWidthPx * 0.45f -> SolSwipeSnap.OPEN
        else -> SolSwipeSnap.CLOSED
    }
}

/** 纯函数安全重排列表项，越界或同下标直接返回原列表。 */
fun <T> reorderSolList(items: List<T>, fromIndex: Int, toIndex: Int): List<T> {
    if (fromIndex !in items.indices || toIndex !in items.indices || fromIndex == toIndex) return items
    val mutable = items.toMutableList()
    val moved = mutable.removeAt(fromIndex)
    mutable.add(toIndex, moved)
    return mutable.toList()
}

/** 纯函数计算水平对比分割比例并安全钳位到 `[minFraction, maxFraction]`（防御 NaN 与逆序范围）。 */
fun computeSolSplitFraction(
    pointerX: Float,
    widthPx: Float,
    minFraction: Float = 0.05f,
    maxFraction: Float = 0.95f,
): Float {
    val safeMin = if (minFraction.isFinite()) minFraction else 0.05f
    val safeMax = if (maxFraction.isFinite()) maxFraction else 0.95f
    val lo = minOf(safeMin, safeMax)
    val hi = maxOf(safeMin, safeMax)
    if (!widthPx.isFinite() || widthPx <= 0f || !pointerX.isFinite()) return 0.5f.coerceIn(lo, hi)
    return (pointerX / widthPx).coerceIn(lo, hi)
}

@Immutable
data class SolSwipeAction(
    val id: String,
    val label: String,
    val icon: ImageVector? = null,
    val tone: SolTone = SolTone.Neutral,
    val onClick: () -> Unit,
)

/**
 * 左滑显示动作托盘行（同时保留 TalkBack 无障碍自定义动作）：
 * - 向左轻扫超过阈值弹性吸附展示右侧操作按钮；
 * - 减弱动效开启时直接切换开/合态，零弹簧晃动。
 */
@Composable
fun SolSwipeRevealRow(
    actions: List<SolSwipeAction>,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    if (actions.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .let { if (onClick != null) it.clickable(role = Role.Button, onClick = onClick) else it },
            content = content,
        )
        return
    }
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberSolbraidHaptics()
    val density = LocalDensity.current
    val revealWidthDp = (actions.size * 68).coerceIn(72, 220).dp
    val revealWidthPx = with(density) { revealWidthDp.toPx() }

    var isOpen by remember { mutableStateOf(false) }
    var rawOffset by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }

    val targetOffset = if (dragging) rawOffset else if (isOpen) -revealWidthPx else 0f
    val animatedOffset by animateFloatAsState(
        targetValue = targetOffset,
        animationSpec = if (reducedMotion) tween(0) else SolMotionTokens.LayoutSpring,
        label = "solSwipeOffset",
    )
    val effectiveOffset = if (dragging && !reducedMotion) rawOffset else animatedOffset

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .clip(d.cardShape)
            .semantics {
                stateDescription = if (isOpen) "操作栏已展开" else "可向左滑动查看更多操作"
                customActions = actions.map { act ->
                    CustomAccessibilityAction(act.label) {
                        act.onClick()
                        true
                    }
                }
            },
    ) {
        Row(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .width(revealWidthDp)
                .fillMaxHeight()
                .padding(start = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            actions.forEach { act ->
                val colors = rememberSolToneColors(tone = act.tone, variant = SolButtonVariant.Solid)
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(d.shape(10.dp))
                        .background(colors.container)
                        .clickable(role = Role.Button) {
                            if (act.tone == SolTone.Danger) haptics.reject() else haptics.confirm()
                            isOpen = false
                            act.onClick()
                        }
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
                ) {
                    if (act.icon != null) {
                        Icon(
                            imageVector = act.icon,
                            contentDescription = null,
                            tint = colors.content,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    SolSingleLineText(
                        text = act.label,
                        color = colors.content,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .offset { IntOffset(effectiveOffset.roundToInt(), 0) }
                .pointerInput(revealWidthPx) {
                    var lastDragDelta = 0f
                    detectHorizontalDragGestures(
                        onDragStart = {
                            dragging = true
                            rawOffset = if (isOpen) -revealWidthPx else 0f
                            lastDragDelta = 0f
                        },
                        onDragEnd = {
                            val snap = resolveSolSwipeSnap(rawOffset, lastDragDelta * 30f, revealWidthPx)
                            val nextOpen = snap == SolSwipeSnap.OPEN
                            if (nextOpen != isOpen) haptics.threshold()
                            isOpen = nextOpen
                            dragging = false
                        },
                        onDragCancel = {
                            dragging = false
                            rawOffset = if (isOpen) -revealWidthPx else 0f
                        },
                        onHorizontalDrag = { _, dragAmount ->
                            lastDragDelta = dragAmount
                            rawOffset = (rawOffset + dragAmount).coerceIn(-revealWidthPx, 0f)
                        },
                    )
                }
                .let { mod ->
                    if (onClick != null || isOpen) {
                        mod.clickable(role = Role.Button) {
                            if (isOpen) isOpen = false else onClick?.invoke()
                        }
                    } else {
                        mod
                    }
                },
            content = content,
        )
    }
}

/**
 * 触摸拖拽 + 无障碍步进双通道可排序列表（对标 Cilo `Sortable` + beUI `Sortable List`）：
 * 支持按住拖拽句柄上下调整顺序，同时提供上移/下移轻量按钮与 TalkBack 快捷动作。
 */
@Composable
fun <T> SolSortableList(
    items: List<T>,
    key: (T) -> Any,
    onMove: (fromIndex: Int, toIndex: Int) -> Unit,
    modifier: Modifier = Modifier,
    showStepButtons: Boolean = true,
    itemContent: @Composable (index: Int, item: T, isDragging: Boolean) -> Unit,
) {
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberSolbraidHaptics()
    val density = LocalDensity.current
    val rowStepPx = with(density) { 56.dp.toPx() }
    val latestOnMove by rememberUpdatedState(onMove)
    val latestItemCount by rememberUpdatedState(items.size)
    var draggingKey by remember { mutableStateOf<Any?>(null) }
    var dragAccumY by remember { mutableFloatStateOf(0f) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(d.space(SolSpacing.Xs)),
    ) {
        items.forEachIndexed { index, item ->
            val itemKey = key(item)
            key(itemKey) {
                val latestIndex by rememberUpdatedState(index)
                val isDragging = draggingKey == itemKey
                val shape = d.shape(12.dp)

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .zIndex(if (isDragging) 1f else 0f)
                        .graphicsLayer {
                            if (isDragging && !reducedMotion) {
                                translationY = dragAccumY * 0.25f
                                scaleX = 1.015f
                                scaleY = 1.015f
                            }
                        }
                        .clip(shape)
                        .background(if (isDragging) g.surfaceElevated else g.surface)
                        .border(
                            if (isDragging) d.borderFocused else d.borderWidth,
                            if (isDragging) g.accent else g.border.copy(alpha = 0.78f),
                            shape,
                        )
                        .semantics {
                            val actions = buildList {
                                if (index > 0) add(CustomAccessibilityAction("上移") { latestOnMove(index, index - 1); true })
                                if (index < items.lastIndex) add(CustomAccessibilityAction("下移") { latestOnMove(index, index + 1); true })
                            }
                            if (actions.isNotEmpty()) customActions = actions
                        }
                        .padding(horizontal = d.space(10.dp), vertical = d.space(8.dp)),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SolSpacing.Sm),
                ) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(d.shape(7.dp))
                            .background(g.surfaceSubtle)
                            .pointerInput(itemKey) {
                                detectVerticalDragGestures(
                                    onDragStart = {
                                        draggingKey = itemKey
                                        dragAccumY = 0f
                                        haptics.segmentTick()
                                    },
                                    onDragEnd = {
                                        draggingKey = null
                                        dragAccumY = 0f
                                    },
                                    onDragCancel = {
                                        draggingKey = null
                                        dragAccumY = 0f
                                    },
                                    onVerticalDrag = { _, dragAmount ->
                                        dragAccumY += dragAmount
                                        val curIdx = latestIndex
                                        val lastIdx = latestItemCount - 1
                                        if (dragAccumY >= rowStepPx && curIdx in 0 until lastIdx) {
                                            latestOnMove(curIdx, curIdx + 1)
                                            dragAccumY -= rowStepPx
                                            haptics.segmentTick()
                                        } else if (dragAccumY <= -rowStepPx && curIdx in 1..lastIdx) {
                                            latestOnMove(curIdx, curIdx - 1)
                                            dragAccumY += rowStepPx
                                            haptics.segmentTick()
                                        }
                                    },
                                )
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = GaliaisIcons.SwapHoriz,
                            contentDescription = "拖拽调整顺序",
                            tint = if (isDragging) g.accent else g.inkMuted,
                            modifier = Modifier.size(14.dp).graphicsLayer { rotationZ = 90f },
                        )
                    }

                    Box(Modifier.weight(1f)) {
                        itemContent(index, item, isDragging)
                    }

                    if (showStepButtons && items.size > 1) {
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            SolIconButton(
                                icon = GaliaisIcons.ArrowUp,
                                contentDescription = "上移一项",
                                onClick = {
                                    haptics.segmentTick()
                                    latestOnMove(index, index - 1)
                                },
                                enabled = index > 0,
                                size = SolSize.Xs,
                                variant = SolButtonVariant.Ghost,
                            )
                            SolIconButton(
                                icon = GaliaisIcons.ArrowDown,
                                contentDescription = "下移一项",
                                onClick = {
                                    haptics.segmentTick()
                                    latestOnMove(index, index + 1)
                                },
                                enabled = index < items.lastIndex,
                                size = SolSize.Xs,
                                variant = SolButtonVariant.Ghost,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 左右对比滑杆容器（对标 beUI `Before After Slider`）：
 * 支持任意 [before] / [after] Compose 内容对比（图表、排版、图像、渲染结果），
 * 支持拖动与点击定位，越过 50% 中线给触觉刻度反馈。
 */
@Composable
fun SolCompareSlider(
    before: @Composable BoxScope.() -> Unit,
    after: @Composable BoxScope.() -> Unit,
    modifier: Modifier = Modifier,
    initialFraction: Float = 0.5f,
    beforeLabel: String = "修改前",
    afterLabel: String = "修改后",
) {
    val g = G
    val d = D
    val haptics = rememberSolbraidHaptics()
    var fraction by remember(initialFraction) {
        val safe = if (initialFraction.isFinite()) initialFraction else 0.5f
        mutableFloatStateOf(safe.coerceIn(0.05f, 0.95f))
    }
    var measuredWidthPx by remember { mutableFloatStateOf(0f) }
    val shape = d.cardShape

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .border(d.borderWidth, g.border, shape)
            .onSizeChanged { measuredWidthPx = it.width.toFloat() }
            .pointerInput(Unit) {
                detectTapGestures { pos ->
                    val next = computeSolSplitFraction(pos.x, this.size.width.toFloat())
                    if ((fraction < 0.5f && next >= 0.5f) || (fraction > 0.5f && next <= 0.5f)) {
                        haptics.segmentTick()
                    }
                    fraction = next
                }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures { change, _ ->
                    change.consume()
                    val next = computeSolSplitFraction(change.position.x, this.size.width.toFloat())
                    if ((fraction < 0.5f && next >= 0.5f) || (fraction > 0.5f && next <= 0.5f)) {
                        haptics.segmentTick()
                    }
                    fraction = next
                }
            },
    ) {
        Box(modifier = Modifier.fillMaxSize(), content = after)

        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawWithContent {
                    clipRect(right = this.size.width * fraction) {
                        this@drawWithContent.drawContent()
                    }
                },
            content = before,
        )

        if (beforeLabel.isNotBlank()) {
            SolBadge(
                text = beforeLabel,
                tone = SolTone.Neutral,
                modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
            )
        }
        if (afterLabel.isNotBlank()) {
            SolBadge(
                text = afterLabel,
                tone = SolTone.Accent,
                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
            )
        }

        // 中央分割线与抓握圆钮（首帧直接依据 constraints 估算宽度，避免左上角半裁切闪烁）
        Canvas(Modifier.matchParentSize()) {
            val splitX = this.size.width * fraction
            drawLine(
                color = g.accent,
                start = Offset(splitX, 0f),
                end = Offset(splitX, this.size.height),
                strokeWidth = 2.dp.toPx(),
            )
        }
        val resolvedWidthPx = when {
            measuredWidthPx > 0f -> measuredWidthPx
            constraints.hasBoundedWidth -> constraints.maxWidth.toFloat()
            else -> 0f
        }
        if (resolvedWidthPx > 0f) {
            val density = LocalDensity.current
            val knobOffsetX = with(density) { (resolvedWidthPx * fraction - 13.dp.toPx()).roundToInt() }
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .offset { IntOffset(knobOffsetX, 0) }
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(g.surfaceElevated)
                    .border(1.5.dp, g.accent, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = GaliaisIcons.SwapHoriz,
                    contentDescription = "拖动对比分割线",
                    tint = g.accent,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}
