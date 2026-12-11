package com.galiais.agent.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.ui.ds.SolMotionTokens
import com.galiais.agent.ui.ds.solPressScale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val ComposerTapSpring = GaliaisMotion.BouncyPressSpring

/** 极简无框图标按钮（对标 ChatGPT App 底栏 `+` 与 `🛡`）：常态零底色零描边，仅按压/展开浮现轻柔柔光。 */
@Composable
internal fun ComposerBorderlessIconButton(
    icon: ImageVector,
    tint: Color,
    contentDescription: String,
    enabled: Boolean = true,
    expanded: Boolean = false,
    iconSize: Dp = 19.dp,
    rotationDegrees: Float = 0f,
    badgeDotColor: Color? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberSolbraidHaptics()
    val reducedMotion = LocalReducedMotion.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val rot by animateFloatAsState(
        targetValue = rotationDegrees,
        animationSpec = tween(SolMotionTokens.resolveDuration(SolMotionTokens.POPOVER_MS, reducedMotion), easing = FastOutSlowInEasing),
        label = "composerIconRot",
    )
    val bg by animateColorAsState(
        targetValue = when {
            expanded -> G.surfaceSubtle.copy(alpha = if (G.dark) 0.85f else 0.92f)
            enabled && pressed -> G.surfaceSubtle.copy(alpha = if (G.dark) 0.65f else 0.78f)
            else -> G.surfaceSubtle.copy(alpha = 0f)
        },
        animationSpec = tween(SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)),
        label = "composerIconBg",
    )
    Box(
        modifier = modifier
            .size(34.dp)
            .solPressScale(interaction, enabled = enabled, pressedScale = 0.92f)
            .clip(CircleShape)
            .background(bg)
            .semantics { this.contentDescription = contentDescription }
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = {
                    haptics.segmentTick()
                    onClick()
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (enabled) tint else G.inkSubtle.copy(alpha = 0.55f),
            modifier = Modifier
                .size(iconSize)
                .graphicsLayer { rotationZ = rot },
        )
        if (badgeDotColor != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 6.dp, end = 5.dp)
                    .size(5.5.dp)
                    .clip(CircleShape)
                    .background(badgeDotColor),
            )
        }
    }
}

/** 极简无框模型与推理档位文本触发器（对标 ChatGPT App `6.2 Sol 低`）：零胶囊零描边零箭头，纯排印层次。 */
@Composable
internal fun ComposerModelTextTrigger(
    modelLabel: String,
    effortLabel: String?,
    fastTierActive: Boolean,
    enabled: Boolean,
    expanded: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberSolbraidHaptics()
    val reducedMotion = LocalReducedMotion.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val shape = RoundedCornerShape(10.dp)
    val bg by animateColorAsState(
        targetValue = when {
            expanded -> G.surfaceSubtle.copy(alpha = if (G.dark) 0.85f else 0.90f)
            enabled && pressed -> G.surfaceSubtle.copy(alpha = if (G.dark) 0.60f else 0.72f)
            else -> G.surfaceSubtle.copy(alpha = 0f)
        },
        animationSpec = tween(SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)),
        label = "composerModelTextBg",
    )
    val primaryFg = if (enabled) G.ink else G.inkSubtle
    val secondaryFg = if (enabled) G.inkMuted else G.inkSubtle
    Row(
        modifier = modifier
            .testTag("composer-model")
            .height(34.dp)
            .solPressScale(interaction, enabled = enabled, pressedScale = 0.97f)
            .semantics {
                contentDescription = "模型：$modelLabel${effortLabel?.let { "，推理强度：$it" }.orEmpty()}"
            }
            .clip(shape)
            .background(bg)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = {
                    haptics.segmentTick()
                    onClick()
                },
            )
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.5.dp),
    ) {
        Text(
            modelLabel,
            style = MaterialTheme.typography.labelLarge,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = primaryFg,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (!effortLabel.isNullOrBlank()) {
            Text(
                effortLabel,
                style = MaterialTheme.typography.labelMedium,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = secondaryFg,
                maxLines = 1,
                softWrap = false,
            )
        }
        if (fastTierActive) {
            Text(
                "快",
                style = MaterialTheme.typography.labelSmall,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = G.warning,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/** 极简无框上下文进度环（常态零圆底零描边，与 `+` / `🛡` 等光学线宽，点击弹出完整用量与压缩卡片）。 */
@Composable
internal fun ComposerBorderlessContextRing(
    ratio: Float?,
    hasData: Boolean,
    expanded: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberSolbraidHaptics()
    val reducedMotion = LocalReducedMotion.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val sweep by animateFloatAsState(
        targetValue = if (hasData && ratio != null) (ratio.coerceIn(0.05f, 1f) * 360f) else 0f,
        animationSpec = tween(SolMotionTokens.resolveDuration(260, reducedMotion), easing = FastOutSlowInEasing),
        label = "composerRingSweep",
    )
    val bg by animateColorAsState(
        targetValue = when {
            expanded -> G.surfaceSubtle.copy(alpha = if (G.dark) 0.85f else 0.92f)
            pressed -> G.surfaceSubtle.copy(alpha = if (G.dark) 0.65f else 0.78f)
            else -> G.surfaceSubtle.copy(alpha = 0f)
        },
        animationSpec = tween(SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)),
        label = "composerRingBg",
    )
    val scale = if (pressed && !reducedMotion) 0.92f else 1f
    val track = G.borderStrong.copy(alpha = if (hasData) 0.56f else 0.42f)
    val arc = when {
        !hasData -> Color.Transparent
        ratio != null && ratio >= 0.85f -> G.danger
        ratio != null && ratio >= 0.65f -> G.warning
        else -> G.ink
    }
    val dotColor = if (expanded) G.accent else G.inkMuted
    val desc = when {
        !hasData -> "尚无上下文用量数据"
        ratio == null -> "已统计 Token，容量上限未知"
        else -> "上下文用量 ${(ratio * 100).toInt()}%"
    }
    Box(
        modifier = modifier
            .size(34.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(CircleShape)
            .background(bg)
            .semantics { contentDescription = desc }
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = {
                    haptics.clockTick()
                    onClick()
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(17.5.dp)) {
            val stroke = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
            drawArc(color = track, startAngle = 0f, sweepAngle = 360f, useCenter = false, style = stroke)
            if (hasData && ratio == null) {
                drawCircle(color = dotColor, radius = 2.4.dp.toPx())
            } else if (hasData && sweep > 0f) {
                drawArc(
                    color = arc,
                    startAngle = -90f,
                    sweepAngle = sweep,
                    useCenter = false,
                    style = stroke,
                )
            }
        }
    }
}

internal const val COMPOSER_STOP_HOLD_DURATION_MS = 3_000L

internal enum class RunningHoldOutcome { PAUSE, STOP, CANCELLED }

/** 解析运行态单按钮手势结果：长按 ≥ 3 秒触发停止，短按松开触发暂停，拖离/取消则无动作。 */
internal fun resolveRunningButtonHoldOutcome(
    heldMs: Long,
    completedHold: Boolean,
    releasedInside: Boolean,
): RunningHoldOutcome = when {
    completedHold || heldMs >= COMPOSER_STOP_HOLD_DURATION_MS -> RunningHoldOutcome.STOP
    releasedInside -> RunningHoldOutcome.PAUSE
    else -> RunningHoldOutcome.CANCELLED
}

/** 唯一视觉焦点主按钮（对标 ChatGPT App）：空态隐藏省出留白，输入/运行（轻按暂停·长按3秒停止）/暂停（继续）/编辑态平滑切换。 */
@Composable
internal fun ComposerPrimaryActionSlot(
    visible: Boolean,
    isRunning: Boolean,
    isEditingMode: Boolean,
    canSend: Boolean,
    onSend: () -> Unit,
    onInterrupt: () -> Unit,
    modifier: Modifier = Modifier,
    isPaused: Boolean = false,
    onPause: (() -> Unit)? = null,
    onResume: (() -> Unit)? = null,
    onHoldStopProgress: ((Float) -> Unit)? = null,
) {
    val sizeDp = if (D.material) 38.dp else 36.dp
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = expandHorizontally(tween(150, easing = GaliaisMotion.SnappyEaseOut), expandFrom = Alignment.End) +
            fadeIn(tween(120, easing = GaliaisMotion.SnappyEaseOut)) +
            scaleIn(tween(150, easing = GaliaisMotion.SnappyEaseOut), initialScale = 0.80f),
        exit = shrinkHorizontally(tween(120, easing = GaliaisMotion.SnappyEaseExit), shrinkTowards = Alignment.End) +
            fadeOut(tween(90, easing = GaliaisMotion.SnappyEaseExit)) +
            scaleOut(tween(120, easing = GaliaisMotion.SnappyEaseExit), targetScale = 0.80f),
    ) {
        val slotMode = when {
            isRunning -> 1
            isEditingMode -> 2
            isPaused && !canSend && onResume != null -> 3
            else -> 0
        }
        AnimatedContent(
            targetState = slotMode,
            modifier = Modifier.padding(start = 6.dp).height(sizeDp),
            contentAlignment = Alignment.Center,
            transitionSpec = { (fadeIn(tween(120)) togetherWith fadeOut(tween(90))).using(null) },
            label = "composerPrimaryAction",
        ) { mode ->
            val haptics = rememberSolbraidHaptics()
            val reducedMotion = LocalReducedMotion.current
            val interaction = remember { MutableInteractionSource() }
            val pressed by interaction.collectIsPressedAsState()
            val clickableNow = mode == 1 || mode == 3 || canSend
            val scale by animateFloatAsState(
                targetValue = if (clickableNow && pressed && !reducedMotion) 0.92f else 1f,
                animationSpec = if (reducedMotion) tween(0) else ComposerTapSpring,
                label = "composerActionScale",
            )
            val buttonShape = if (D.cardStyle == "hardware_tactile" || D.buttonStyle == "chamfer_tactile") {
                RoundedCornerShape(8.dp)
            } else {
                CircleShape
            }
            if (mode == 1) {
                val scope = rememberCoroutineScope()
                var holding by remember { mutableStateOf(false) }
                var holdProgress by remember { mutableFloatStateOf(0f) }
                val latestOnPause by rememberUpdatedState(onPause ?: onInterrupt)
                val latestOnInterrupt by rememberUpdatedState(onInterrupt)
                val latestOnHoldProgress by rememberUpdatedState(onHoldStopProgress)
                DisposableEffect(Unit) {
                    onDispose { latestOnHoldProgress?.invoke(0f) }
                }
                val holdScale by animateFloatAsState(
                    targetValue = if (holding && !reducedMotion) 0.93f else 1f,
                    animationSpec = if (reducedMotion) tween(0) else ComposerTapSpring,
                    label = "composerHoldScale",
                )
                val baseBg = lerp(G.warningTint, G.danger, holdProgress.coerceIn(0f, 1f))
                val iconTint = if (holdProgress >= 0.45f) G.onDanger else G.warning
                val ringColor = G.danger
                Box(
                    modifier = Modifier
                        .size(sizeDp)
                        .graphicsLayer { scaleX = holdScale; scaleY = holdScale }
                        .clip(CircleShape)
                        .background(baseBg)
                        .border(0.9.dp, if (holdProgress > 0.02f) ringColor.copy(alpha = 0.5f) else G.warning.copy(alpha = 0.5f), CircleShape)
                        .semantics {
                            role = Role.Button
                            contentDescription = "轻按暂停，长按3秒停止"
                            onClick(label = "暂停任务") {
                                haptics.confirm()
                                latestOnPause()
                                true
                            }
                            customActions = listOf(
                                CustomAccessibilityAction("停止任务") {
                                    haptics.reject()
                                    latestOnInterrupt()
                                    true
                                },
                            )
                        }
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onPress = {
                                    val startNs = System.nanoTime()
                                    var firedStop = false
                                    holding = true
                                    val ticker = scope.launch {
                                        var lastTickSec = 0
                                        while (true) {
                                            val elapsed = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
                                            val p = (elapsed.toFloat() / COMPOSER_STOP_HOLD_DURATION_MS.toFloat()).coerceIn(0f, 1f)
                                            holdProgress = p
                                            latestOnHoldProgress?.invoke(p)
                                            val wholeSec = (elapsed / 1000L).toInt()
                                            if (wholeSec in 1..2 && wholeSec > lastTickSec) {
                                                lastTickSec = wholeSec
                                                haptics.clockTick()
                                            }
                                            if (elapsed >= COMPOSER_STOP_HOLD_DURATION_MS) {
                                                firedStop = true
                                                haptics.reject()
                                                latestOnInterrupt()
                                                break
                                            }
                                            delay(32L)
                                        }
                                    }
                                    val releasedInside = try {
                                        tryAwaitRelease()
                                    } finally {
                                        ticker.cancel()
                                        holding = false
                                        holdProgress = 0f
                                        latestOnHoldProgress?.invoke(0f)
                                    }
                                    val heldMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
                                    when (resolveRunningButtonHoldOutcome(heldMs, firedStop, releasedInside)) {
                                        RunningHoldOutcome.PAUSE -> {
                                            haptics.confirm()
                                            latestOnPause()
                                        }
                                        RunningHoldOutcome.STOP -> if (!firedStop) {
                                            haptics.reject()
                                            latestOnInterrupt()
                                        }
                                        RunningHoldOutcome.CANCELLED -> Unit
                                    }
                                },
                            )
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (holdProgress > 0.01f) {
                        Canvas(Modifier.fillMaxSize()) {
                            val strokePx = 3.dp.toPx()
                            val inset = strokePx / 2f
                            drawArc(
                                color = ringColor,
                                startAngle = -90f,
                                sweepAngle = 360f * holdProgress.coerceIn(0f, 1f),
                                useCenter = false,
                                topLeft = Offset(inset, inset),
                                size = Size(size.width - strokePx, size.height - strokePx),
                                style = Stroke(width = strokePx, cap = StrokeCap.Round),
                            )
                        }
                    }
                    Icon(
                        imageVector = if (holdProgress >= 0.14f) GaliaisIcons.Stop else GaliaisIcons.Pause,
                        contentDescription = null,
                        tint = iconTint,
                        modifier = Modifier.size(14.dp),
                    )
                }
            } else if (mode == 3 && onResume != null) {
                val bg by animateColorAsState(
                    targetValue = if (pressed) lerp(G.accent, Color.Black, 0.10f) else G.accent,
                    animationSpec = tween(120),
                    label = "composerResumeBg",
                )
                Row(
                    modifier = Modifier
                        .height(sizeDp)
                        .graphicsLayer { scaleX = scale; scaleY = scale }
                        .clip(buttonShape)
                        .background(bg)
                        .semantics { contentDescription = "继续执行" }
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                            role = Role.Button,
                            onClick = {
                                haptics.confirm()
                                onResume()
                            },
                        )
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(GaliaisIcons.Play, contentDescription = null, tint = G.onAccent, modifier = Modifier.size(13.dp))
                    Text(
                        "继续",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = G.onAccent,
                        maxLines = 1,
                    )
                }
            } else if (mode == 2) {
                val baseBg = if (canSend) G.accent else G.surfaceSubtle
                val bg by animateColorAsState(
                    targetValue = if (canSend && pressed) lerp(baseBg, Color.Black, 0.10f) else baseBg,
                    animationSpec = tween(120),
                    label = "composerResendBg",
                )
                Row(
                    modifier = Modifier
                        .height(sizeDp)
                        .graphicsLayer { scaleX = scale; scaleY = scale }
                        .clip(buttonShape)
                        .background(bg)
                        .semantics { contentDescription = "确认重发消息" }
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                            enabled = canSend,
                            role = Role.Button,
                            onClick = onSend,
                        )
                        .padding(horizontal = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        GaliaisIcons.ArrowUp,
                        contentDescription = null,
                        tint = if (canSend) G.onAccent else G.inkSubtle,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        "重发",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (canSend) G.onAccent else G.inkSubtle,
                        maxLines = 1,
                    )
                }
            } else {
                val baseBg = if (canSend) G.accent else G.surfaceSubtle
                val bg by animateColorAsState(
                    targetValue = if (canSend && pressed) lerp(baseBg, Color.Black, 0.10f) else baseBg,
                    animationSpec = tween(120),
                    label = "composerSendBg",
                )
                Box(
                    modifier = Modifier
                        .size(sizeDp)
                        .graphicsLayer { scaleX = scale; scaleY = scale }
                        .clip(buttonShape)
                        .background(bg)
                        .semantics { contentDescription = "发送" }
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                            enabled = canSend,
                            role = Role.Button,
                            onClick = onSend,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        GaliaisIcons.ArrowUp,
                        contentDescription = null,
                        tint = if (canSend) G.onAccent else G.inkSubtle,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}
