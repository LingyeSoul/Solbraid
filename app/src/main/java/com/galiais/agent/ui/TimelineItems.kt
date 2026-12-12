package com.galiais.agent.ui

import android.content.ClipData
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.galiais.agent.engine.ArtifactKind
import com.galiais.agent.engine.ChatArtifact
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.HostPluginUiSlot
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.PlanStep
import com.galiais.agent.engine.PlanStepDisplayState
import com.galiais.agent.engine.displayState
import com.galiais.agent.engine.normalizePlanStepStatus
import com.galiais.agent.engine.primaryRunningStepIndex
import com.galiais.agent.engine.shouldShowPlanHeaderSpinner
import com.galiais.agent.engine.SubagentInspectTarget
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.computeStats
import com.galiais.agent.engine.extractArtifactsFromItems
import com.galiais.agent.engine.formatDelegationDuration
import com.galiais.agent.engine.stripSoftErrorPrefix
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.json.JSONObject

private val ITEM_WS_RE = Regex("\\s+")

val LocalPluginMessageFooter = compositionLocalOf<Pair<List<HostPluginUiSlot>, (HostPluginUiSlot, TimelineItem.AgentMessage) -> Unit>?> { null }

@Composable
fun TimelineItemView(
    item: TimelineItem,
    onOpenConversation: (ConversationKey) -> Unit,
    onCancelDelegation: (String) -> Unit = {},
    onQuote: ((String) -> Unit)? = null,
    onEditResend: (() -> Unit)? = null,
    onRegenerate: (() -> Unit)? = null,
    onRevert: ((String) -> Unit)? = null,
    onForkAt: (() -> Unit)? = null,
    isEditing: Boolean = false,
    expandThinking: Boolean = false,
    onOpenArtifact: ((ChatArtifact) -> Unit)? = null,
    onInspectSubagent: ((SubagentInspectTarget?) -> Unit)? = null,
    onApprovePlan: ((TimelineItem.Plan) -> Unit)? = null,
    onRevisePlan: ((TimelineItem.Plan, String) -> Unit)? = null,
) {
    when (item) {
        is TimelineItem.UserMessage -> UserMessageBubble(item, onQuote, onEditResend, onRegenerate, onRevert, onForkAt, isEditing)
        is TimelineItem.AgentMessage -> AgentMessageView(item, onQuote, onOpenArtifact = onOpenArtifact)
        is TimelineItem.Reasoning -> ThinkingBlock(item, initiallyOpen = expandThinking)
        is TimelineItem.Plan -> PlanArtifactCard(
            item = item,
            onOpenArtifact = onOpenArtifact,
            onApprovePlan = onApprovePlan?.let { cb -> { cb(item) } },
            onRevisePlan = onRevisePlan?.let { cb -> { fb -> cb(item, fb) } },
        )
        is TimelineItem.CommandRun -> CommandCard(item)
        is TimelineItem.FileEdit -> FileEditCard(item)
        is TimelineItem.ToolCall -> SmartToolCallCard(item, onOpenArtifact = onOpenArtifact, onInspectSubagent = onInspectSubagent)
        is TimelineItem.Delegation -> DelegationCard(item, onOpenConversation, onCancelDelegation)
        is TimelineItem.InteractionReceipt -> InteractionReceiptCard(item)
        is TimelineItem.Notice -> TimelineNoticeCard(item)
    }
}

@Composable
private fun TimelineNoticeCard(item: TimelineItem.Notice) {
    val displayText = remember(item.text, item.error) {
        if (item.error) stripSoftErrorPrefix(item.text).ifBlank { item.text } else item.text
    }
    if (item.error) {
        val clipboard = LocalClipboard.current
        val haptics = rememberSolbraidHaptics()
        val scope = rememberCoroutineScope()
        var copied by remember(item.id, displayText) { mutableStateOf(false) }
        LaunchedEffect(copied) { if (copied) { delay(1400); copied = false } }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = D.shape(12.dp),
            color = G.dangerTint,
            border = BorderStroke(D.borderWidth, G.danger.copy(alpha = 0.35f)),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    GaliaisIcons.AlertTriangle,
                    contentDescription = null,
                    tint = G.danger,
                    modifier = Modifier.padding(top = 1.5.dp).size(15.dp),
                )
                SelectionContainer(modifier = Modifier.weight(1f)) {
                    Text(
                        displayText,
                        style = MaterialTheme.typography.bodySmall,
                        color = G.danger,
                    )
                }
                if (displayText.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .clip(D.shape(7.dp))
                            .semantics { contentDescription = if (copied) "已复制错误信息" else "复制错误信息" }
                            .clickable(role = Role.Button) {
                                haptics.confirm()
                                scope.launch {
                                    clipboard.setClipEntry(ClipData.newPlainText("error", displayText).toClipEntry())
                                    copied = true
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (copied) GaliaisIcons.Check else GaliaisIcons.Copy,
                            contentDescription = null,
                            tint = if (copied) G.success else G.danger.copy(alpha = 0.72f),
                            modifier = Modifier.size(13.5.dp),
                        )
                    }
                }
            }
        }
    } else {
        Surface(
            Modifier,
            shape = D.shape(10.dp),
            color = G.surfaceSubtle,
            border = BorderStroke(D.borderWidth, G.border),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    GaliaisIcons.Info,
                    contentDescription = null,
                    tint = G.inkMuted,
                    modifier = Modifier.padding(top = 1.5.dp).size(15.dp),
                )
                SelectionContainer(modifier = Modifier.weight(1f, fill = false)) {
                    Text(
                        displayText,
                        style = MaterialTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                }
            }
        }
    }
}

@Composable
internal fun UserMessageBubble(
    item: TimelineItem.UserMessage,
    onQuote: ((String) -> Unit)?,
    onEditResend: (() -> Unit)? = null,
    onRegenerate: (() -> Unit)? = null,
    onRevert: ((String) -> Unit)? = null,
    onForkAt: (() -> Unit)? = null,
    isEditing: Boolean = false,
) {
    val clipboard = LocalClipboard.current
    val haptics = rememberSolbraidHaptics()
    val scope = rememberCoroutineScope()
    var showActions by remember(item.id) { mutableStateOf(false) }
    var copied by remember(item.id) { mutableStateOf(false) }
    val copyMessage: () -> Unit = {
        haptics.confirm()
        scope.launch {
            clipboard.setClipEntry(ClipData.newPlainText("user", item.text).toClipEntry())
            copied = true
        }
    }
    LaunchedEffect(copied) { if (copied) { delay(1400); copied = false } }

    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        if (isEditing) {
            Row(
                modifier = Modifier.padding(end = 6.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(GaliaisIcons.Edit, contentDescription = null, tint = G.accent, modifier = Modifier.size(11.dp))
                Text("正在编辑此消息", style = MaterialTheme.typography.labelSmall, color = G.accent, fontWeight = FontWeight.SemiBold)
            }
        }
        val big = D.radius(18.dp)
        val bubbleBorder = when {
            isEditing -> BorderStroke(D.borderFocused, G.accent)
            G.userBubbleBorder == Color.Transparent -> null
            else -> BorderStroke(D.borderWidth, G.userBubbleBorder)
        }
        Surface(
            modifier = Modifier
                .widthIn(max = 316.dp)
                .semantics(mergeDescendants = true) {
                    customActions = buildList {
                        add(CustomAccessibilityAction(if (showActions) "收起消息操作" else "展开消息操作") {
                            showActions = !showActions
                            true
                        })
                        if (item.text.isNotBlank()) add(CustomAccessibilityAction("复制消息") {
                            copyMessage()
                            true
                        })
                        if (onEditResend != null) add(CustomAccessibilityAction("编辑重发") {
                            showActions = false
                            onEditResend()
                            true
                        })
                        if (onRegenerate != null) add(CustomAccessibilityAction("重新生成回复") {
                            showActions = false
                            onRegenerate()
                            true
                        })
                    }
                }
                .pointerInput(Unit) {
                    val slop = viewConfiguration.touchSlop
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
                        val startPos = down.position
                        val startTime = System.currentTimeMillis()
                        var moved = down.isConsumed
                        while (true) {
                            val ev = awaitPointerEvent(pass = PointerEventPass.Main)
                            val change = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (change.isConsumed || (change.position - startPos).getDistance() > slop) moved = true
                            if (!change.pressed) {
                                if (!moved && System.currentTimeMillis() - startTime < 350L) {
                                    showActions = !showActions
                                }
                                break
                            }
                        }
                    }
                },
            shape = RoundedCornerShape(big, big, D.radius(5.dp), big),
            color = G.userBubble,
            border = bubbleBorder,
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (item.images.isNotEmpty() || item.imageCount > 0) {
                    MessageImages(item.images, item.imageCount, onLongClick = { showActions = !showActions })
                }
                if (item.text.isNotEmpty()) {
                    val sessionRefs = remember(item.text) { ConversationKey.extractSessionLinks(item.text) }
                    val displayText = remember(item.text, sessionRefs) {
                        if (sessionRefs.isEmpty()) item.text else ConversationKey.stripSessionLinksForDisplay(item.text)
                    }
                    if (displayText.isNotEmpty()) {
                        val prefs = RPrefs
                        val shouldRender = remember(displayText, prefs.shouldRenderUserMessages, prefs.renderMathFormulas) {
                            prefs.shouldRenderUserMessages && hasRichRenderableContent(displayText, prefs.renderMathFormulas)
                        }
                        if (shouldRender) {
                            Markdown(
                                text = displayText,
                                compact = false,
                                sourceItemId = item.id,
                                overrideTextColor = G.onUserBubble,
                            )
                        } else {
                            SelectionContainer {
                                Text(displayText, style = MaterialTheme.typography.bodyLarge, color = G.onUserBubble)
                            }
                        }
                    }
                    if (sessionRefs.isNotEmpty()) {
                        val openSession = LocalSessionLinkHandler.current
                        val resolveTitle = LocalSessionTitleResolver.current
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            sessionRefs.forEach { ref ->
                                val chipLabel = remember(ref, resolveTitle) { ref.sessionBadgeLabel(resolveTitle?.invoke(ref)) }
                                Surface(
                                    modifier = Modifier
                                        .clip(D.shape(8.dp))
                                        .clickable(enabled = openSession != null, role = Role.Button) {
                                            openSession?.invoke(ref)
                                        },
                                    shape = D.shape(8.dp),
                                    color = G.onUserBubble.copy(alpha = if (G.dark) 0.14f else 0.10f),
                                    border = BorderStroke(0.6.dp, G.onUserBubble.copy(alpha = 0.22f)),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    ) {
                                        AgentAppIcon(engine = ref.engine, size = 13.dp)
                                        Text(
                                            text = chipLabel,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Medium,
                                            color = G.onUserBubble,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = "↗",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = G.onUserBubble.copy(alpha = 0.72f),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        AnimatedExpandable(expanded = showActions) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth().padding(end = 4.dp, top = 6.dp),
            ) {
                if (onEditResend != null) {
                    Row(
                        modifier = Modifier
                            .clip(D.shape(7.dp))
                            .background(G.accentContainer.copy(alpha = 0.65f))
                            .clickable {
                                haptics.clockTick()
                                showActions = false
                                onEditResend()
                            }
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.5.dp),
                    ) {
                        Icon(GaliaisIcons.Edit, contentDescription = null, tint = G.accent, modifier = Modifier.size(12.5.dp))
                        Text("编辑重发", style = MaterialTheme.typography.labelSmall, color = G.accent, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
                    }
                }
                if (onRegenerate != null) {
                    Row(
                        modifier = Modifier
                            .clip(D.shape(7.dp))
                            .background(G.surfaceSubtle)
                            .clickable {
                                haptics.clockTick()
                                showActions = false
                                onRegenerate()
                            }
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.5.dp),
                    ) {
                        Icon(GaliaisIcons.Refresh, contentDescription = null, tint = G.ink, modifier = Modifier.size(12.5.dp))
                        Text("重试", style = MaterialTheme.typography.labelSmall, color = G.ink, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false)
                    }
                }
                if (item.text.isNotBlank()) {
                    Row(
                        modifier = Modifier.clip(D.shape(7.dp)).clickable(role = Role.Button, onClick = copyMessage)
                            .padding(horizontal = 7.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.5.dp),
                    ) {
                        Icon(if (copied) GaliaisIcons.Check else GaliaisIcons.Copy, contentDescription = null, tint = if (copied) G.success else G.inkSubtle, modifier = Modifier.size(12.5.dp))
                        Text(if (copied) "已复制" else "复制", style = MaterialTheme.typography.labelSmall, color = if (copied) G.success else G.inkSubtle, maxLines = 1, softWrap = false)
                    }
                }
                if (onQuote != null && item.text.isNotBlank()) {
                    Row(
                        modifier = Modifier.clip(D.shape(7.dp)).clickable {
                            haptics.clockTick()
                            val snippet = item.text.lineSequence().firstOrNull { it.isNotBlank() }?.take(120) ?: item.text.take(120)
                            onQuote("> $snippet\n\n")
                            showActions = false
                        }.padding(horizontal = 7.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.5.dp),
                    ) {
                        Icon(GaliaisIcons.Quote, contentDescription = null, tint = G.inkSubtle, modifier = Modifier.size(12.5.dp))
                        Text("引用", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle)
                    }
                }
                if (onForkAt != null) {
                    Row(
                        modifier = Modifier.clip(D.shape(6.dp)).clickable {
                            showActions = false
                            onForkAt()
                        }.padding(horizontal = 5.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(GaliaisIcons.GitBranch, contentDescription = null, tint = G.accent, modifier = Modifier.size(12.dp))
                        Text("从此轮分支", style = MaterialTheme.typography.labelSmall, color = G.accent)
                    }
                }
                if (onRevert != null) {
                    Row(
                        modifier = Modifier.clip(D.shape(6.dp)).clickable {
                            showActions = false
                            onRevert(item.turnId ?: item.id)
                        }.padding(horizontal = 5.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(GaliaisIcons.Undo, contentDescription = null, tint = G.warning, modifier = Modifier.size(12.dp))
                        Text("回退到此轮前", style = MaterialTheme.typography.labelSmall, color = G.warning)
                    }
                }
            }
        }
    }
}

@Composable
private fun SmartToolCallCard(
    item: TimelineItem.ToolCall,
    onOpenArtifact: ((ChatArtifact) -> Unit)? = null,
    onInspectSubagent: ((SubagentInspectTarget?) -> Unit)? = null,
) {
    val parsed = remember(item.name, item.input, item.kind) { describeToolCall(item.name, item.input, item.kind) }
    val widgetArtifact = remember(item.id, item.name, item.input) { extractArtifactsFromItems(listOf(item)).firstOrNull() }
    if (widgetArtifact != null && item.status != ItemStatus.RUNNING) {
        InlineVisualArtifactCard(artifact = widgetArtifact, onOpenStudio = onOpenArtifact)
        return
    }
    var open by rememberSaveable(item.id) { mutableStateOf(false) }
    Surface(
        Modifier,
        shape = D.shape(12.dp),
        color = G.surface,
        border = BorderStroke(1.dp, G.border),
    ) {
        Column {
            Row(
                Modifier.clickable(interactionSource = null, indication = null, role = Role.Button) { open = !open }.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (item.status == ItemStatus.RUNNING) {
                    PulsingDot(G.warning, size = 7.dp)
                }
                Icon(
                    parsed.icon(),
                    contentDescription = null,
                    tint = if (item.status == ItemStatus.FAILED) G.danger else parsed.fg(),
                    modifier = Modifier.size(15.dp),
                )
                TagPill(parsed.badge, fg = parsed.fg(), bg = parsed.bg())
                Text(
                    parsed.summary,
                    fontFamily = Mono,
                    fontSize = 12.sp,
                    color = G.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                AnimatedChevron(expanded = open)
                if (widgetArtifact != null && onOpenArtifact != null) {
                    CompactActionButton(text = "预览组件", tonal = true, onClick = { onOpenArtifact(widgetArtifact) })
                }
                if (parsed.kind == ToolCallKind.SUBAGENT && isInspectableSubagentToolCall(item) && onInspectSubagent != null) {
                    val target = remember(item.id, item.name, item.input, item.result, item.status) {
                        extractSubagentInspectTarget(item)
                    }
                    TagPill("查看子代理", fg = G.claude, bg = G.claudeTint, onClick = { onInspectSubagent(target) })
                }
                if (item.status == ItemStatus.FAILED || item.status == ItemStatus.DECLINED) {
                    StatusMark(item.status)
                }
            }
            val recallPreview = remember(item.name, item.input, item.result, item.status) {
                if (parsed.kind == ToolCallKind.SUBAGENT && (item.status == ItemStatus.COMPLETED || item.status == ItemStatus.FAILED)) {
                    extractSubagentRecallPreview(item)
                } else null
            }
            if (!open && recallPreview != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 10.dp)
                        .clip(D.shape(8.dp))
                        .background(G.surfaceSubtle)
                        .clickable(interactionSource = null, indication = null, role = Role.Button) { open = true }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Text(
                        "↩ 召回",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (item.status == ItemStatus.FAILED) G.danger else G.claude,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        recallPreview,
                        style = MaterialTheme.typography.bodySmall,
                        color = G.ink,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            AnimatedExpandable(expanded = open) {
                Hairline()
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(item.name, fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted)
                    ToolCallDetails(item)
                }
            }
        }
    }
}

internal fun buildTruncationNotice(fullText: String, previewLimit: Int): String? =
    if (fullText.length <= previewLimit) null
    else "已截断 · 仅预览前 $previewLimit / ${fullText.length} 字符（共 ${fullText.count { it == '\n' } + 1} 行）"

@Composable
internal fun ToolCallDetails(item: TimelineItem.ToolCall) {
    val input = item.input.takeUnless { it.isBlank() || it.trim() in setOf("{}", "null") }
    val output = item.result?.takeIf { it.isNotBlank() }
    val script = remember(item.name, item.input, item.kind) { orchestrationScript(item.name, item.input, item.kind) }
    val childCalls = remember(item.result) { orchestrationChildCalls(item.result) }
    var viewingInput by rememberSaveable(item.id) { mutableStateOf<Boolean?>(null) }
    var inputTreeMode by rememberSaveable(item.id) { mutableStateOf(false) }
    var outputTreeMode by rememberSaveable(item.id) { mutableStateOf(false) }
    val inputIsJson = remember(input) {
        val t = input?.trim().orEmpty()
        (t.startsWith("{") && t.endsWith("}")) || (t.startsWith("[") && t.endsWith("]"))
    }
    val outputIsJson = remember(output) {
        val t = output?.trim().orEmpty()
        (t.startsWith("{") && t.endsWith("}")) || (t.startsWith("[") && t.endsWith("]"))
    }
    val grepHits = remember(item.name, output) { if (output != null) parseGrepHits(item.name, output) else emptyList() }
    val webCitations = remember(item.name, output) { if (output != null) parseWebCitations(item.name, output) else emptyList() }
    val dirEntries = remember(item.name, output) { if (output != null) parseDirectoryTree(item.name, output) else emptyList() }
    val testReport = remember(item.name, output) { if (output != null) parseTestBuildReport(item.name, output, null) else null }
    val inputNotice by rememberRetainedBackgroundValue<String?>(null, item.id, input) {
        input?.let { buildTruncationNotice(it, 12_000) }
    }
    val scriptNotice by rememberRetainedBackgroundValue<String?>(null, item.id, script?.code) {
        script?.code?.let { buildTruncationNotice(it, 12_000) }
    }
    val outputNotice by rememberRetainedBackgroundValue<String?>(null, item.id, output) {
        output?.let { buildTruncationNotice(it, 24_000) }
    }
    Column(Modifier.fillMaxWidth().testTag("tool-details-${item.id}"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (testReport != null) TestBuildReportCard(testReport)
        if (webCitations.isNotEmpty()) WebCitationVisualCard(webCitations)
        if (grepHits.isNotEmpty()) GrepHitsVisualCard(grepHits)
        if (dirEntries.isNotEmpty() && grepHits.isEmpty()) DirectoryTreeVisualCard(dirEntries)
        if (script != null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("编排脚本", style = MaterialTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.weight(1f))
                TagPill(script.language, fg = G.accent, bg = G.accentContainer)
            }
            Box(Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState()).testTag("tool-input-${item.id}")) {
                CodeBlock(
                    script.code.take(12_000), script.language,
                    copyText = script.code,
                    truncationNotice = scriptNotice,
                    onViewFull = { viewingInput = true },
                )
            }
            if (childCalls.isNotEmpty()) {
                Text("子工具调用（${childCalls.size}）", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                childCalls.forEach { child ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TagPill(
                            child.status.ifBlank { "completed" },
                            fg = when (child.status.lowercase()) {
                                "failed", "error" -> G.danger
                                "running", "pending", "in_progress" -> G.warning
                                else -> G.success
                            },
                            bg = when (child.status.lowercase()) {
                                "failed", "error" -> G.dangerTint
                                "running", "pending", "in_progress" -> G.warningTint
                                else -> G.successTint
                            },
                        )
                        Text(child.name, fontFamily = Mono, fontSize = 11.sp, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    }
                }
            }
        } else if (input != null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("参数", style = MaterialTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.weight(1f))
                if (inputIsJson) {
                    CompactActionButton(if (inputTreeMode) "源码" else "树形", onClick = { inputTreeMode = !inputTreeMode })
                }
            }
            if (inputTreeMode && inputIsJson) {
                InlineJsonTreeCard(input)
            } else {
                Box(Modifier.fillMaxWidth().heightIn(max = 170.dp).verticalScroll(rememberScrollState()).testTag("tool-input-${item.id}")) {
                    CodeBlock(
                        input.take(12_000), "json",
                        copyText = input,
                        truncationNotice = inputNotice,
                        onViewFull = { viewingInput = true },
                    )
                }
            }
        }
        if (output != null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("结果", style = MaterialTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.weight(1f))
                if (outputIsJson) {
                    CompactActionButton(if (outputTreeMode) "源码" else "树形", onClick = { outputTreeMode = !outputTreeMode })
                }
            }
            if (outputTreeMode && outputIsJson) {
                InlineJsonTreeCard(output)
            } else {
                Box(Modifier.fillMaxWidth().heightIn(max = 200.dp).verticalScroll(rememberScrollState()).testTag("tool-output-${item.id}")) {
                    CodeBlock(
                        output.take(24_000), "txt",
                        copyText = output,
                        truncationNotice = outputNotice,
                        onViewFull = { viewingInput = false },
                    )
                }
            }
        }
        if (input == null && output == null) {
            Text(if (item.status == ItemStatus.RUNNING) "等待工具返回详情…" else "该记录未包含工具参数或结果。",
                style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
        }
    }
    val fullText = when (viewingInput) {
        true -> script?.code ?: input
        false -> output
        null -> null
    }
    if (fullText != null) {
        ToolFullTextViewerDialog(
            title = if (viewingInput == true) "完整参数" else "完整结果",
            text = fullText,
            onDismiss = { viewingInput = null },
        )
    }
}

@Composable
internal fun ToolFullTextViewerDialog(title: String, text: String, onDismiss: () -> Unit) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember(text) { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1500); copied = false } }
    val lineCount by rememberRetainedBackgroundValue<Int?>(null, title, text) { text.count { it == '\n' } + 1 }
    val content = remember(text) { AnnotatedString(text) }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        SyncFullscreenDialogWindow(G.canvas)
        Surface(modifier = Modifier.fillMaxSize(), color = G.canvas) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                        Text("${text.length} 字符" + (lineCount?.let { " · $it 行" } ?: ""),
                            style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                    }
                    SecondaryPillButton(if (copied) "已复制" else "复制全文", onClick = {
                        scope.launch {
                            clipboard.setClipEntry(ClipData.newPlainText(title, text).toClipEntry())
                            copied = true
                        }
                    })
                    SecondaryPillButton("关闭", onClick = onDismiss)
                }
                Hairline()
                SelectionContainer(Modifier.weight(1f).fillMaxWidth().background(G.codeBg)) {
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        LazyCodeContent(
                            text = content,
                            modifier = Modifier.fillMaxSize(),
                            baseSize = 12.5f,
                            padding = 12.dp,
                            softWrap = false,
                            maxHeight = maxHeight,
                            initiallyExpanded = true,
                        )
                    }
                }
            }
        }
    }
}

internal enum class ToolCallKind {
    READ_FILE,
    LIST_DIR,
    EDIT_FILE,
    DELETE_FILE,
    SEARCH_CODE,
    FIND_FILES,
    WEB_SEARCH,
    WEB_FETCH,
    BROWSER,
    TERMINAL,
    SUBAGENT,
    SKILL,
    PLAN_TODO,
    IMAGE,
    MOBILE,
    MCP,
    ORCHESTRATION,
    GENERIC,
}

internal data class ToolCallMeta(
    val badge: String,
    val summary: String,
    val accent: String,
    val kind: ToolCallKind = ToolCallKind.GENERIC,
) {
    fun icon(): ImageVector = toolKindIcon(kind)

    @Composable fun fg(): Color = when (accent) {
        "codex" -> G.codex
        "claude" -> G.claude
        "warning" -> G.warning
        else -> G.accent
    }
    @Composable fun bg(): Color = when (accent) {
        "codex" -> G.codexTint
        "claude" -> G.claudeTint
        "warning" -> G.warningTint
        else -> G.accentContainer
    }
}

internal fun toolKindIcon(kind: ToolCallKind): ImageVector = when (kind) {
    ToolCallKind.READ_FILE -> GaliaisIcons.FileLines
    ToolCallKind.LIST_DIR -> GaliaisIcons.Folder
    ToolCallKind.EDIT_FILE -> GaliaisIcons.FilePen
    ToolCallKind.DELETE_FILE -> GaliaisIcons.FileMinus
    ToolCallKind.SEARCH_CODE -> GaliaisIcons.Search
    ToolCallKind.FIND_FILES -> GaliaisIcons.FolderSearch
    ToolCallKind.WEB_SEARCH, ToolCallKind.WEB_FETCH, ToolCallKind.BROWSER -> GaliaisIcons.Globe
    ToolCallKind.TERMINAL -> GaliaisIcons.Terminal
    ToolCallKind.SUBAGENT -> GaliaisIcons.Bot
    ToolCallKind.SKILL -> GaliaisIcons.BookOpen
    ToolCallKind.PLAN_TODO -> GaliaisIcons.ListCheck
    ToolCallKind.IMAGE -> GaliaisIcons.Image
    ToolCallKind.MOBILE -> GaliaisIcons.Smartphone
    ToolCallKind.MCP -> GaliaisIcons.Plug
    ToolCallKind.ORCHESTRATION -> GaliaisIcons.Code
    ToolCallKind.GENERIC -> GaliaisIcons.Wrench
}

internal fun fileDiffIcon(kind: String): ImageVector = when (kind.lowercase()) {
    "add", "create" -> GaliaisIcons.FilePlus
    "delete", "remove" -> GaliaisIcons.FileMinus
    else -> GaliaisIcons.FilePen
}

internal fun classifyCommandRun(item: TimelineItem.CommandRun): ToolCallKind {
    val action = item.actionSummary?.trim().orEmpty()
    if (action.startsWith("读取")) return ToolCallKind.READ_FILE
    if (action.startsWith("列出目录")) return ToolCallKind.LIST_DIR
    if (action.startsWith("搜索")) return ToolCallKind.SEARCH_CODE

    val cmd = item.command.trim()
    val hasCompound = cmd.contains("&&") || cmd.contains("||") || cmd.contains(';') || cmd.contains('>')
    if (!hasCompound && cmd.isNotEmpty()) {
        val stripped = cmd.removePrefix("bash -lc ").removePrefix("sh -c ").trim('\'', '"').trim()
        val first = stripped.substringBefore(' ').substringAfterLast('/')
        when (first) {
            "cat", "head", "tail", "nl", "bat" -> return ToolCallKind.READ_FILE
            "sed" -> if (stripped.contains(" -n") || stripped.startsWith("sed -n")) return ToolCallKind.READ_FILE
            "ls", "tree", "dir" -> return ToolCallKind.LIST_DIR
            "rg", "grep", "egrep", "fgrep", "ag" -> return ToolCallKind.SEARCH_CODE
            "find", "fd" -> return ToolCallKind.FIND_FILES
        }
    }
    return ToolCallKind.TERMINAL
}

internal fun commandRunIcon(item: TimelineItem.CommandRun): ImageVector {
    val kind = classifyCommandRun(item)
    if (kind != ToolCallKind.TERMINAL) return toolKindIcon(kind)
    val stripped = item.command.trim().removePrefix("bash -lc ").removePrefix("sh -c ").trim('\'', '"').trim()
    val first = stripped.substringBefore(' ').substringAfterLast('/')
    return if (first == "git") GaliaisIcons.GitBranch else GaliaisIcons.Terminal
}

private val TOOL_RUN_PREFIX_RE = Regex("^(?:run|call|tool)\\s+", RegexOption.IGNORE_CASE)
private val TOOL_ACTION_PREFIX_RE = Regex("^(?:file|read|view|edit|write|delete|remove|search|find|list|fetch|open)\\s+", RegexOption.IGNORE_CASE)

private fun formatMcpToolLabel(cleanName: String): String {
    val body = when {
        cleanName.startsWith("mcp__", ignoreCase = true) -> cleanName.substring(5)
        cleanName.startsWith("mcp_", ignoreCase = true) -> cleanName.substring(4)
        cleanName.startsWith("mcp/", ignoreCase = true) -> cleanName.substring(4)
        else -> cleanName
    }
    return body
        .replace("__", " · ")
        .replace("/", " · ")
        .replace("solbraid_plugin_ctl_solbraid_", "solbraid · ")
        .replace("solbraid_plugin_ctl_", "solbraid · ")
        .ifBlank { cleanName }
}

internal fun describeToolCall(rawName: String, input: String, kindHint: String? = null): ToolCallMeta {
    val name = rawName.trim()
    val cleanName = name.replace(TOOL_RUN_PREFIX_RE, "").trim().ifBlank { name }
    val lower = cleanName.lowercase()
    val kindLower = kindHint?.trim()?.lowercase().orEmpty()
    val obj = runCatching { JSONObject(input) }.getOrNull()
    fun str(vararg keys: String): String? = keys.firstNotNullOfOrNull { k ->
        obj?.optString(k)?.takeIf { it.isNotBlank() }
    }
    val plainFallback = input.trim().takeIf { it.isNotEmpty() && !it.startsWith("{") && !it.startsWith("[") }?.lineSequence()?.firstOrNull()?.take(80)
    orchestrationScript(cleanName, input, kindHint)?.let { script ->
        return ToolCallMeta("工具编排", script.summary, "accent", ToolCallKind.ORCHESTRATION)
    }
    val strippedSubject = cleanName.replace(TOOL_ACTION_PREFIX_RE, "").trim().ifBlank { cleanName }
    fun pathSummary(): String {
        val fromInput = str("file_path", "path", "Path", "TargetFile", "file", "target_file", "notebook_path")
        if (fromInput != null) return fromInput.substringAfterLast('/')
        if (strippedSubject != cleanName && strippedSubject.isNotBlank()) return strippedSubject.substringAfterLast('/')
        return plainFallback ?: cleanName
    }
    // Solbraid 统一安全文件工具（即使通过 MCP 通道暴露，在时间线中也按原生文件工具呈现，绝不误标成生硬的「MCP」）
    when {
        lower.endsWith("solbraid_file_read") ->
            return ToolCallMeta("读取文件", pathSummary(), "codex", ToolCallKind.READ_FILE)
        lower.endsWith("solbraid_file_edit") ->
            return ToolCallMeta("编辑文件", pathSummary(), "codex", ToolCallKind.EDIT_FILE)
        lower.endsWith("solbraid_file_create") ->
            return ToolCallMeta("创建文件", pathSummary(), "codex", ToolCallKind.EDIT_FILE)
        lower.endsWith("solbraid_file_search") ->
            return ToolCallMeta("搜索文件", str("query", "pattern") ?: pathSummary(), "accent", ToolCallKind.SEARCH_CODE)
        lower.endsWith("solbraid_file_revert") ->
            return ToolCallMeta("撤回文件", pathSummary(), "warning", ToolCallKind.EDIT_FILE)
        // Solbraid 双模式 Mobile-Use 手机操控工具：按原生手机操控卡片呈现，不误标成「MCP」
        lower.endsWith("solbraid_mobile_status") ->
            return ToolCallMeta("手机状态", "查询 Mobile-Use 驱动状态", "accent", ToolCallKind.MOBILE)
        lower.endsWith("solbraid_mobile_screenshot") ->
            return ToolCallMeta("手机截屏", "捕获当前手机画面", "claude", ToolCallKind.IMAGE)
        lower.endsWith("solbraid_mobile_ui_tree") ->
            return ToolCallMeta("读取界面", str("query") ?: "解析当前 UI 节点树", "accent", ToolCallKind.MOBILE)
        lower.endsWith("solbraid_mobile_tap") -> {
            val target = str("text", "contentDesc", "resourceId")
                ?: if (obj?.has("x") == true && obj.has("y")) "(${obj.optInt("x")}, ${obj.optInt("y")})" else "屏幕坐标"
            return ToolCallMeta(if (obj?.optBoolean("longPress") == true) "长按屏幕" else "点击屏幕", target, "codex", ToolCallKind.MOBILE)
        }
        lower.endsWith("solbraid_mobile_swipe") ->
            return ToolCallMeta("滑动屏幕", str("direction") ?: "手势滑动", "codex", ToolCallKind.MOBILE)
        lower.endsWith("solbraid_mobile_type") ->
            return ToolCallMeta("输入文本", str("text")?.take(48) ?: "输入文字", "codex", ToolCallKind.MOBILE)
        lower.endsWith("solbraid_mobile_key") ->
            return ToolCallMeta("系统按键", str("key") ?: "按键事件", "codex", ToolCallKind.MOBILE)
        lower.endsWith("solbraid_mobile_app") -> {
            val op = str("operation") ?: "list"
            val subj = str("name", "packageName", "query") ?: op
            return ToolCallMeta("手机应用", "$op · $subj", "accent", ToolCallKind.MOBILE)
        }
        lower.endsWith("solbraid_mobile_clipboard") ->
            return ToolCallMeta("剪贴板", str("operation") ?: "read", "accent", ToolCallKind.MOBILE)
        lower.endsWith("solbraid_mobile_device") ->
            return ToolCallMeta("设备控制", str("operation") ?: "telemetry", "accent", ToolCallKind.MOBILE)
        lower.endsWith("solbraid_mobile_intent") ->
            return ToolCallMeta("跨应用直达", str("url", "page", "operation") ?: "intent", "claude", ToolCallKind.MOBILE)
        lower.endsWith("solbraid_mobile_notification") ->
            return ToolCallMeta("手机通知", str("operation", "query") ?: "list", "accent", ToolCallKind.MOBILE)
        lower.endsWith("solbraid_mobile_files") ->
            return ToolCallMeta("手机文件", str("hostPath", "guestPath", "operation") ?: "list", "codex", ToolCallKind.MOBILE)
        lower.endsWith("solbraid_mobile_host") ->
            return ToolCallMeta("宿主底层", str("command", "service", "operation") ?: "host", "warning", ToolCallKind.TERMINAL)
        // The host-side search proxy runs locally; render it as a native web search card.
        lower.endsWith("mcp__websearch__web_search") ->
            return ToolCallMeta("网页搜索", str("query") ?: plainFallback ?: "搜索网页", "claude", ToolCallKind.WEB_SEARCH)
    }
    val ctlAction = obj?.optString("action")?.trim()?.lowercase().orEmpty()
    val browserAction = when {
        ctlAction.startsWith("browser") -> ctlAction
        lower.startsWith("browser") || lower.contains("browser_") || lower.contains("browseruse") -> lower
        else -> ""
    }
    if (browserAction.isNotEmpty()) {
        val label = when {
            browserAction.contains("open") -> "打开网页"
            browserAction.contains("snapshot") -> "读取页面"
            browserAction.contains("read") -> "读取网页"
            browserAction.contains("click") -> "点击网页"
            browserAction.contains("type") -> "填写网页"
            browserAction.contains("scroll") -> "滚动网页"
            browserAction.contains("wait") -> "等待网页"
            browserAction.contains("askuser") || browserAction.contains("ask_user") -> "用户接管"
            browserAction.contains("screenshot") -> "网页截图"
            browserAction.contains("tabs") -> "浏览器标签"
            browserAction.contains("logs") -> "网页日志"
            browserAction.contains("close") -> "关闭浏览器"
            browserAction.contains("clear") -> "清除浏览数据"
            else -> "浏览器"
        }
        val subject = str("url", "ref", "selector", "text", "reason", "direction")
            ?: plainFallback ?: "浏览器操作"
        return ToolCallMeta(label, subject, "accent", ToolCallKind.BROWSER)
    }
    val isTrueMcp = lower.startsWith("mcp__") ||
        lower.startsWith("mcp_") ||
        lower.startsWith("mcp/") ||
        lower == "call_mcp_tool" ||
        lower == "list_resources" ||
        lower == "read_resource" ||
        kindLower == "mcp"
    if (isTrueMcp) {
        val clean = formatMcpToolLabel(cleanName)
        return ToolCallMeta("MCP", str("tool", "name", "query", "path", "url", "command")?.let { "$clean · $it" } ?: clean, "claude", ToolCallKind.MCP)
    }
    when (kindLower) {
        "read" -> return ToolCallMeta("读取文件", pathSummary(), "codex", ToolCallKind.READ_FILE)
        "edit", "write" -> return ToolCallMeta("编辑文件", pathSummary(), "codex", ToolCallKind.EDIT_FILE)
        "delete" -> return ToolCallMeta("删除文件", pathSummary(), "warning", ToolCallKind.DELETE_FILE)
        "search" -> return ToolCallMeta("搜索代码", str("pattern", "query", "Query", "regex") ?: strippedSubject, "accent", ToolCallKind.SEARCH_CODE)
        "fetch" -> return ToolCallMeta("网页读取", str("url", "uri", "Url") ?: strippedSubject, "claude", ToolCallKind.WEB_FETCH)
        "execute" -> return ToolCallMeta("执行命令", str("command", "cmd", "CommandLine") ?: cleanName, "codex", ToolCallKind.TERMINAL)
    }
    return when {
        lower == "read" || lower == "cat" || lower.startsWith("file ") || lower.startsWith("read ") || lower.startsWith("view ") || lower.contains("read_file") || lower.contains("read_many") || lower.contains("view_file") || lower.contains("open_file") || lower.contains("get_file") || name.startsWith("读取") ->
            ToolCallMeta("读取文件", pathSummary(), "codex", ToolCallKind.READ_FILE)
        lower == "ls" || lower == "tree" || lower.startsWith("list ") || lower.contains("list_dir") || lower.contains("list_files") || lower.contains("directory") || name.startsWith("列出") ->
            ToolCallMeta("浏览目录", str("path", "dir", "directory", "dir_path", "DirectoryPath") ?: strippedSubject, "codex", ToolCallKind.LIST_DIR)
        lower.contains("delete_file") || lower.contains("remove_file") || lower.startsWith("delete ") ->
            ToolCallMeta("删除文件", pathSummary(), "warning", ToolCallKind.DELETE_FILE)
        lower == "edit" || lower == "write" || lower == "multiedit" || lower.startsWith("edit ") || lower.startsWith("write ") || lower.contains("edit_file") || lower.contains("write_file") || lower.contains("create_file") || lower.contains("replace") || lower.contains("patch") || lower.contains("notebookedit") ->
            ToolCallMeta("编辑文件", pathSummary(), "codex", ToolCallKind.EDIT_FILE)
        lower == "toolsearch" || lower == "tool_search" ->
            ToolCallMeta("加载工具", str("query", "name") ?: plainFallback ?: "按需发现工具", "accent", ToolCallKind.GENERIC)
        lower == "subagenthandback" || lower == "subagent_handback" ->
            ToolCallMeta("子代理交接", str("summary", "reason", "agentId") ?: plainFallback ?: cleanName, "claude", ToolCallKind.SUBAGENT)
        lower == "artifact" ->
            ToolCallMeta("生成产物", str("title", "name", "id", "path") ?: plainFallback ?: cleanName, "claude", ToolCallKind.PLAN_TODO)
        lower == "enterplanmode" || lower == "exitplanmode" ->
            ToolCallMeta("计划模式", if (lower == "enterplanmode") "进入计划模式" else "提交方案审核", "accent", ToolCallKind.PLAN_TODO)
        lower == "enterworktree" || lower == "exitworktree" ->
            ToolCallMeta("工作树", str("name", "branch", "path") ?: if (lower == "enterworktree") "创建隔离工作树" else "退出工作树", "codex", ToolCallKind.LIST_DIR)
        lower == "lsp" ->
            ToolCallMeta("语言服务", str("operation", "symbol", "filePath", "file_path") ?: plainFallback ?: cleanName, "accent", ToolCallKind.SEARCH_CODE)
        lower.startsWith("cron") || lower == "schedule" ->
            ToolCallMeta("定时任务", str("Prompt", "prompt", "CronExpression", "cron", "DurationSeconds") ?: plainFallback ?: cleanName, "accent", ToolCallKind.TERMINAL)
        lower == "sleep" ->
            ToolCallMeta("等待休眠", str("duration", "seconds", "reason") ?: plainFallback ?: cleanName, "accent", ToolCallKind.GENERIC)
        lower == "subagentactivity" || lower == "sub_agent_activity" ->
            ToolCallMeta("子代理动态", str("summary", "status", "agent") ?: plainFallback ?: cleanName, "claude", ToolCallKind.SUBAGENT)
        lower == "run_workflow" ->
            ToolCallMeta("工作流", str("Description", "description", "ScriptPath") ?: plainFallback ?: cleanName, "claude", ToolCallKind.SUBAGENT)
        lower == "swarm" ->
            ToolCallMeta("多代理集群", str("action", "name", "title", "brief") ?: plainFallback ?: cleanName, "claude", ToolCallKind.SUBAGENT)
        lower == "manage_task" ->
            ToolCallMeta("后台任务", str("Action", "action", "TaskId") ?: plainFallback ?: cleanName, "codex", ToolCallKind.TERMINAL)
        lower == "send_message" ->
            ToolCallMeta("代理通信", str("Recipient", "recipient", "Message", "message") ?: plainFallback ?: cleanName, "claude", ToolCallKind.SUBAGENT)
        lower == "ask_question" || lower == "askuserquestion" ->
            ToolCallMeta("向用户提问", str("question", "header") ?: plainFallback ?: "等待用户确认", "accent", ToolCallKind.GENERIC)
        lower == "websearch" || lower.contains("web_search") || lower.contains("search_web") || lower.contains("google_search") || name == "网页搜索" ->
            ToolCallMeta("网页搜索", str("query", "q") ?: plainFallback ?: cleanName, "claude", ToolCallKind.WEB_SEARCH)
        lower == "webfetch" || lower.contains("web_fetch") || lower.contains("fetch") || lower.contains("read_url") || lower.contains("browser") ->
            ToolCallMeta("网页读取", str("url", "uri") ?: plainFallback ?: cleanName, "claude", ToolCallKind.WEB_FETCH)
        lower == "grep" || lower == "rg" || (lower.contains("search") && !lower.contains("web")) ->
            ToolCallMeta("搜索代码", str("pattern", "query", "Query", "regex") ?: plainFallback ?: strippedSubject, "accent", ToolCallKind.SEARCH_CODE)
        lower == "glob" || lower.contains("find") ->
            ToolCallMeta("查找文件", str("pattern", "path", "glob") ?: plainFallback ?: strippedSubject, "accent", ToolCallKind.FIND_FILES)
        lower == "bash" || lower == "shell" || lower.contains("exec") || lower.contains("terminal") || lower.contains("run_command") ->
            ToolCallMeta("执行命令", str("command", "cmd", "CommandLine") ?: plainFallback ?: cleanName, "codex", ToolCallKind.TERMINAL)
        lower == "agent" || lower == "task" || lower.contains("subagent") || lower.contains("collab") || name.startsWith("子代理") ->
            ToolCallMeta("子代理", str("Role", "Name", "Description", "TypeName", "description", "subagent_type", "Prompt", "prompt") ?: plainFallback ?: cleanName.removePrefix("子代理").trim().ifBlank { cleanName }, "claude", ToolCallKind.SUBAGENT)
        lower == "skill" || lower.contains("skill") ->
            ToolCallMeta("技能", str("skill", "name") ?: plainFallback ?: cleanName, "warning", ToolCallKind.SKILL)
        lower == "todowrite" || lower.contains("todo") || lower == "update_plan" || lower == "update_steps" || lower == "update_focus" || lower == "task_boundary" || lower == "plan" ->
            ToolCallMeta("任务清单", str("focus", "explanation", "title") ?: "更新执行计划", "accent", ToolCallKind.PLAN_TODO)
        lower.contains("image") || lower.contains("screenshot") ->
            ToolCallMeta("查看图片", str("path", "file_path", "url")?.substringAfterLast('/') ?: plainFallback ?: cleanName, "claude", ToolCallKind.IMAGE)
        else -> ToolCallMeta("工具", str("file_path", "path", "command", "query", "pattern", "description") ?: plainFallback ?: cleanName, "accent", ToolCallKind.GENERIC)
    }
}

@Composable
internal fun AgentMessageView(
    item: TimelineItem.AgentMessage,
    onQuote: ((String) -> Unit)?,
    showFooterActions: Boolean = true,
    onOpenArtifact: ((ChatArtifact) -> Unit)? = null,
    globalOffset: Int = 0,
) {
    if (item.questions.isNotEmpty()) {
        AsyncQuestionCard(item)
        return
    }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1500); copied = false } }
    val streamStyle = RPrefs.streamAnimationStyle
    val streamSpeed = RPrefs.streamSpeed
    val paced = rememberPacedStreamingText(
        sourceId = item.id,
        fullText = item.text,
        streaming = item.streaming,
        style = streamStyle,
        speed = streamSpeed,
        globalOffset = globalOffset,
        skipMarkdownDestinations = RPrefs.assistantRichRender,
    )

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (paced.visibleText.isNotEmpty()) {
            if (RPrefs.assistantRichRender) {
                Markdown(
                    text = paced.visibleText,
                    sourceItemId = "${item.id}:$globalOffset",
                    streaming = paced.visualStreaming,
                    onOpenArtifact = onOpenArtifact,
                )
            } else if (paced.visualStreaming) {
                val plainAnnotated = remember(paced.visibleText) {
                    androidx.compose.ui.text.AnnotatedString(paced.visibleText)
                }
                StreamingTailText(
                    annotated = plainAnnotated,
                    style = streamStyle,
                    baseColor = G.ink,
                    textStyle = MaterialTheme.typography.bodyLarge,
                    streaming = true,
                    effectKey = "${item.id}:plain:$globalOffset",
                )
            } else {
                SelectionContainer {
                    Text(paced.visibleText, style = MaterialTheme.typography.bodyLarge, color = G.ink)
                }
            }
        }
        if (paced.visualStreaming && paced.visibleText.isEmpty()) {
            ActivityStatusText("正在回复", active = true, style = MaterialTheme.typography.bodySmall)
        } else if (!paced.visualStreaming && showFooterActions && item.text.isNotBlank()) {
            Row(
                modifier = Modifier.padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (item.aborted) {
                    TagPill("输出已中止", fg = G.warning, bg = G.warningTint)
                }
                Row(
                    modifier = Modifier
                        .clip(D.shape(6.dp))
                        .clickable {
                            scope.launch {
                                clipboard.setClipEntry(ClipData.newPlainText("reply", item.text).toClipEntry())
                                copied = true
                            }
                        }
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    AnimatedContent(
                        targetState = copied,
                        transitionSpec = { (fadeIn(tween(120)) togetherWith fadeOut(tween(90))).using(null) },
                        label = "copyReplyState",
                    ) { isCopied ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(
                                if (isCopied) GaliaisIcons.Check else GaliaisIcons.Copy,
                                contentDescription = null,
                                tint = if (isCopied) G.success else G.inkSubtle,
                                modifier = Modifier.size(13.dp),
                            )
                            Text(
                                if (isCopied) "已复制" else "复制全文",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isCopied) G.success else G.inkSubtle,
                            )
                        }
                    }
                }
                if (onQuote != null) {
                    Row(
                        modifier = Modifier
                            .clip(D.shape(6.dp))
                            .clickable {
                                val snippet = item.text.lineSequence().firstOrNull { it.isNotBlank() }?.take(120) ?: item.text.take(120)
                                onQuote("> $snippet\n\n")
                            }
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(GaliaisIcons.Quote, contentDescription = null, tint = G.inkSubtle, modifier = Modifier.size(13.dp))
                        Text("引用", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle)
                    }
                }
                val pluginFooter = LocalPluginMessageFooter.current
                pluginFooter?.first?.take(3)?.forEach { slot ->
                    Row(
                        modifier = Modifier
                            .clip(D.shape(6.dp))
                            .clickable { pluginFooter.second(slot, item) }
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(GaliaisIcons.Sparkles, contentDescription = null, tint = G.accent, modifier = Modifier.size(13.dp))
                        Text(slot.label.ifBlank { slot.id }, style = MaterialTheme.typography.labelSmall, color = G.accent)
                    }
                }
            }
        }
    }
}

/** 三引擎统一的顶层计划产物卡：支持流式实时更新、折叠预览、全屏产物工作台打开、一键复制、审批执行与提出修改意见。 */
@Composable
fun PlanArtifactCard(
    item: TimelineItem.Plan,
    onOpenArtifact: ((ChatArtifact) -> Unit)? = null,
    onApprovePlan: (() -> Unit)? = null,
    onRevisePlan: ((String) -> Unit)? = null,
) {
    var open by rememberSaveable(item.id) { mutableStateOf(true) }
    var revising by remember(item.id) { mutableStateOf(false) }
    var reviseText by remember(item.id) { mutableStateOf("") }
    var selectedPlanSection by remember(item.id) { mutableStateOf<String?>(null) }
    val sectionAnnotations = remember(item.id) { mutableStateMapOf<String, String>() }
    val planSections = remember(item.text) {
        item.text.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("#") || it.matches(Regex("^\\d+\\.\\s+\\S+.*")) || it.startsWith("- [") }
            .map { it.trimStart('#', ' ', '-', '*', '[', ']', 'x', 'X').trim().take(42) }
            .filter { it.length >= 2 }
            .distinct()
            .take(10)
            .toList()
    }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1200); copied = false } }
    val planArtifact = remember(item.id, item.text, item.title, item.filePath, item.streaming) {
        ChatArtifact(
            id = "${item.id}:plan",
            identifier = item.filePath?.substringAfterLast('/')?.let { "plan-$it" } ?: "plan-${item.id}",
            title = item.title.ifBlank { "执行计划" },
            kind = ArtifactKind.MARKDOWN,
            language = "markdown",
            content = item.text.trim(),
            sourceItemId = item.id,
            streaming = item.streaming,
        )
    }

    val needsReview = !item.streaming && (item.requestFeedback || item.status == ItemStatus.RUNNING)
    val isWalkthrough = item.artifactType == "walkthrough"
    val accentTint = when {
        isWalkthrough -> G.successTint.copy(alpha = if (G.dark) 0.28f else 0.52f)
        needsReview -> G.warningTint.copy(alpha = if (G.dark) 0.25f else 0.5f)
        else -> G.accentContainer.copy(alpha = if (G.dark) 0.22f else 0.42f)
    }
    val borderCol = when {
        item.streaming -> G.accent.copy(alpha = 0.55f)
        needsReview -> G.warning.copy(alpha = 0.55f)
        isWalkthrough -> G.success.copy(alpha = 0.42f)
        else -> G.borderStrong
    }

    Surface(
        modifier = Modifier,
        shape = D.cardShape,
        color = G.surface,
        border = BorderStroke(1.dp, borderCol),
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(accentTint)
                    .clickable(interactionSource = null, indication = null, role = Role.Button) { open = !open }
                    .padding(horizontal = 13.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                if (item.streaming) {
                    StatusProgressArc(G.accent, size = 14.dp, strokeWidth = 1.9.dp)
                } else {
                    Icon(
                        if (isWalkthrough) GaliaisIcons.CheckCircle else GaliaisIcons.ListCheck,
                        contentDescription = null,
                        tint = if (isWalkthrough) G.success else if (needsReview) G.warning else G.accent,
                        modifier = Modifier.size(15.dp),
                    )
                }
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        item.title.ifBlank { "执行计划" },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = G.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    AnimatedChevron(expanded = open, tint = G.inkMuted, size = 14.dp)
                }
                val badge = when {
                    item.streaming -> "规划中…"
                    needsReview -> "待审批"
                    item.status == ItemStatus.DECLINED -> "待修改"
                    isWalkthrough -> "实施总结"
                    item.artifactType == "task" -> "任务清单"
                    else -> "计划产物"
                }
                TagPill(
                    badge,
                    fg = when {
                        needsReview -> G.warning
                        item.status == ItemStatus.DECLINED -> G.danger
                        isWalkthrough -> G.success
                        else -> G.accent
                    },
                    bg = when {
                        needsReview -> G.warningTint
                        item.status == ItemStatus.DECLINED -> G.dangerTint
                        isWalkthrough -> G.successTint
                        else -> G.surface
                    },
                )
            }
            AnimatedExpandable(expanded = open) {
                Column(Modifier.fillMaxWidth()) {
                    Hairline()
                    Column(Modifier.fillMaxWidth().padding(horizontal = 13.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        item.summary?.takeIf { it.isNotBlank() }?.let { summary ->
                            Text(summary, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        item.filePath?.takeIf { it.isNotBlank() }?.let { path ->
                            val fileHandler = LocalFileLinkHandler.current
                            Text(
                                path.replaceFirst("/home/agent", "~"),
                                fontFamily = Mono,
                                fontSize = 11.sp,
                                color = if (fileHandler != null) G.accent else G.inkSubtle,
                                textDecoration = if (fileHandler != null) TextDecoration.Underline else TextDecoration.None,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = if (fileHandler != null) Modifier.clickable { fileHandler(path, null) } else Modifier,
                            )
                        }
                        if (item.text.isNotBlank()) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 280.dp)
                                    .verticalScroll(rememberScrollState()),
                            ) {
                                Markdown(item.text, compact = true, sourceItemId = item.id, streaming = item.streaming, onOpenArtifact = onOpenArtifact)
                            }
                        } else if (item.streaming) {
                            Text("正在生成执行方案…", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                        }
                        AnimatedExpandable(expanded = revising) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (planSections.isNotEmpty()) {
                                    Text("点击计划章节定向批注（可选）：", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                        planSections.forEach { sec ->
                                            val annotated = sec in sectionAnnotations
                                            SelectableChip(
                                                text = if (annotated) "$sec ✓" else sec,
                                                selected = selectedPlanSection == sec || annotated,
                                                onClick = {
                                                    selectedPlanSection = if (selectedPlanSection == sec) null else sec
                                                    reviseText = sectionAnnotations[sec].orEmpty()
                                                },
                                            )
                                        }
                                    }
                                }
                                GaliaisTextField(
                                    value = reviseText,
                                    onValueChange = { reviseText = it.take(1000) },
                                    label = {
                                        Text(selectedPlanSection?.let { "针对「$it」的修改建议" } ?: "输入希望调整的细节或修改建议")
                                    },
                                    shape = D.fieldShape,
                                    colors = galiaisTextFieldColors(),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                if (sectionAnnotations.isNotEmpty()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        sectionAnnotations.forEach { (sec, note) ->
                                            Text("• [$sec] $note", style = MaterialTheme.typography.labelSmall, color = G.accent, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (selectedPlanSection != null && reviseText.isNotBlank()) {
                                        SecondaryPillButton("暂存本节批注", onClick = {
                                            sectionAnnotations[selectedPlanSection!!] = reviseText.trim()
                                            reviseText = ""
                                            selectedPlanSection = null
                                        })
                                    }
                                    PrimaryPillButton(
                                        text = if (sectionAnnotations.isNotEmpty()) "发送全部批注 (${sectionAnnotations.size + if (reviseText.isNotBlank()) 1 else 0})" else "发送修改意见",
                                        enabled = reviseText.isNotBlank() || sectionAnnotations.isNotEmpty(),
                                        onClick = {
                                            val parts = mutableListOf<String>()
                                            sectionAnnotations.forEach { (sec, note) -> parts += "- [$sec] $note" }
                                            val cur = reviseText.trim()
                                            if (cur.isNotEmpty()) {
                                                parts += selectedPlanSection?.let { "- [$it] $cur" } ?: cur
                                            }
                                            val fb = parts.joinToString("\n").trim()
                                            if (fb.isNotEmpty()) {
                                                onRevisePlan?.invoke(fb)
                                                reviseText = ""
                                                selectedPlanSection = null
                                                sectionAnnotations.clear()
                                                revising = false
                                            }
                                        },
                                    )
                                    SecondaryPillButton("取消", onClick = { revising = false; selectedPlanSection = null })
                                }
                            }
                        }
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                            verticalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            if (onApprovePlan != null && !item.streaming && item.text.isNotBlank()) {
                                CompactActionButton(text = "批准并执行", primary = true, onClick = {
                                        revising = false
                                        onApprovePlan()
                                    })
                            }
                            if (onRevisePlan != null && !item.streaming && item.text.isNotBlank() && !revising) {
                                TagPill(
                                    "提出修改意见",
                                    fg = G.warning,
                                    bg = G.warningTint,
                                    border = G.warning.copy(alpha = 0.35f),
                                    onClick = { revising = true },
                                )
                            }
                            if (onOpenArtifact != null && item.text.isNotBlank()) {
                                CompactActionButton(text = "全屏查看", tonal = true, onClick = { onOpenArtifact(planArtifact) })
                            }
                            if (item.text.isNotBlank()) {
                                TagPill(
                                    if (copied) "已复制" else "复制方案",
                                    fg = if (copied) G.success else G.inkMuted,
                                    bg = G.surfaceSubtle,
                                    border = G.border,
                                    onClick = {
                                        scope.launch {
                                            clipboard.setClipEntry(ClipData.newPlainText("plan", item.text).toClipEntry())
                                            copied = true
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 结构化实时任务执行步骤清单（统一承载 Codex turn/plan/updated、Claude TodoWrite/TaskCreate/TaskUpdate、Antigravity ACP plan/update_steps/task_boundary）。 */
@Composable
fun PlanChecklistCard(
    steps: List<PlanStep>,
    explanation: String?,
    modifier: Modifier = Modifier,
    focusText: String? = null,
    executing: Boolean = false,
    awaitingApproval: Boolean = false,
    compact: Boolean = false,
    archived: Boolean = false,
) {
    val stats = remember(steps) { steps.computeStats() }
    val activeStep = remember(steps) {
        steps.firstOrNull { normalizePlanStepStatus(it.status) == "in_progress" }
    }
    // Keep the entry compact by default; opening details is always an explicit choice.
    // Keyboard/approval mode has its own choice so it cannot consume the input area on entry.
    val paused = !stats.allSettled && !executing && !awaitingApproval
    var expandedChoice by rememberSaveable(stats.allSettled, paused) { mutableStateOf(false) }
    var compactExpanded by rememberSaveable(compact, stats.allSettled, paused) { mutableStateOf(false) }
    val expanded = if (compact) compactExpanded else expandedChoice
    val stepList = rememberLazyListState()
    val activeIndex = steps.indexOf(activeStep)
    val detailText = explanation?.takeIf { it.isNotBlank() }
    LaunchedEffect(activeIndex, expanded, steps.size, detailText) {
        val listIndex = activeIndex + if (detailText != null) 1 else 0
        if (expanded && activeIndex >= 0 && stepList.layoutInfo.visibleItemsInfo.none { it.index == listIndex }) {
            stepList.animateScrollToItem(listIndex)
        }
    }
    val currentStep = (activeIndex.takeIf { it >= 0 }
        ?: steps.indexOfFirst { normalizePlanStepStatus(it.status) !in setOf("completed", "failed", "skipped") }
            .takeIf { it >= 0 }
        ?: steps.lastIndex) + 1
    val headerText = when {
        stats.failed > 0 -> "执行步骤 ${stats.settled}/${stats.total} · 失败 ${stats.failed}"
        stats.allSettled && stats.skipped > 0 -> "已完成 ${stats.completed}/${stats.total} · 跳过 ${stats.skipped}"
        stats.allSettled -> "已完成 ${stats.completed}/${stats.total}"
        archived -> "已结束 · 完成 ${stats.completed}/${stats.total}"
        awaitingApproval -> "等待确认 · 步骤 $currentStep/${stats.total}"
        paused -> "待继续 · 步骤 $currentStep/${stats.total}"
        else -> "执行步骤 $currentStep/${stats.total}"
    }

    val isFloatingDock = !archived
    val primaryRunningIndex = remember(steps, executing, archived) {
        steps.primaryRunningStepIndex(executing && !archived)
    }
    val showHeaderSpinner = shouldShowPlanHeaderSpinner(steps, executing, archived, expanded)
    val dockContainerColor = when {
        !isFloatingDock -> Color.Transparent
        D.material -> MaterialTheme.colorScheme.surfaceContainerHigh
        else -> G.surface
    }
    val dockBorder = if (!isFloatingDock) null else BorderStroke(
        width = 0.75.dp,
        color = when {
            stats.failed > 0 -> G.danger.copy(alpha = 0.45f)
            awaitingApproval -> G.warning.copy(alpha = 0.48f)
            else -> G.border
        },
    )

    Surface(
        modifier = if (isFloatingDock) modifier.fillMaxWidth() else modifier,
        shape = if (isFloatingDock) D.shape(16.dp) else D.cardShape,
        color = dockContainerColor,
        border = dockBorder,
        shadowElevation = 0.dp,
        tonalElevation = 0.dp,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .let { if (isFloatingDock) it.fillMaxWidth() else it }
                    .testTag("plan-toggle")
                    .semantics { stateDescription = if (expanded) "已展开" else "已折叠" }
                    .clickable(interactionSource = null, indication = null, role = Role.Button,
                        onClickLabel = if (expanded) "收起执行步骤" else "展开执行步骤") {
                        if (compact) compactExpanded = !expanded else expandedChoice = !expanded
                    }
                    .heightIn(min = if (isFloatingDock) 40.dp else 28.dp)
                    .padding(
                        horizontal = if (isFloatingDock) 13.dp else 2.dp,
                        vertical = if (isFloatingDock) 8.dp else 2.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (showHeaderSpinner) {
                    StatusProgressArc(G.accent, size = 14.5.dp, strokeWidth = 1.6.dp)
                } else {
                    Icon(
                        when {
                            stats.failed > 0 -> GaliaisIcons.AlertTriangle
                            stats.allSettled -> GaliaisIcons.CheckCircle
                            awaitingApproval -> GaliaisIcons.Clock
                            else -> GaliaisIcons.ListCheck
                        },
                        contentDescription = null,
                        tint = when {
                            stats.failed > 0 -> G.danger
                            stats.allSettled && isFloatingDock -> G.success
                            awaitingApproval -> G.warning
                            primaryRunningIndex >= 0 -> G.accent
                            !isFloatingDock -> G.inkSubtle
                            else -> G.inkMuted
                        },
                        modifier = Modifier.size(if (isFloatingDock) 15.dp else 13.5.dp),
                    )
                }
                Row(
                    modifier = Modifier.weight(1f, fill = isFloatingDock),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        headerText,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = if (isFloatingDock) FontWeight.Medium else FontWeight.Normal,
                        color = when {
                            stats.failed > 0 -> G.danger
                            awaitingApproval -> G.warning
                            isFloatingDock -> G.ink
                            else -> G.inkMuted
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = if (!expanded && isFloatingDock && activeStep != null) Modifier else Modifier.weight(1f, fill = false),
                    )
                    if (!expanded && isFloatingDock && activeStep != null && activeStep.step.isNotBlank()) {
                        Text(
                            "· ${activeStep.step}",
                            style = MaterialTheme.typography.labelSmall,
                            color = G.inkMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                }
                AnimatedChevron(expanded = expanded, tint = G.inkSubtle, size = 14.dp)
            }
            AnimatedExpandable(expanded = expanded) {
                val trackBaseColor = G.border
                val trackDoneColor = G.success.copy(alpha = 0.35f)
                Column(Modifier.fillMaxWidth()) {
                    if (isFloatingDock) Hairline()
                    LazyColumn(
                        Modifier
                            .let { if (isFloatingDock) it.fillMaxWidth() else it.widthIn(max = 360.dp).fillMaxWidth() }
                            .heightIn(max = if (compact) 120.dp else 220.dp),
                        state = stepList,
                        contentPadding = if (isFloatingDock) {
                            PaddingValues(horizontal = 13.dp, vertical = 9.dp)
                        } else {
                            PaddingValues(start = 6.dp, top = 2.dp, end = 4.dp, bottom = 6.dp)
                        },
                        verticalArrangement = Arrangement.spacedBy(0.dp),
                    ) {
                        if (detailText != null) item(key = "plan-explanation") {
                            Text(
                                detailText,
                                style = MaterialTheme.typography.labelSmall,
                                color = G.inkSubtle,
                                modifier = Modifier.padding(bottom = 6.dp),
                            )
                        }
                        itemsIndexed(steps, key = { index, step -> "${step.id ?: step.step}:$index" }) { index, step ->
                            val display = step.displayState(executing && !archived)
                            val isPrimaryRunning = display == PlanStepDisplayState.RUNNING && index == primaryRunningIndex
                            val isSecondaryRunning = display == PlanStepDisplayState.RUNNING && !isPrimaryRunning
                            val isPaused = display == PlanStepDisplayState.PAUSED
                            val isDone = display == PlanStepDisplayState.COMPLETED
                            val isFailed = display == PlanStepDisplayState.FAILED
                            val isSkipped = display == PlanStepDisplayState.SKIPPED
                            val isFirst = index == 0
                            val isLast = index == steps.lastIndex
                            val prevDone = index > 0 && steps[index - 1].displayState(executing && !archived) == PlanStepDisplayState.COMPLETED
                            val statusLabel = when (display) {
                                PlanStepDisplayState.RUNNING -> "执行中"
                                PlanStepDisplayState.PAUSED -> when {
                                    archived -> "未完成"
                                    awaitingApproval -> "等待确认"
                                    else -> "待继续"
                                }
                                PlanStepDisplayState.COMPLETED -> "已完成"
                                PlanStepDisplayState.FAILED -> "失败"
                                PlanStepDisplayState.SKIPPED -> "已跳过"
                                PlanStepDisplayState.PENDING -> "待执行"
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .drawBehind {
                                        val cx = 8.dp.toPx()
                                        val nodeCenterY = 14.dp.toPx()
                                        val nodeHalfGap = 9.dp.toPx()
                                        val stroke = 1.25.dp.toPx()
                                        if (!isFirst && nodeCenterY - nodeHalfGap > 0f) {
                                            drawLine(
                                                color = if (prevDone) trackDoneColor else trackBaseColor,
                                                start = Offset(cx, 0f),
                                                end = Offset(cx, nodeCenterY - nodeHalfGap),
                                                strokeWidth = stroke,
                                            )
                                        }
                                        if (!isLast && nodeCenterY + nodeHalfGap < size.height) {
                                            drawLine(
                                                color = if (isDone) trackDoneColor else trackBaseColor,
                                                start = Offset(cx, nodeCenterY + nodeHalfGap),
                                                end = Offset(cx, size.height),
                                                strokeWidth = stroke,
                                            )
                                        }
                                    }
                                    .padding(vertical = 5.dp)
                                    .semantics { stateDescription = statusLabel }
                                    .testTag("plan-step-$index"),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(9.dp),
                            ) {
                                Box(Modifier.padding(top = 1.dp).size(16.dp), contentAlignment = Alignment.Center) {
                                    when {
                                        isDone -> StatusGlyph(StatusVisual.SUCCESS, if (isFloatingDock) G.success else G.inkMuted, size = 16.dp)
                                        isPrimaryRunning -> StatusGlyph(StatusVisual.RUNNING, G.accent, size = 16.dp)
                                        isSecondaryRunning -> StatusGlyph(StatusVisual.PENDING, G.accent.copy(alpha = 0.72f), size = 16.dp)
                                        isPaused -> StatusGlyph(StatusVisual.PENDING, G.inkMuted, size = 16.dp)
                                        isFailed -> StatusGlyph(StatusVisual.DANGER, G.danger, size = 16.dp)
                                        isSkipped -> StatusGlyph(StatusVisual.SKIPPED, G.inkSubtle, size = 16.dp)
                                        else -> StatusGlyph(StatusVisual.PENDING, G.inkSubtle, size = 16.dp)
                                    }
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        step.step,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = if (isPrimaryRunning) FontWeight.SemiBold else FontWeight.Normal,
                                        color = when {
                                            isFailed -> G.danger
                                            isDone || isSkipped -> G.inkMuted
                                            else -> G.ink
                                        },
                                    )
                                    val activeDetail = if (isPrimaryRunning) step.activeForm?.takeIf { it.isNotBlank() }
                                        ?: focusText?.takeIf { it.isNotBlank() } else null
                                    if (activeDetail != null && activeDetail != step.step) {
                                        Text(
                                            activeDetail,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = G.inkMuted,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                if (isPaused || isSkipped || isFailed) {
                                    Text(statusLabel, style = MaterialTheme.typography.labelSmall,
                                        color = if (isFailed) G.danger else G.inkMuted)
                                } else {
                                    step.priority?.takeIf { it.isNotBlank() }?.let { prio ->
                                        val prioLabel = when (prio.lowercase()) {
                                            "high", "urgent" -> "高"
                                            "medium", "normal" -> "中"
                                            "low" -> "低"
                                            else -> prio.take(10)
                                        }
                                        Text(
                                            prioLabel,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = G.inkMuted,
                                        )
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

/** 结构化提问、Elicitation 表单与方案审批的时间线回执卡：确保用户提交选择后在对话流中清晰留痕。 */
@Composable
fun InteractionReceiptCard(
    item: TimelineItem.InteractionReceipt,
    initiallyExpanded: Boolean = item.entries.size <= 3 && item.entries.isNotEmpty(),
) {
    var open by rememberSaveable(item.id) { mutableStateOf(initiallyExpanded) }
    val declined = item.status == ItemStatus.DECLINED
    val icon = when (item.kind) {
        "elicitation" -> GaliaisIcons.Plug
        "plan_decision" -> GaliaisIcons.ListCheck
        else -> GaliaisIcons.Comments
    }
    val accent = if (declined) G.warning else G.success
    val tint = if (declined) G.warningTint else G.successTint

    Surface(
        modifier = Modifier,
        shape = D.shape(11.dp),
        color = G.surfaceSubtle.copy(alpha = 0.65f),
        border = BorderStroke(D.borderWidth, if (declined) G.warning.copy(alpha = 0.35f) else G.border),
    ) {
        Column {
            Row(
                modifier = Modifier
                    .let { m -> if (item.entries.isNotEmpty()) m.clickable(interactionSource = null, indication = null, role = Role.Button) { open = !open } else m }
                    .padding(horizontal = 11.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(13.5.dp))
                TagPill(
                    when (item.kind) {
                        "elicitation" -> "表单回执"
                        "plan_decision" -> "方案确认"
                        else -> "已选答案"
                    },
                    fg = accent,
                    bg = tint,
                )
                Text(
                    item.title,
                    style = MaterialTheme.typography.labelMedium,
                    color = G.ink,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (item.entries.isNotEmpty()) {
                    AnimatedChevron(expanded = open, tint = G.inkSubtle, size = 13.dp)
                }
            }
            if (item.entries.isNotEmpty()) {
                AnimatedExpandable(expanded = open) {
                    Column(Modifier.fillMaxWidth()) {
                        Hairline()
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            item.entries.forEach { (k, v) ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        k,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = G.inkMuted,
                                        modifier = Modifier.widthIn(min = 52.dp, max = 120.dp),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        v,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = G.ink,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 独立叶节点思考计时标签：避免每 500ms 计时刷新重组整个 ThinkingBlock 与内部 Markdown。 */
@Composable
private fun ThinkingHeaderText(
    streaming: Boolean,
    awaitingApproval: Boolean,
    startedAtMs: Long?,
    previewTitle: String?,
    doneElapsed: String?,
    modifier: Modifier = Modifier,
) {
    val ticking = streaming && !awaitingApproval && startedAtMs != null
    val sharedNowMs by rememberSharedSecondClockMs(active = ticking)
    val liveElapsedMs = if (startedAtMs != null) (sharedNowMs - startedAtMs).coerceAtLeast(0L) else 0L
    val title = if (streaming && awaitingApproval) "等待确认" else previewTitle ?: if (streaming) "正在思考" else "推理摘要"
    val elapsed = if (streaming) liveElapsedMs.takeIf { !awaitingApproval && it >= 1000L }?.let(::formatTurnDuration) else doneElapsed
    val label = if (elapsed != null) "$title · $elapsed" else title
    ActivityStatusText(
        text = label,
        active = streaming && !awaitingApproval,
        modifier = modifier,
    )
}

internal fun shouldAutoFollowTail(maxScroll: Int, currentScroll: Int, thresholdPx: Int = 48): Boolean =
    (maxScroll - currentScroll) <= thresholdPx

@Composable
internal fun ThinkingBlock(item: TimelineItem.Reasoning, initiallyOpen: Boolean, awaitingApproval: Boolean = false) {
    val summary = item.summaryText.trim()
    if (summary.isBlank() && !item.streaming) return
    val preview = remember(summary, item.streaming) { reasoningPreview(summary, item.streaming) }
    val liveTitle = remember(summary, preview.title) { reasoningActivityLabel(summary, preview.title) }
    var expanded by rememberSaveable(item.id) { mutableStateOf(initiallyOpen) }
    var userToggledExpanded by rememberSaveable(item.id) { mutableStateOf(false) }
    var followTail by rememberSaveable(item.id) { mutableStateOf(true) }
    LaunchedEffect(item.id, initiallyOpen) {
        if (item.streaming && !userToggledExpanded) expanded = initiallyOpen
    }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1200); copied = false } }

    val effectiveBody = preview.body
    val hasBody = effectiveBody.isNotBlank()
    val showBody = hasBody && expanded
    val scroll = rememberScrollState()
    val bodyMaxHeight = if (item.streaming) 172.dp else 320.dp
    LaunchedEffect(item.id, item.streaming, showBody) {
        if (!item.streaming || !showBody) return@LaunchedEffect
        var previousScroll = scroll.value
        snapshotFlow { Triple(scroll.isScrollInProgress, scroll.value, scroll.maxValue) }
            .collect { (scrolling, currentScroll, maxScroll) ->
                if (scrolling) {
                    val nearTail = shouldAutoFollowTail(maxScroll, currentScroll)
                    if (currentScroll < previousScroll && !nearTail) followTail = false
                    else if (nearTail) followTail = true
                }
                previousScroll = currentScroll
            }
    }
    LaunchedEffect(item.id, item.streaming, showBody, scroll.maxValue, followTail) {
        if (item.streaming && showBody && followTail && !scroll.isScrollInProgress && scroll.maxValue != Int.MAX_VALUE) {
            scroll.animateScrollTo(scroll.maxValue, animationSpec = tween(180))
        }
    }

    val doneElapsed = item.durationMs?.takeIf { it >= 1000L }?.let(::formatTurnDuration)

    Column(Modifier.fillMaxWidth()) {
        // 与顶层折叠条保持一致：包裹内容宽度且箭头紧跟文字后，无大块留白且展开前后标题长度恒定不横跳。
        Row(
            Modifier
                .clickable(interactionSource = null, indication = null, enabled = hasBody, role = Role.Button) {
                    userToggledExpanded = true
                    expanded = !expanded
                }
                .semantics { if (hasBody) stateDescription = if (expanded) "已展开" else "已折叠" }
                .padding(vertical = 4.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (!item.streaming) {
                Icon(GaliaisIcons.Lightbulb, contentDescription = null, tint = G.inkSubtle, modifier = Modifier.size(14.dp))
            }
            ThinkingHeaderText(
                streaming = item.streaming,
                awaitingApproval = awaitingApproval,
                startedAtMs = item.startedAtMs,
                previewTitle = if (item.streaming) liveTitle else preview.title,
                doneElapsed = doneElapsed,
                modifier = Modifier.weight(1f, fill = false).testTag("thinking-status-${item.id}"),
            )
            if (hasBody) {
                AnimatedChevron(expanded = expanded, tint = G.inkSubtle, size = 14.dp)
            }
        }
        AnimatedExpandable(expanded = showBody) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 4.dp, top = 2.dp, end = 2.dp, bottom = 2.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = bodyMaxHeight)
                        .verticalScroll(scroll),
                ) {
                    Markdown(
                        effectiveBody,
                        compact = true,
                        sourceItemId = item.id,
                        streaming = item.streaming && !awaitingApproval,
                        overrideTextColor = G.inkMuted,
                    )
                }
                if (!item.streaming && hasBody) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.End)
                            .clickable(interactionSource = null, indication = null, role = Role.Button) {
                                scope.launch {
                                    clipboard.setClipEntry(ClipData.newPlainText("reasoning", summary).toClipEntry())
                                    copied = true
                                }
                            }
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(if (copied) GaliaisIcons.Check else GaliaisIcons.Copy, contentDescription = null, tint = if (copied) G.success else G.inkSubtle, modifier = Modifier.size(11.dp))
                        Text(if (copied) "已复制" else "复制摘要", fontSize = 11.sp, color = if (copied) G.success else G.inkSubtle, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

@Composable
private fun CommandCard(item: TimelineItem.CommandRun) {
    var open by rememberSaveable(item.id) { mutableStateOf(false) }
    var expandFullCommand by remember(item.id) { mutableStateOf(false) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copiedLabel by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(copiedLabel) { if (copiedLabel != null) { delay(1200); copiedLabel = null } }
    val cmdLines = remember(item.command) { item.command.lines() }
    val isLongCommand = remember(item.command) { cmdLines.size > 2 || item.command.length > 140 }
    val oneLineTitle = remember(item.command, item.actionSummary) {
        item.actionSummary?.takeIf { it.isNotBlank() }
            ?: item.command.replace(ITEM_WS_RE, " ").trim().ifBlank { "执行命令" }
    }

    Surface(
        Modifier,
        shape = D.codeShape,
        color = G.codeBg,
        border = BorderStroke(1.dp, G.codeBorder),
    ) {
        Column {
            Row(
                Modifier.background(G.codeHeader).clickable(interactionSource = null, indication = null, role = Role.Button) { open = !open }.padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(commandRunIcon(item), contentDescription = null, tint = G.codeCodex, modifier = Modifier.size(14.dp))
                Text(
                    oneLineTitle,
                    fontFamily = Mono,
                    fontSize = 12.sp,
                    color = G.codeInk,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                AnimatedChevron(expanded = open, tint = G.codeMuted, size = 14.dp)
                item.exitCode?.let { code ->
                    val exitFg = if (code == 0) G.codeSuccess else G.codeDanger
                    TagPill("exit $code", fg = exitFg, bg = exitFg.copy(alpha = if (D.code.dark) 0.16f else 0.12f))
                }
                StatusMark(item.status)
            }
            AnimatedExpandable(expanded = open) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (item.command.isNotBlank()) {
                        Surface(shape = D.shape(7.dp), color = G.codeHeader, border = BorderStroke(D.hairline, G.codeBorder)) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("$", fontFamily = Mono, fontSize = 11.sp, color = G.codeCodex, fontWeight = FontWeight.Bold)
                                Box(Modifier.weight(1f).let { m -> if (expandFullCommand) m.heightIn(max = 124.dp).verticalScroll(rememberScrollState()) else m }) {
                                    Text(
                                        item.command,
                                        fontFamily = Mono,
                                        fontSize = 12.sp,
                                        lineHeight = 16.sp,
                                        color = G.codeInk,
                                        maxLines = if (expandFullCommand) Int.MAX_VALUE else 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (isLongCommand) {
                                    Text(
                                        if (expandFullCommand) "收起" else if (cmdLines.size > 1) "展开(${cmdLines.size}行)" else "展开",
                                        fontSize = 11.sp,
                                        color = G.codeAccent,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.clip(D.shape(4.dp)).clickable { expandFullCommand = !expandFullCommand }.padding(horizontal = 4.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item.cwd?.let { Text(it, fontFamily = Mono, fontSize = 11.sp, color = G.codeMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)) }
                            ?: Spacer(Modifier.weight(1f))
                        if (item.command.isNotBlank()) {
                            Row(
                                modifier = Modifier.clip(D.shape(4.dp)).clickable {
                                    scope.launch { clipboard.setClipEntry(ClipData.newPlainText("cmd", item.command).toClipEntry()); copiedLabel = "cmd" }
                                }.padding(horizontal = 6.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Icon(if (copiedLabel == "cmd") GaliaisIcons.Check else GaliaisIcons.Copy, contentDescription = null, tint = if (copiedLabel == "cmd") G.codeSuccess else G.codeMuted, modifier = Modifier.size(12.dp))
                                Text(if (copiedLabel == "cmd") "已复制" else "复制命令", fontSize = 11.sp, color = if (copiedLabel == "cmd") G.codeSuccess else G.codeMuted, maxLines = 1, softWrap = false)
                            }
                        }
                        if (item.output.isNotBlank()) {
                            Row(
                                modifier = Modifier.clip(D.shape(4.dp)).clickable {
                                    scope.launch { clipboard.setClipEntry(ClipData.newPlainText("output", item.output).toClipEntry()); copiedLabel = "out" }
                                }.padding(horizontal = 6.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Icon(if (copiedLabel == "out") GaliaisIcons.Check else GaliaisIcons.Copy, contentDescription = null, tint = if (copiedLabel == "out") G.codeSuccess else G.codeMuted, modifier = Modifier.size(12.dp))
                                Text(if (copiedLabel == "out") "已复制" else "复制输出", fontSize = 11.sp, color = if (copiedLabel == "out") G.codeSuccess else G.codeMuted, maxLines = 1, softWrap = false)
                            }
                        }
                    }
                    if (item.output.isNotEmpty()) {
                        SelectionContainer {
                            Text(
                                item.output.takeLast(20_000),
                                fontFamily = Mono,
                                fontSize = D.codeSize(12f),
                                lineHeight = D.codeSize(17f),
                                color = G.codeInk,
                                modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp)
                                    .verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()),
                            )
                        }
                    } else if (item.status == ItemStatus.RUNNING) {
                        Text("等待输出…", fontFamily = Mono, fontSize = 12.sp, color = G.codeMuted)
                    }
                }
            }
        }
    }
}

@Composable
private fun FileEditCard(item: TimelineItem.FileEdit) {
    val totals = remember(item.changes) {
        var a = 0; var r = 0
        for (c in item.changes) { val (ca, cr) = diffStats(c.diff); a += ca; r += cr }
        a to r
    }
    val names = item.changes.joinToString("，") { it.path.substringAfterLast('/') }
    ActivityCard(
        itemId = item.id,
        title = if (item.changes.size == 1) names else "${item.changes.size} 个文件 · $names",
        status = item.status,
        trailing = "+${totals.first} -${totals.second}",
        icon = if (item.changes.size == 1) fileDiffIcon(item.changes.first().kind) else GaliaisIcons.FilePen,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { InlineDiffList(item.changes) }
    }
}

@Composable
private fun DelegationCard(
    item: TimelineItem.Delegation,
    onOpenConversation: (ConversationKey) -> Unit,
    onCancelDelegation: (String) -> Unit,
) {
    val accent = agentAccent(item.target)
    val tint = agentTint(item.target)
    val startedAt = item.startedAtMs
    val ticking = item.status == ItemStatus.RUNNING && startedAt != null
    val sharedNowMs by rememberSharedSecondClockMs(active = ticking)
    val liveDurationMs: Long? = if (item.status == ItemStatus.RUNNING && startedAt != null) {
        (sharedNowMs - startedAt).coerceAtLeast(0L)
    } else {
        item.durationMs
    }
    var open by rememberSaveable(item.id) { mutableStateOf(item.status == ItemStatus.FAILED) }
    val heading = item.description?.takeIf { it.isNotBlank() }
        ?: item.task.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(60)
        ?: "子代理 · ${item.target.label}"
    val recallPreview = remember(item.result, item.status) {
        if (item.status == ItemStatus.COMPLETED || item.status == ItemStatus.FAILED) {
            extractDelegationRecallPreview(item.result)
        } else null
    }
    val borderColor = when {
        item.awaitingApproval && item.status == ItemStatus.RUNNING -> G.warning.copy(alpha = 0.68f)
        item.status == ItemStatus.FAILED -> G.danger.copy(alpha = 0.45f)
        item.status == ItemStatus.RUNNING -> accent.copy(alpha = 0.45f)
        else -> G.border
    }
    Surface(
        Modifier.fillMaxWidth(),
        shape = D.shape(10.dp),
        color = G.surface,
        border = BorderStroke(0.75.dp, borderColor),
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(interactionSource = null, indication = null, role = Role.Button) { open = !open },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (item.status == ItemStatus.RUNNING) PulsingDot(if (item.awaitingApproval) G.warning else accent, size = 6.dp)
                AgentAppIcon(engine = item.target, size = 15.dp)
                Text(
                    heading,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                    color = G.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TagPill(item.target.label, fg = accent, bg = tint)
                liveDurationMs?.let { dur ->
                    Text(
                        formatDelegationDuration(dur),
                        fontFamily = Mono,
                        fontSize = 10.5.sp,
                        color = G.inkSubtle,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                if (item.awaitingApproval && item.status == ItemStatus.RUNNING && item.child != null) {
                    TagPill("待审批 →", fg = G.warning, bg = G.warningTint, onClick = { onOpenConversation(item.child) })
                } else if (item.child != null) {
                    TagPill(if (item.status == ItemStatus.RUNNING) "查看" else "子会话", fg = G.inkMuted, bg = G.surfaceSubtle, border = G.border, onClick = { onOpenConversation(item.child) })
                }
                if (item.status == ItemStatus.FAILED) {
                    TagPill("失败", fg = G.danger, bg = G.dangerTint)
                } else if (item.status != ItemStatus.RUNNING) {
                    StatusMark(item.status)
                }
                AnimatedChevron(expanded = open, tint = G.inkSubtle, size = 12.dp)
            }

            if (item.status == ItemStatus.RUNNING) {
                val liveLine = buildList {
                    if (item.awaitingApproval) add("等待审批确认")
                    else item.liveActivity?.takeIf { it.isNotBlank() }?.let(::add)
                    if (item.toolCount > 0) add("工具 ${item.toolCount}")
                    if (item.fileEditCount > 0) add("文件 ${item.fileEditCount}")
                }.joinToString(" · ")
                if (liveLine.isNotBlank()) {
                    Text(
                        "↳ $liveLine",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (item.awaitingApproval) G.warning else G.inkMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else if (!open && recallPreview != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(D.shape(7.dp))
                        .background(G.surfaceSubtle)
                        .clickable(interactionSource = null, indication = null, role = Role.Button) { open = true }
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Text(
                        "↩ 召回",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (item.status == ItemStatus.FAILED) G.danger else accent,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        recallPreview,
                        style = MaterialTheme.typography.bodySmall,
                        color = G.ink,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            AnimatedExpandable(expanded = open) {
                Column(Modifier.padding(top = 2.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val metaChips = buildList {
                        item.model?.takeIf { it.isNotBlank() }?.let(::add)
                        item.effort?.takeIf { it.isNotBlank() }?.let { add(effortLabel(it)) }
                        if (item.inheritsParent) add("继承父会话")
                        if (item.resumed) add("续跑")
                        if (item.toolCount > 0) add("工具 ${item.toolCount}")
                        if (item.fileEditCount > 0) add("文件 ${item.fileEditCount}")
                    }
                    if (metaChips.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            metaChips.forEach { chip ->
                                TagPill(chip, fg = G.inkMuted, bg = G.surfaceSubtle, border = G.border)
                            }
                        }
                    }
                    if (item.task.isNotBlank()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(D.shape(7.dp))
                                .background(G.surfaceSubtle)
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text("任务指令", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle)
                            Text(item.task, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 6, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    item.result?.takeIf { it.isNotBlank() }?.let { res ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(D.shape(7.dp))
                                .background(G.surfaceSubtle)
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Text(
                                if (item.status == ItemStatus.FAILED) "失败输出" else "召回结果",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (item.status == ItemStatus.FAILED) G.danger else accent,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Markdown(res)
                        }
                    }
                    if (item.child != null || item.status == ItemStatus.RUNNING) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            item.child?.let { child ->
                                CompactActionButton(
                                    text = if (item.awaitingApproval && item.status == ItemStatus.RUNNING) "处理审批" else "进入子会话",
                                    primary = item.awaitingApproval && item.status == ItemStatus.RUNNING,
                                    tonal = !(item.awaitingApproval && item.status == ItemStatus.RUNNING),
                                    onClick = { onOpenConversation(child) },
                                )
                            }
                            if (item.status == ItemStatus.RUNNING) {
                                CompactActionButton(text = "取消委派", danger = true, onClick = { onCancelDelegation(item.id) })
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TerminalOutput(text: String, language: String? = null) {
    val palette = D.code
    val content = remember(text, language, palette) {
        val clipped = text.takeLast(20_000)
        if (language != null) SyntaxHighlight.highlight(clipped, language, palette) else null
    }
    SelectionContainer {
        Box(
            Modifier.fillMaxWidth().heightIn(max = 260.dp).clip(D.shape(8.dp)).background(G.codeBg)
                .verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(10.dp),
        ) {
            if (content != null) Text(content, fontFamily = Mono, fontSize = D.codeSize(12f), lineHeight = D.codeSize(17f))
            else Text(text.takeLast(20_000), fontFamily = Mono, fontSize = D.codeSize(12f), lineHeight = D.codeSize(17f), color = G.codeInk)
        }
    }
}

@Composable
fun StatusMark(status: ItemStatus) {
    when (status) {
        ItemStatus.RUNNING -> StatusGlyph(StatusVisual.RUNNING, G.warning, size = 15.dp)
        ItemStatus.COMPLETED -> StatusGlyph(StatusVisual.SUCCESS, G.success, size = 15.dp)
        ItemStatus.FAILED -> StatusGlyph(StatusVisual.DANGER, G.danger, size = 15.dp)
        ItemStatus.DECLINED -> StatusGlyph(StatusVisual.SKIPPED, G.inkSubtle, size = 15.dp)
    }
}

@Composable
private fun ActivityCard(
    itemId: String,
    title: String,
    status: ItemStatus,
    trailing: String?,
    icon: ImageVector? = null,
    content: @Composable () -> Unit,
) {
    var open by rememberSaveable(itemId) { mutableStateOf(false) }
    Surface(
        Modifier,
        shape = D.shape(12.dp),
        color = G.surface,
        border = BorderStroke(1.dp, G.border),
    ) {
        Column {
            Row(
                Modifier.clickable(interactionSource = null, indication = null, role = Role.Button) { open = !open }.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (icon != null) {
                    if (status == ItemStatus.RUNNING) PulsingDot(G.warning, size = 7.dp)
                    Icon(icon, contentDescription = null, tint = if (status == ItemStatus.FAILED) G.danger else G.inkMuted, modifier = Modifier.size(15.dp))
                } else {
                    StatusMark(status)
                }
                Text(
                    title,
                    fontFamily = Mono,
                    fontSize = 12.sp,
                    color = G.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                AnimatedChevron(expanded = open)
                trailing?.let { Text(it, fontFamily = Mono, fontSize = 12.sp, color = G.inkMuted) }
            }
            AnimatedExpandable(expanded = open) {
                Hairline()
                Column(Modifier.padding(12.dp)) { content() }
            }
        }
    }
}

@Composable
fun Collapsible(title: String, initiallyOpen: Boolean, content: @Composable () -> Unit) {
    var open by remember { mutableStateOf(initiallyOpen) }
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.clickable(interactionSource = null, indication = null, role = Role.Button) { open = !open }.padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(title, style = MaterialTheme.typography.labelMedium, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            AnimatedChevron(expanded = open, tint = G.inkMuted, size = 14.dp)
        }
        AnimatedExpandable(expanded = open) {
            Spacer(Modifier.height(4.dp))
            content()
        }
    }
}
