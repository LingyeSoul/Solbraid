package com.galiais.agent.island

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.MainActivity
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.Decision
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.ui.CompactActionButton
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.GaliaisTheme
import com.galiais.agent.ui.Hairline
import com.galiais.agent.ui.Markdown
import com.galiais.agent.ui.TagPill
import com.galiais.agent.ui.rememberSolbraidHaptics

/**
 * Android 系统悬浮气泡内嵌迷你工作窗（对标 ChatGPT `CodexRemoteBubbleActivity`）：
 * 切出 Solbraid 浏览文档或调试真机时，可随时展开气泡查看最新回复、一键通过/拒绝审批或追加指令。
 */
class AgentBubbleActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as GaliaisApplication
        val initialKey = extractKey(intent)
        setContent {
            val settings by app.settings.state.collectAsState()
            val dark = when (settings.theme.mode) {
                "dark" -> true
                "light" -> false
                else -> isSystemInDarkTheme()
            }
            GaliaisTheme(config = settings.theme, dark = dark) {
                AgentBubbleWorkbench(
                    app = app,
                    initialKey = initialKey,
                    onOpenMain = { targetKey ->
                        val openIntent = Intent(this, MainActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            targetKey?.let {
                                putExtra(DynamicIslandNotificationAdapter.EXTRA_OPEN_CONV_ENGINE, it.engine.id)
                                putExtra(DynamicIslandNotificationAdapter.EXTRA_OPEN_CONV_ID, it.id)
                            }
                        }
                        runCatching { startActivity(openIntent) }
                    },
                )
            }
        }
    }

    private fun extractKey(intent: Intent?): ConversationKey? {
        val eng = intent?.getStringExtra(AgentBubbleManager.EXTRA_BUBBLE_ENGINE)?.takeIf { it.isNotBlank() } ?: return null
        val cid = intent.getStringExtra(AgentBubbleManager.EXTRA_BUBBLE_CONV_ID)?.takeIf { it.isNotBlank() } ?: return null
        return ConversationKey(EngineKind.of(eng), cid)
    }
}

internal data class BubbleDrafts(
    val ownerKey: ConversationKey? = null,
    val texts: Map<ConversationKey, String> = emptyMap(),
) {
    fun displayedSession(suggestedKey: ConversationKey?): ConversationKey? = ownerKey ?: suggestedKey

    fun edit(key: ConversationKey, text: String): BubbleDrafts =
        copy(ownerKey = key, texts = if (text.isEmpty()) texts - key else texts + (key to text))

    fun textToSend(displayedSessionKey: ConversationKey): String? =
        if (ownerKey == displayedSessionKey) texts[displayedSessionKey]?.trim()?.takeIf { it.isNotEmpty() } else null
}

internal fun PendingRequest.supportsBubbleApproval(): Boolean = when (this) {
    is PendingRequest.CommandApproval, is PendingRequest.FileApproval,
    is PendingRequest.PermissionGrant, is PendingRequest.Delegation -> true
    is PendingRequest.ToolApproval -> permissionOptions.isEmpty() || engine.isCodexFamily || engine.isClaudeFamily
    is PendingRequest.UserInput, is PendingRequest.Elicitation -> false
}

@Composable
private fun AgentBubbleWorkbench(
    app: GaliaisApplication,
    initialKey: ConversationKey?,
    onOpenMain: (ConversationKey?) -> Unit,
) {
    val haptics = rememberSolbraidHaptics()
    val convMap by app.conversations.conversations.collectAsState()
    val requests by app.conversations.requests.collectAsState()
    val islandState by app.dynamicIsland.state.collectAsState()
    var drafts by remember { mutableStateOf(BubbleDrafts()) }

    val suggestedKey = remember(initialKey, islandState.conversationKey, convMap, requests) {
        requests.firstOrNull()?.conversation
            ?: islandState.conversationKey?.takeIf { it in convMap }
            ?: initialKey?.takeIf { it in convMap }
            ?: convMap.values.firstOrNull { it.running }?.summary?.key
            ?: convMap.values.maxByOrNull { it.summary.updatedAt }?.summary?.key
    }
    val targetKey = drafts.displayedSession(suggestedKey)
    val conv = convMap[targetKey]
    val draft = drafts.texts[targetKey].orEmpty()
    val pendingForConv = requests.firstOrNull { it.conversation == targetKey }
    val otherRequest = requests.firstOrNull { it.conversation != targetKey }
    val latestReply = remember(conv?.items) {
        conv?.items?.lastOrNull { it is TimelineItem.AgentMessage } as? TimelineItem.AgentMessage
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(G.canvas)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        // 顶部极简标题栏
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(G.surface)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    conv?.summary?.title?.ifBlank { "Solbraid Agent" } ?: targetKey?.id ?: "Solbraid 气泡工作台",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = G.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    buildString {
                        append(targetKey?.engine?.label ?: "待命")
                        if (conv?.running == true) append(" · 运行中")
                        else if (pendingForConv != null) append(" · 等待审批")
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (pendingForConv != null) G.warning else G.inkMuted,
                    maxLines = 1,
                )
            }
            CompactActionButton(text = "主界面", tonal = true, onClick = {
                haptics.clockTick()
                onOpenMain(targetKey)
            })
        }
        Hairline()

        if (otherRequest != null) {
            val otherKey = otherRequest.conversation
            val title = convMap[otherKey]?.summary?.title ?: otherKey?.id ?: otherRequest.engine.label
            TagPill(text = "待处理 · $title · ${otherRequest.title}", fg = G.warning, bg = G.warningTint, onClick = {
                if (otherKey == null) onOpenMain(null) else drafts = drafts.copy(ownerKey = otherKey)
            })
        }

        // 主内容滚动区（待审批快捷卡 + 最新回复预览）
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            drafts.texts.keys.filter { it != targetKey }.forEach { key ->
                CompactActionButton(text = "继续草稿 · ${convMap[key]?.summary?.title ?: key.id}", tonal = true, onClick = {
                    drafts = drafts.copy(ownerKey = key)
                })
            }
            if (pendingForConv != null) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = D.shape(12.dp),
                    color = G.warningTint,
                    border = BorderStroke(1.dp, G.warning.copy(alpha = 0.42f)),
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "待确认操作（${pendingForConv.engine.label}）",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = G.warning,
                        )
                        Text(
                            pendingForConv.summaryText(),
                            style = MaterialTheme.typography.bodySmall,
                            color = G.ink,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!pendingForConv.supportsBubbleApproval()) {
                            CompactActionButton(text = "打开会话回答", tonal = true, onClick = {
                                onOpenMain(pendingForConv.conversation)
                            })
                        } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TagPill(
                                text = "允许一次",
                                fg = G.onSuccess,
                                bg = G.success,
                                onClick = {
                                    haptics.confirm()
                                    app.conversations.resolve(pendingForConv, Decision.Allow)
                                },
                            )
                            TagPill(
                                text = "拒绝",
                                fg = G.onDanger,
                                bg = G.danger,
                                onClick = {
                                    haptics.reject()
                                    app.conversations.resolve(pendingForConv, Decision.Deny())
                                },
                            )
                        }
                    }
                }
            }

            if (latestReply != null && latestReply.text.isNotBlank()) {
                Markdown(
                    text = latestReply.text.takeLast(2400),
                    compact = true,
                    sourceItemId = "bubble:${latestReply.id}",
                    streaming = latestReply.streaming,
                )
            } else {
                Text(
                    islandState.subtitle.takeIf { islandState.conversationKey == targetKey }.orEmpty().ifBlank { "当前暂无进行中的回复，可在下方直接向 Agent 发送追问，或点击右上角回到主界面。" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = G.inkMuted,
                )
            }
        }

        // 底部精简追问栏
        Hairline()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(G.surface)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(18.dp))
                    .background(G.surfaceSubtle)
                    .padding(horizontal = 12.dp, vertical = 9.dp),
            ) {
                if (draft.isEmpty()) {
                    Text(
                        if (targetKey == null) "请先在主界面打开会话" else "向 Agent 追问或补充指示…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = G.inkSubtle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                key(targetKey) {
                    BasicTextField(
                        value = draft,
                        onValueChange = { text -> if (targetKey != null) drafts = drafts.edit(targetKey, text) },
                        enabled = targetKey != null,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = G.ink),
                        cursorBrush = SolidColor(G.accent),
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth().onFocusChanged { focus ->
                            if (focus.isFocused && targetKey != null) drafts = drafts.copy(ownerKey = targetKey)
                        },
                    )
                }
            }
            val isRunning = conv?.running == true
            val canSend = conv != null && targetKey != null && drafts.textToSend(targetKey) != null
            if (targetKey != null && isRunning && !canSend) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(G.danger)
                        .clickable {
                            haptics.reject()
                            app.conversations.interrupt(targetKey)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(GaliaisIcons.Stop, contentDescription = "中断", tint = G.onDanger, modifier = Modifier.size(14.dp))
                }
            } else if (targetKey != null && canSend) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(G.accent)
                        .clickable {
                            val text = drafts.textToSend(targetKey) ?: return@clickable
                            val session = app.conversations.conversations.value[targetKey] ?: return@clickable
                            val activeTurn = session.activeTurnId
                            haptics.confirm()
                            if (session.running && activeTurn != null) {
                                app.conversations.steer(targetKey, activeTurn, text, emptyList())
                            } else {
                                app.conversations.send(targetKey, text, emptyList())
                            }
                            drafts = drafts.copy(ownerKey = null, texts = drafts.texts - targetKey)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(GaliaisIcons.ArrowUp, contentDescription = "发送", tint = G.onAccent, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

private fun PendingRequest.summaryText(): String = when (this) {
    is PendingRequest.CommandApproval -> command.ifBlank { reason ?: title }
    is PendingRequest.FileApproval -> reason?.takeIf { it.isNotBlank() } ?: title
    is PendingRequest.ToolApproval -> description?.takeIf { it.isNotBlank() } ?: reason?.takeIf { it.isNotBlank() } ?: title
    is PendingRequest.UserInput -> questions.firstOrNull()?.text ?: title
    is PendingRequest.Delegation -> "${target.label}：${task.take(120)}"
    is PendingRequest.Elicitation -> message.ifBlank { serverName ?: title }
    is PendingRequest.PermissionGrant -> reason?.takeIf { it.isNotBlank() } ?: title
}
