package com.galiais.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AgentManifest
import com.galiais.agent.engine.AgentProfile
import com.galiais.agent.engine.BuiltInAgents
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.ui.ds.solLazyListEdgeFade
import kotlinx.coroutines.launch

@Composable
fun AgentCloneStudioScreen(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onOpenConversation: (ConversationKey) -> Unit,
    onOpenLinuxEnvs: () -> Unit,
) {
    val settings by app.settings.state.collectAsState()
    val scope = rememberCoroutineScope()
    var createBaseId by remember { mutableStateOf<String?>(null) }
    var createSuiteMode by remember { mutableStateOf(false) }
    var editingProfile by remember { mutableStateOf<AgentProfile?>(null) }
    var deletingProfile by remember { mutableStateOf<AgentProfile?>(null) }

    val grouped = remember(settings.agentProfiles) {
        settings.agentProfiles.groupBy { it.groupName.ifBlank { "独立分身" } }
    }

    SubPageScaffold(
        title = "Agent 克隆分身",
        onBack = onBack,
        snackbar = snackbar,
        scrollable = false,
        contentPadding = PaddingValues(0.dp),
        actions = {
            IconButton(onClick = { createSuiteMode = false; createBaseId = "claude" }) {
                Icon(GaliaisIcons.Add, contentDescription = "新建克隆", tint = G.ink, modifier = Modifier.size(20.dp))
            }
        },
    ) {
        val listState = rememberLazyListState()
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().solLazyListEdgeFade(listState),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(D.space(10.dp)),
        ) {
            item(key = "base-header") {
                SectionHeader(title = "基础三 Agent") {
                    TagPill("只读基准", fg = G.success, bg = G.successTint)
                }
            }

            item(key = "base-card") {
                CrispCard(padding = PaddingValues(0.dp)) {
                    val cloneableBases = BuiltInAgents.ALL.filter { it.id in setOf("codex", "claude", "antigravity") }
                    cloneableBases.forEachIndexed { idx, base ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            AgentAppIcon(engine = base.engineKind, size = 24.dp)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(base.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                                Text(
                                    "默认基础层，克隆修改互不干扰",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = G.inkMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            CompactActionButton(
                                text = "克隆",
                                tonal = true,
                                icon = GaliaisIcons.Copy,
                                onClick = { createSuiteMode = false; createBaseId = base.id },
                            )
                        }
                        if (idx < cloneableBases.lastIndex) Hairline(Modifier.padding(start = 50.dp))
                    }
                }
            }

            item(key = "quick-actions") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = "克隆三 Agent 套装",
                        icon = GaliaisIcons.Layers,
                        onClick = { createSuiteMode = true; createBaseId = "claude" },
                        modifier = Modifier.weight(1f),
                    )
                    SecondaryPillButton(
                        text = "多 Linux",
                        icon = GaliaisIcons.Server,
                        onClick = onOpenLinuxEnvs,
                    )
                }
            }

            if (settings.agentProfiles.isEmpty()) {
                item(key = "empty-clones") {
                    EmptyStateView(
                        icon = GaliaisIcons.Bot,
                        title = "暂无克隆分身",
                        description = "克隆体的配置、扩展、凭据与会话均独立存放，删除时不留残留。",
                        actionLabel = "创建首个分身",
                        onAction = { createSuiteMode = false; createBaseId = "claude" },
                    )
                }
            } else {
                grouped.forEach { (group, profiles) ->
                    item(key = "grp-$group") {
                        SectionHeader(title = group) {
                            TagPill("${profiles.size} 个", fg = G.inkMuted, bg = G.surfaceSubtle)
                        }
                    }
                    items(profiles, key = { it.id }) { profile ->
                        val envName = settings.linuxEnvs.firstOrNull { it.id == profile.defaultLinuxEnvId }?.name ?: profile.defaultLinuxEnvId
                        val accent = Color(AgentManifest.parseAccentHex(profile.badgeColorHex, 0xFF4F46E5))
                        val metaLine = remember(profile, settings.providers) {
                            listOfNotNull(
                                profile.providerId?.let { pid -> settings.provider(pid)?.name ?: pid },
                                profile.model,
                                profile.effort,
                                if (profile.systemPromptPrefix.isNotBlank()) "自定义提示词" else null,
                            ).joinToString(" · ")
                        }
                        CrispCard(padding = PaddingValues(14.dp)) {
                            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    AgentAppIcon(engine = EngineKind.of(profile.baseEngineId), size = 22.dp)
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Box(Modifier.size(8.dp).clip(CircleShape).background(accent))
                                            Text(
                                                profile.name,
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                color = G.ink,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        Text(
                                            "${AgentProfile.baseEngineLabel(profile.baseEngineId)} · $envName",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = G.inkMuted,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    IconButton(onClick = { deletingProfile = profile }, modifier = Modifier.size(34.dp)) {
                                        Icon(GaliaisIcons.Trash, contentDescription = "删除分身", tint = G.danger, modifier = Modifier.size(17.dp))
                                    }
                                }
                                if (metaLine.isNotBlank()) {
                                    Text(
                                        metaLine,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = G.inkSubtle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    CompactActionButton(
                                        text = "配置与文件",
                                        icon = GaliaisIcons.Edit,
                                        onClick = { editingProfile = profile },
                                    )
                                    CompactActionButton(
                                        text = "新建会话",
                                        icon = GaliaisIcons.Comments,
                                        primary = true,
                                        onClick = {
                                            scope.launch {
                                                runCatching {
                                                    val key = app.conversations.create(EngineKind.of(profile.id), profile.defaultCwd)
                                                    app.settings.setConversationLinuxEnvId(key.route, profile.defaultLinuxEnvId)
                                                    onOpenConversation(key)
                                                }.onFailure { app.conversations.notify("启动会话失败：${it.message}") }
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
            item(key = "bottom-spacer") { Spacer(Modifier.height(24.dp)) }
        }
    }

    if (createBaseId != null) {
        CreateAgentCloneDialog(
            app = app,
            initialBaseEngineId = createBaseId!!,
            suiteModeInitial = createSuiteMode,
            onDismiss = { createBaseId = null },
            onCreated = { createBaseId = null },
        )
    }

    editingProfile?.let { prof ->
        AgentProfileEditorDialog(
            app = app,
            profile = prof,
            onDismiss = { editingProfile = null },
        )
    }

    deletingProfile?.let { prof ->
        GaliaisConfirmDialog(
            title = "删除「${prof.name}」",
            message = "将停止该分身的运行进程，并彻底删除其配置文件、扩展数据、会话记录与本地缓存。基础三 Agent 与其他分身不受影响。",
            confirmText = "确认删除",
            danger = true,
            onConfirm = {
                val id = prof.id
                deletingProfile = null
                scope.launch {
                    runCatching { app.agentProfiles.deleteProfile(id) }
                        .onFailure { app.conversations.notify("删除失败：${it.message}") }
                }
            },
            onDismiss = { deletingProfile = null },
        )
    }
}
