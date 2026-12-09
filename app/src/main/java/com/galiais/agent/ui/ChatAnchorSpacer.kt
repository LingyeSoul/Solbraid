package com.galiais.agent.ui

import androidx.compose.foundation.lazy.LazyListLayoutInfo

/**
 * Claude 式「提问置顶 + 动态底部留白（BottomSpacer）」流式阅读几何计算器。
 *
 * 工作原理：
 * 1. 用户发送新消息时，在时间线末尾插入动态高度留白，让刚发出的用户气泡平滑吸附至视口顶部；
 * 2. 助手流式回复在用户气泡下方自然生长时，底部留白按 1:1 像素等量收缩，实现前半屏零抖动、零追字阅读；
 * 3. 当本轮总高度撑满整个可读视口后，留白自然归零，后续交由用户自由阅读或点击回底按钮。
 */
internal object ChatAnchorSpacerMath {
    const val MIN_TAIL_SPACER_PX = 2
    /** Claude 字节码实测截断比例：超长用户提问最多保留视口顶部 20%（1/5）可见，确保 AI 首行回复立即落入黄金视线区。 */
    const val MAX_ANCHOR_HEADROOM_DIVISOR = 5

    /** 计算超长提问允许在视口顶部占用的最大像素高度，避免多行提问把 AI 回复挤出首屏。 */
    fun computeMaxAnchorHeadroomPx(anchorItemHeightPx: Int, viewportContentHeightPx: Int): Int {
        if (anchorItemHeightPx <= 0 || viewportContentHeightPx <= 0) return 0
        val cap = (viewportContentHeightPx / MAX_ANCHOR_HEADROOM_DIVISOR).coerceAtLeast(1)
        return minOf(anchorItemHeightPx, cap)
    }

    /** 计算 `animateScrollToItem(index, scrollOffset)` 应使用的偏移量（短提问为 0，超长提问跳过顶部超出 20% 视口的部分）。 */
    fun computeAnchorScrollOffsetPx(anchorItemHeightPx: Int, viewportContentHeightPx: Int): Int {
        if (anchorItemHeightPx <= 0 || viewportContentHeightPx <= 0) return 0
        val headroom = computeMaxAnchorHeadroomPx(anchorItemHeightPx, viewportContentHeightPx)
        return (anchorItemHeightPx - headroom).coerceAtLeast(0)
    }

    /** 根据视口净高度与锚定轮次实际占用像素高度，计算当前所需的底部留白像素。 */
    fun computeSpacerHeightPx(
        viewportContentHeightPx: Int,
        anchoredTurnHeightPx: Int,
        minTailPx: Int = MIN_TAIL_SPACER_PX,
    ): Int {
        if (viewportContentHeightPx <= 0 || anchoredTurnHeightPx <= 0) return minTailPx
        val remaining = viewportContentHeightPx - anchoredTurnHeightPx
        return remaining.coerceAtLeast(minTailPx)
    }

    /**
     * 判断当前列表下方是否存在**真实对话内容**（而非仅剩动态底部留白），
     * 防止提问置顶阶段在空白留白上方误显示「回到底部」悬浮按钮。
     */
    fun hasRealContentBelowViewport(
        layoutInfo: LazyListLayoutInfo,
        canScrollForward: Boolean,
        dynamicSpacerPx: Int,
    ): Boolean {
        val total = layoutInfo.totalItemsCount
        if (total <= 1) return false
        if (dynamicSpacerPx <= MIN_TAIL_SPACER_PX + 2) return canScrollForward
        val lastRealIdx = total - 2
        val visible = layoutInfo.visibleItemsInfo
        val lastVis = visible.lastOrNull() ?: return canScrollForward
        if (lastVis.index < lastRealIdx) return true
        val realItem = visible.firstOrNull { it.index == lastRealIdx } ?: return false
        val viewportEnd = layoutInfo.viewportEndOffset - layoutInfo.afterContentPadding
        return (realItem.offset + realItem.size) > viewportEnd + 4
    }
}

/**
 * 顶部下拉加载更早历史的阻尼、反算、预加载阈值与同步露头几何计算器。
 */
internal object ChatHistoryPullMath {
    private const val DAMPING_SCALE = 1.45f

    /** 平滑指数橡胶阻尼：`rawPx -> [0, maxPx)`，单调递增且起始段轻盈跟手。 */
    fun dampedPullPx(rawPx: Float, maxPx: Float): Float {
        if (rawPx <= 0f || maxPx <= 0f) return 0f
        return (maxPx * (1.0 - kotlin.math.exp((-rawPx / (maxPx * DAMPING_SCALE)).toDouble()))).toFloat()
    }

    /** 由当前视觉位移反算等效原始拉动距离，用于回弹中途二次接住拖拽时无缝衔接、零跳变。 */
    fun inverseDampedPullPx(visualPx: Float, maxPx: Float): Float {
        if (visualPx <= 0f || maxPx <= 0f) return 0f
        val clampedRatio = (visualPx / maxPx).coerceIn(0f, 0.985f)
        return (-maxPx * DAMPING_SCALE * kotlin.math.ln((1.0 - clampedRatio))).toFloat()
    }

    /** 临近顶部静默预加载的项下标阈值：随列表总项数动态放宽（6..14），提前触发分页减少撞顶等待。 */
    fun prefetchTriggerIndex(totalItemsCount: Int): Int {
        if (totalItemsCount <= 0) return -1
        return maxOf(6, totalItemsCount / 4).coerceAtMost(14)
    }

    /** 顶部新页到达后，单帧同步收回拉动位移并露出更早消息边缘的总滚距（单调下行、零回弹）。 */
    fun computePeekScrollPx(currentPullPx: Float, peekExtraPx: Float, minPeekPx: Float): Float {
        return maxOf(currentPullPx.coerceAtLeast(0f) + peekExtraPx.coerceAtLeast(0f), minPeekPx.coerceAtLeast(0f))
    }
}
