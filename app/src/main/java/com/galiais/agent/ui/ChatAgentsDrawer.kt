package com.galiais.agent.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private val DRAWER_SPRING = spring<Float>(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = Spring.StiffnessMediumLow,
)

@Stable
internal class RightAgentsDrawerState(
    private val scope: CoroutineScope,
) {
    val progress = Animatable(0f)
    var drawerWidthPx by mutableFloatStateOf(900f)

    val isVisible: Boolean get() = progress.value > 0.001f || progress.targetValue > 0.001f
    val isOpen: Boolean get() = progress.targetValue >= 0.5f

    fun open() {
        SmartRefreshRateController.boostInteractive()
        scope.launch { progress.animateTo(1f, DRAWER_SPRING) }
    }

    fun close() {
        SmartRefreshRateController.boostInteractive()
        scope.launch { progress.animateTo(0f, DRAWER_SPRING) }
    }

    fun snapProgress(value: Float) {
        scope.launch { progress.snapTo(value.coerceIn(0f, 1f)) }
    }

    fun settle(velocityX: Float) {
        SmartRefreshRateController.boostInteractive()
        val target = if (shouldOpenDrawerOnRelease(progress.value, velocityX)) 1f else 0f
        scope.launch { progress.animateTo(target, DRAWER_SPRING) }
    }
}

@Composable
internal fun rememberRightAgentsDrawerState(): RightAgentsDrawerState {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val containerWidthPx = LocalWindowInfo.current.containerSize.width.toFloat().coerceAtLeast(320f)
    val drawerWidthPx = with(density) {
        (containerWidthPx * 0.84f).toDp().coerceIn(280.dp, 380.dp).toPx()
    }
    return remember(scope) { RightAgentsDrawerState(scope) }.also { state ->
        SideEffect { state.drawerWidthPx = drawerWidthPx }
    }
}

/**
 * 会话内容区左滑拉出右侧边栏手势：
 * - 在 `Main` 阶段检查 `!change.isConsumed`，确保代码块/表格横向滚动、列表垂直滚动、文本选择均优先响应；
 * - 避开系统最右侧边缘返回热区也能在会话任意位置平滑左滑跟手拉出。
 */
internal fun Modifier.chatRightDrawerOpenGesture(
    state: RightAgentsDrawerState,
    enabled: Boolean = true,
): Modifier = if (!enabled) this else this.pointerInput(state) {
    val touchSlop = viewConfiguration.touchSlop
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        var tracking = false
        var startProgress = state.progress.value
        var dragAccumX = 0f
        var velocityTracker: VelocityTracker? = null

        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Main)
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) {
                if (tracking) {
                    val vx = velocityTracker?.calculateVelocity()?.x ?: 0f
                    state.settle(vx)
                }
                break
            }
            if (!tracking) {
                if (change.isConsumed) break
                val totalDx = change.position.x - down.position.x
                val totalDy = change.position.y - down.position.y
                if (abs(totalDy) > touchSlop && abs(totalDy) >= abs(totalDx)) break
                if (totalDx > touchSlop && abs(totalDx) > abs(totalDy) * 1.2f) break
                if (totalDx < -touchSlop && isHorizontalDrawerDrag(totalDx, totalDy, touchSlop)) {
                    tracking = true
                    startProgress = state.progress.value
                    dragAccumX = totalDx
                    velocityTracker = VelocityTracker().also { it.addPosition(change.uptimeMillis, change.position) }
                    change.consume()
                    val width = state.drawerWidthPx.coerceAtLeast(1f)
                    state.snapProgress(startProgress - dragAccumX / width)
                }
            } else {
                val deltaX = change.positionChange().x
                dragAccumX += deltaX
                velocityTracker?.addPosition(change.uptimeMillis, change.position)
                change.consume()
                val width = state.drawerWidthPx.coerceAtLeast(1f)
                state.snapProgress(startProgress - dragAccumX / width)
            }
        }
    }
}

/** 右侧边栏打开后向右滑动平滑关闭。 */
private fun Modifier.chatRightDrawerCloseGesture(state: RightAgentsDrawerState): Modifier =
    this.pointerInput(state) {
        val touchSlop = viewConfiguration.touchSlop
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var tracking = false
            var startProgress = state.progress.value
            var dragAccumX = 0f
            var velocityTracker: VelocityTracker? = null

            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) {
                    if (tracking) {
                        val vx = velocityTracker?.calculateVelocity()?.x ?: 0f
                        state.settle(vx)
                    }
                    break
                }
                if (!tracking) {
                    if (change.isConsumed) break
                    val totalDx = change.position.x - down.position.x
                    val totalDy = change.position.y - down.position.y
                    if (abs(totalDy) > touchSlop && abs(totalDy) >= abs(totalDx)) break
                    if (totalDx < -touchSlop && abs(totalDx) > abs(totalDy) * 1.2f) break
                    if (totalDx > touchSlop && isHorizontalDrawerDrag(totalDx, totalDy, touchSlop)) {
                        tracking = true
                        startProgress = state.progress.value
                        dragAccumX = totalDx
                        velocityTracker = VelocityTracker().also { it.addPosition(change.uptimeMillis, change.position) }
                        change.consume()
                        val width = state.drawerWidthPx.coerceAtLeast(1f)
                        state.snapProgress(startProgress - dragAccumX / width)
                    }
                } else {
                    val deltaX = change.positionChange().x
                    dragAccumX += deltaX
                    velocityTracker?.addPosition(change.uptimeMillis, change.position)
                    change.consume()
                    val width = state.drawerWidthPx.coerceAtLeast(1f)
                    state.snapProgress(startProgress - dragAccumX / width)
                }
            }
        }
    }

@Composable
internal fun ChatAgentsDrawerOverlay(
    drawerState: RightAgentsDrawerState,
    snapshot: SessionAgentsDrawerSnapshot,
    allConversations: Map<ConversationKey, ConversationState>,
    routeSummary: String,
    delegationEnabled: Boolean,
    onOpenConversation: (ConversationKey) -> Unit,
    onCancelDelegation: (parentKey: ConversationKey, itemId: String) -> Unit,
    onConfigurePendingDelegation: (PendingRequest.Delegation) -> Unit,
    onOpenDelegationConfig: () -> Unit,
    onOpenClaudeSubagents: (String?) -> Unit,
) {
    val density = LocalDensity.current
    val containerWidthPx = LocalWindowInfo.current.containerSize.width.toFloat().coerceAtLeast(320f)
    val drawerWidthDp = with(density) { (containerWidthPx * 0.84f).toDp() }.coerceIn(280.dp, 380.dp)
    val drawerWidthPx = with(density) { drawerWidthDp.toPx() }
    LaunchedEffect(drawerWidthPx) { drawerState.drawerWidthPx = drawerWidthPx }

    if (!drawerState.isVisible) return

    BackHandler(enabled = drawerState.progress.value > 0.05f || drawerState.isOpen) {
        drawerState.close()
    }

    val hasTicking = snapshot.runningDelegations.isNotEmpty() || snapshot.otherRunningDelegations.isNotEmpty()
    val nowMs by rememberSharedSecondClockMs(active = hasTicking)

    val p = drawerState.progress.value.coerceIn(0f, 1f)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .chatRightDrawerCloseGesture(drawerState),
    ) {
        // 半透明遮罩：点击即关闭侧边栏
        Box(
            modifier = Modifier
                .fillMaxSize()
                .testTag("chat-agents-drawer-scrim")
                .background(Color.Black.copy(alpha = 0.42f * p))
                .clickable(interactionSource = null, indication = null, role = Role.Button) { drawerState.close() },
        )

        // 右侧滑入抽屉面板
        Surface(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .width(drawerWidthDp)
                .fillMaxHeight()
                .offset { IntOffset(((1f - p) * drawerWidthPx).roundToInt(), 0) }
                .testTag("chat-agents-drawer"),
            color = G.surface,
            shadowElevation = 0.dp,
            tonalElevation = 0.dp,
            border = BorderStroke(D.borderWidth, G.borderStrong.copy(alpha = if (G.dark) 0.72f else 0.58f)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding(),
            ) {
                // 顶栏
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 6.dp, top = 10.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(GaliaisIcons.Bot, contentDescription = null, tint = G.accent, modifier = Modifier.size(18.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text("委派与子代理", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = G.ink)
                        Text(
                            if (snapshot.totalActiveCount > 0) "${snapshot.totalActiveCount} 个运行中"
                            else "无运行中子代理",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (snapshot.awaitingApprovalCount > 0) G.warning else G.inkMuted,
                        )
                    }
                    CompactActionButton(text = "配置", onClick = {
                        drawerState.close()
                        onOpenDelegationConfig()
                    })
                    IconButton(onClick = { drawerState.close() }) {
                        Icon(GaliaisIcons.Close, contentDescription = "关闭侧边栏", tint = G.inkMuted, modifier = Modifier.size(18.dp))
                    }
                }
                Hairline()

                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // 子会话返回父会话快捷卡
                    snapshot.parentKey?.let { parent ->
                        item(key = "return-parent") {
                            val parentState = allConversations[parent]
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(D.shape(11.dp))
                                    .clickable(role = Role.Button) {
                                        drawerState.close()
                                        onOpenConversation(parent)
                                    },
                                shape = D.shape(11.dp),
                                color = G.accentContainer.copy(alpha = if (G.dark) 0.35f else 0.7f),
                                border = BorderStroke(D.borderWidth, G.accent.copy(alpha = 0.35f)),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(GaliaisIcons.ArrowBack, contentDescription = null, tint = G.accent, modifier = Modifier.size(15.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text("返回父会话", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = G.accent)
                                        Text(
                                            parentState?.summary?.title ?: parent.engine.label,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = G.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    TagPill(parent.engine.label, fg = G.accent, bg = G.surface)
                                }
                            }
                        }
                    }

                    if (!delegationEnabled) {
                        item(key = "delegation-disabled", contentType = "notice") {
                            Text("跨 Agent 委派当前未开启，可在设置中启用。", style = MaterialTheme.typography.bodySmall, color = G.warning)
                        }
                    }

                    // 1. 待审批委派请求
                    if (snapshot.pendingDelegations.isNotEmpty()) {
                        item(key = "sec-pending", contentType = "section") { SectionLabel("等待审批 · ${snapshot.pendingDelegations.size}") }
                        items(snapshot.pendingDelegations, key = { "pend-${it.engine.id}-${it.requestId}" }, contentType = { "pending-delegation" }) { req ->
                            PendingDelegationDrawerCard(
                                request = req,
                                onConfigure = {
                                    drawerState.close()
                                    onConfigurePendingDelegation(req)
                                },
                            )
                        }
                    }

                    // 2. 本会话运行中委派与子 Agent
                    val runningCount = snapshot.runningDelegations.size + snapshot.runningOrphanChildren.size + snapshot.runningNativeSubagents.size
                    if (runningCount > 0) {
                        item(key = "sec-running", contentType = "section") { SectionLabel("本会话运行中 · $runningCount") }
                    }
                    items(snapshot.runningDelegations, key = { "run-${it.itemId}" }, contentType = { "running-delegation" }) { run ->
                        RunningDelegationDrawerCard(
                            run = run,
                            nowMs = nowMs,
                            isCurrent = run.child == snapshot.currentKey,
                            onOpenChild = { child ->
                                drawerState.close()
                                onOpenConversation(child)
                            },
                            onCancel = { onCancelDelegation(run.parent, run.itemId) },
                        )
                    }
                    items(snapshot.runningOrphanChildren, key = { "orphan-${it.summary.key.route}" }, contentType = { "child-row" }) { child ->
                        ChildSessionDrawerRow(
                            child = child,
                            isCurrent = child.summary.key == snapshot.currentKey,
                            onOpen = {
                                drawerState.close()
                                onOpenConversation(child.summary.key)
                            },
                        )
                    }
                    items(snapshot.runningNativeSubagents, key = { "nat-run-${it.id}" }, contentType = { "native-subagent" }) { entry ->
                        NativeSubagentDrawerCard(
                            entry = entry,
                            canOpenClaudeInspector = snapshot.rootKey.engine.isClaudeFamily || snapshot.rootKey.engine.isAntigravityFamily || snapshot.rootKey.engine.isCodexFamily,
                            onInspectClaude = { aid ->
                                drawerState.close()
                                onOpenClaudeSubagents(aid)
                            },
                        )
                    }

                    // 3. 其他会话中正在运行的委派 Agent
                    if (snapshot.otherRunningDelegations.isNotEmpty()) {
                        item(key = "sec-other-running", contentType = "section") { SectionLabel("其他会话运行中 · ${snapshot.otherRunningDelegations.size}") }
                        items(snapshot.otherRunningDelegations, key = { "other-${it.itemId}" }, contentType = { "running-delegation" }) { run ->
                            RunningDelegationDrawerCard(
                                run = run,
                                nowMs = nowMs,
                                isCurrent = run.child == snapshot.currentKey,
                                parentTitle = allConversations[run.parent]?.summary?.title ?: run.parent.engine.label,
                                onOpenChild = { child ->
                                    drawerState.close()
                                    onOpenConversation(child)
                                },
                                onCancel = { onCancelDelegation(run.parent, run.itemId) },
                            )
                        }
                    }

                    // 4. 空状态
                    if (snapshot.totalActiveCount == 0 && snapshot.historyCount == 0) {
                        item(key = "empty-agents", contentType = "empty") {
                            EmptyStateView(
                                icon = GaliaisIcons.Sparkles,
                                title = "暂无运行中的委派或子代理",
                                description = "任务委派或启动子代理后将在此实时显示进度。\n默认路由：$routeSummary",
                                actionLabel = "配置子代理路由",
                                onAction = {
                                    drawerState.close()
                                    onOpenDelegationConfig()
                                },
                            )
                        }
                    }

                    // 5. 本会话历史子会话与已完成原生子代理
                    if (snapshot.historyCount > 0) {
                        item(key = "sec-history", contentType = "section") { SectionLabel("已结束 · ${snapshot.historyCount}") }
                        items(snapshot.finishedChildren, key = { "hist-child-${it.summary.key.route}" }, contentType = { "child-row" }) { child ->
                            ChildSessionDrawerRow(
                                child = child,
                                isCurrent = child.summary.key == snapshot.currentKey,
                                onOpen = {
                                    drawerState.close()
                                    onOpenConversation(child.summary.key)
                                },
                            )
                        }
                        items(snapshot.finishedNativeSubagents, key = { "hist-nat-${it.id}" }, contentType = { "native-subagent" }) { entry ->
                            NativeSubagentDrawerCard(
                                entry = entry,
                                canOpenClaudeInspector = snapshot.rootKey.engine.isClaudeFamily || snapshot.rootKey.engine.isAntigravityFamily || snapshot.rootKey.engine.isCodexFamily,
                                onInspectClaude = { aid ->
                                    drawerState.close()
                                    onOpenClaudeSubagents(aid)
                                },
                            )
                        }
                    }

                    if (snapshot.rootKey.engine.isClaudeFamily || snapshot.rootKey.engine.isAntigravityFamily || snapshot.rootKey.engine.isCodexFamily) {
                        item(key = "claude-native-btn", contentType = "footer-action") {
                            SecondaryPillButton(
                                text = "查看原生子代理记录",
                                onClick = {
                                    drawerState.close()
                                    onOpenClaudeSubagents(null)
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}
