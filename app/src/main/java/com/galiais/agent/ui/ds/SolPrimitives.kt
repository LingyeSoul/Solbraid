package com.galiais.agent.ui.ds

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.LocalReducedMotion
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Solbraid 内置组件库 Layer 1：无样式行为原语与窄屏安全布局契约（吸收 Base UI + Cilo Core 思路）。
 * 全部状态机与判定函数均保持纯逻辑可测试，不耦合具体皮肤。
 */

/** 长按防误触三态结果（适用于强制停止、删除、重置等高风险动作）。 */
enum class SolHoldOutcome {
    TAP,
    HOLD_COMPLETED,
    CANCELLED,
}

/** 长按确认规格参数（默认 3000ms，与运行态停止按钮一致，可按场景覆盖如 1200ms 删除确认）。 */
@Immutable
data class SolHoldSpec(
    val holdDurationMs: Long = 3_000L,
    val tickIntervalMs: Long = 1_000L,
    val frameStepMs: Long = 16L,
) {
    init {
        require(holdDurationMs > 0L) { "holdDurationMs must be > 0" }
        require(tickIntervalMs > 0L) { "tickIntervalMs must be > 0" }
        require(frameStepMs > 0L) { "frameStepMs must be > 0" }
    }
}

/**
 * 统一长按防误触判定纯函数：
 * - 按满 `holdDurationMs` 立即完成并锁定（松手不重复触发）；
 * - 未按满且手指在控件范围内松开 -> [SolHoldOutcome.TAP]；
 * - 手指拖离控件或手势被取消 -> [SolHoldOutcome.CANCELLED]。
 */
fun resolveSolHoldOutcome(
    heldMs: Long,
    completedHold: Boolean,
    releasedInside: Boolean,
    holdDurationMs: Long = 3_000L,
): SolHoldOutcome = when {
    completedHold || (releasedInside && heldMs >= holdDurationMs) -> SolHoldOutcome.HOLD_COMPLETED
    releasedInside -> SolHoldOutcome.TAP
    else -> SolHoldOutcome.CANCELLED
}

/** 统一异步/任务生命周期语义状态（跨任务行、工具芯片、子代理状态通用）。 */
enum class SolStatusKind {
    Pending,
    Running,
    Paused,
    WaitingApproval,
    Completed,
    Failed,
    Skipped,
}

/** Headless 折叠展开状态控制器（对标 Base UI `Collapsible` / `Accordion`）。 */
@Stable
class SolDisclosureState(initialExpanded: Boolean = false) {
    var expanded: Boolean by mutableStateOf(initialExpanded)
        private set

    fun open() {
        expanded = true
    }

    fun close() {
        expanded = false
    }

    fun toggle() {
        expanded = !expanded
    }

    fun set(value: Boolean) {
        expanded = value
    }
}

@Composable
fun rememberSolDisclosureState(initialExpanded: Boolean = false): SolDisclosureState {
    val saver = remember {
        Saver<SolDisclosureState, Boolean>(
            save = { it.expanded },
            restore = { SolDisclosureState(it) },
        )
    }
    return rememberSaveable(initialExpanded, saver = saver) {
        SolDisclosureState(initialExpanded)
    }
}

/** Headless 单选状态控制器（对标 Base UI `Tabs` / `ToggleGroup` / `RadioGroup`）。 */
@Stable
class SolSelectionState<T>(initialSelected: T) {
    var selected: T by mutableStateOf(initialSelected)
        private set

    fun select(value: T) {
        selected = value
    }

    fun isSelected(value: T): Boolean = selected == value
}

@Composable
fun <T> rememberSolSelectionState(initialSelected: T): SolSelectionState<T> =
    remember(initialSelected) { SolSelectionState(initialSelected) }

/**
 * 响应减弱动效的按压微缩放修饰符（纯 `Modifier.Node` 实现，彻底淘汰 `composed {}`）：
 * - 无额外子组合与 Modifier 物化开销，静止态零动画调度；
 * - 在 `placeWithLayer` 绘制层读取 `scaleState.value` 实现 0 重组微缩放，开启 `LocalReducedMotion` 时静默。
 */
fun Modifier.solPressScale(
    interactionSource: InteractionSource,
    enabled: Boolean = true,
    pressedScale: Float = 0.95f,
): Modifier = this then SolPressScaleElement(
    interactionSource = interactionSource,
    enabled = enabled,
    pressedScale = pressedScale,
)

private data class SolPressScaleElement(
    val interactionSource: InteractionSource,
    val enabled: Boolean,
    val pressedScale: Float,
) : ModifierNodeElement<SolPressScaleNode>() {
    override fun create(): SolPressScaleNode = SolPressScaleNode(interactionSource, enabled, pressedScale)

    override fun update(node: SolPressScaleNode) {
        node.updateSpec(interactionSource, enabled, pressedScale)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "solPressScale"
        properties["enabled"] = enabled
        properties["pressedScale"] = pressedScale
    }
}

private class SolPressScaleNode(
    private var interactionSource: InteractionSource,
    private var enabled: Boolean,
    private var pressedScale: Float,
) : Modifier.Node(), LayoutModifierNode, CompositionLocalConsumerModifierNode {
    private val scaleState = Animatable(1f)
    private var collectJob: Job? = null
    private var animJob: Job? = null
    private var activePresses: Int = 0

    override fun onAttach() {
        startCollecting()
    }

    override fun onDetach() {
        collectJob?.cancel()
        collectJob = null
        animJob?.cancel()
        animJob = null
        activePresses = 0
    }

    fun updateSpec(source: InteractionSource, isEnabled: Boolean, targetScale: Float) {
        val sourceChanged = interactionSource !== source
        val targetChanged = enabled != isEnabled || pressedScale != targetScale
        interactionSource = source
        enabled = isEnabled
        pressedScale = targetScale
        if (sourceChanged && isAttached) {
            activePresses = 0
            startCollecting()
            animateToTarget()
        } else if (targetChanged && isAttached) {
            animateToTarget()
        }
    }

    private fun startCollecting() {
        collectJob?.cancel()
        collectJob = coroutineScope.launch {
            val source = interactionSource
            source.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> {
                        activePresses++
                        animateToTarget()
                    }
                    is PressInteraction.Release, is PressInteraction.Cancel -> {
                        activePresses = (activePresses - 1).coerceAtLeast(0)
                        animateToTarget()
                    }
                }
            }
        }
    }

    private fun animateToTarget() {
        if (!isAttached) return
        val reducedMotion = runCatching { currentValueOf(LocalReducedMotion) }.getOrDefault(false)
        val target = if (!reducedMotion && enabled && activePresses > 0) pressedScale else 1f
        if (scaleState.targetValue == target && (!scaleState.isRunning || scaleState.value == target)) return
        animJob?.cancel()
        animJob = coroutineScope.launch {
            if (reducedMotion) {
                scaleState.snapTo(1f)
            } else {
                scaleState.animateTo(target, SolMotionTokens.PressSpring)
            }
        }
    }

    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            placeable.placeWithLayer(0, 0) {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
        }
    }
}

/**
 * 零重组绘制层动画表面（背景填充 + 固定描边）：
 * - 通过 `drawWithCache` 缓存 `Outline` 与 `Stroke` 对象（尺寸/圆角未变时动画全程零对象分配）；
 * - 在 Draw 阶段直接读取 `State<Color>`，背景与描边过渡全程 0 重组；
 * - 描边为透明时仅跳过绘制而不增删 Modifier 节点，彻底消除条件 `.border(...)` 引起的节点重挂载闪烁。
 */
fun Modifier.solAnimatedSurface(
    shape: Shape,
    backgroundColor: State<Color>,
    borderColor: State<Color>? = null,
    borderWidth: Dp = 0.75.dp,
): Modifier = this
    .clip(shape)
    .drawWithCache {
        val outline = shape.createOutline(size, layoutDirection, this)
        val stroke = if (borderWidth > 0.dp) {
            Stroke(width = (borderWidth.toPx() * 2f).coerceAtLeast(1f))
        } else {
            null
        }
        onDrawWithContent {
            val bg = backgroundColor.value
            if (bg.alpha > 0f) {
                drawOutline(outline = outline, color = bg)
            }
            drawContent()
            val border = borderColor?.value ?: Color.Transparent
            if (border.alpha > 0f && stroke != null) {
                drawOutline(
                    outline = outline,
                    color = border,
                    style = stroke,
                )
            }
        }
    }

/** 纯函数计算等宽轨道滑动指示器的几何区间（零 `BoxWithConstraints` 子组合，宽度变化时绝不重播飞入动画）。 */
fun computeSlidingIndicatorBoundsPx(
    containerWidthPx: Float,
    slotCount: Int,
    gapPx: Float,
    animatedIndex: Float,
): Pair<Float, Float> {
    if (slotCount <= 0 || containerWidthPx <= 0f) return 0f to 0f
    val clampedGap = gapPx.coerceAtLeast(0f)
    val slotWidth = ((containerWidthPx - clampedGap * (slotCount - 1)) / slotCount).coerceAtLeast(0f)
    val clampedIdx = animatedIndex.coerceIn(0f, (slotCount - 1).toFloat())
    val left = (slotWidth + clampedGap) * clampedIdx
    return left to slotWidth
}

/** 纯函数计算不等宽（自适应/可滚动）标签栏单一滑动指示器的 `(leftPx, widthPx)` 区间，彻底消除多标签同时渐隐残影。 */
fun computeVariableSlidingIndicatorBoundsPx(
    itemLeftsPx: FloatArray,
    itemWidthsPx: FloatArray,
    animatedIndex: Float,
): Pair<Float, Float> {
    val count = minOf(itemLeftsPx.size, itemWidthsPx.size)
    if (count <= 0 || !animatedIndex.isFinite()) return 0f to 0f
    val clamped = animatedIndex.coerceIn(0f, (count - 1).toFloat())
    val lo = clamped.toInt().coerceIn(0, count - 1)
    val hi = (lo + 1).coerceAtMost(count - 1)
    val frac = (clamped - lo).coerceIn(0f, 1f)
    val loLeft = itemLeftsPx[lo].takeIf { it.isFinite() } ?: 0f
    val hiLeft = itemLeftsPx[hi].takeIf { it.isFinite() } ?: loLeft
    val loW = itemWidthsPx[lo].takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
    val hiW = itemWidthsPx[hi].takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: loW
    val left = loLeft + (hiLeft - loLeft) * frac
    val width = (loW + (hiW - loW) * frac).coerceAtLeast(0f)
    return left to width
}

/**
 * 窄屏安全单行文本原语：强制 `maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis`，
 * 可选等宽数字 `tabularNumbers = true`（`tnum`）消除计时与计数横跳。
 * 所有按钮、芯片、徽标与紧凑统计文本必须优先使用本原语，根治“复\n制”竖排折字。
 */
@Composable
fun SolSingleLineText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = G.ink,
    style: TextStyle = MaterialTheme.typography.labelMedium,
    fontWeight: FontWeight? = null,
    fontFamily: FontFamily? = null,
    tabularNumbers: Boolean = false,
) {
    val resolvedStyle = remember(style, tabularNumbers) {
        if (tabularNumbers) style.copy(fontFeatureSettings = "tnum") else style
    }
    Text(
        text = text,
        modifier = modifier,
        color = color,
        style = resolvedStyle,
        fontWeight = fontWeight,
        fontFamily = fontFamily,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * Draw 期动态着色的单行文本原语：通过 Foundation `BasicText` 的 `ColorProducer` 在绘制期读取 `colorState.value`，
 * 彻底消除按钮/筛选芯片/分段栏/底部导航在文字配色过渡时的逐帧重组。
 */
@Composable
fun SolAnimatedSingleLineText(
    text: String,
    colorState: State<Color>,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.labelMedium,
    fontWeight: FontWeight? = null,
    fontFamily: FontFamily? = null,
    tabularNumbers: Boolean = false,
) {
    val resolvedStyle = remember(style, fontWeight, fontFamily, tabularNumbers) {
        style.copy(
            fontWeight = fontWeight ?: style.fontWeight,
            fontFamily = fontFamily ?: style.fontFamily,
            fontFeatureSettings = if (tabularNumbers) "tnum" else style.fontFeatureSettings,
        )
    }
    BasicText(
        text = text,
        modifier = modifier,
        style = resolvedStyle,
        color = { colorState.value },
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * 抗挤压操作条布局原语：
 * - `wrap = false`（默认）：横向单行可滚动（`horizontalScroll`），永不挤压子按钮宽度；
 * - `wrap = true`：流式折行（`FlowRow`），适合大组标签或需要一次全览的筛选芯片。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SolAdaptiveActionRow(
    modifier: Modifier = Modifier,
    wrap: Boolean = false,
    spacing: Dp = SolSpacing.Xs,
    content: @Composable RowScope.() -> Unit,
) {
    val gap = D.space(spacing)
    if (wrap) {
        val rowScopeAdapter = remember {
            object : RowScope {
                override fun Modifier.weight(weight: Float, fill: Boolean): Modifier = this
                override fun Modifier.align(alignment: Alignment.Vertical): Modifier = this
                override fun Modifier.alignBy(alignmentLineBlock: (androidx.compose.ui.layout.Measured) -> Int): Modifier = this
                override fun Modifier.alignBy(alignmentLine: androidx.compose.ui.layout.HorizontalAlignmentLine): Modifier = this
                override fun Modifier.alignByBaseline(): Modifier = this
            }
        }
        FlowRow(
            modifier = modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalArrangement = Arrangement.spacedBy(gap),
        ) {
            rowScopeAdapter.content()
        }
    } else {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
    }
}
