package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.ui.ds.solLazyListEdgeFade
import kotlinx.coroutines.launch

@Composable
fun LinuxEnvManagerScreen(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onOpenDetail: (String) -> Unit,
    onOpenEnvTerminal: (String) -> Unit,
    onOpenAgentClones: () -> Unit,
) {
    val settings by app.settings.state.collectAsState()
    val envStates by app.linuxEnvs.states.collectAsState()
    val activeTask by app.linuxEnvs.activeTask.collectAsState()
    val scope = rememberCoroutineScope()
    var showCreate by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { app.linuxEnvs.refreshAllStates() }

    SubPageScaffold(
        title = "多 Linux 环境",
        onBack = onBack,
        snackbar = snackbar,
        loading = !activeTask.isNullOrBlank(),
        scrollable = false,
        contentPadding = PaddingValues(0.dp),
        actions = {
            IconButton(onClick = { app.linuxEnvs.refreshAllStates() }) {
                Icon(GaliaisIcons.Refresh, contentDescription = "刷新状态", tint = G.ink, modifier = Modifier.size(19.dp))
            }
            IconButton(onClick = { showCreate = true }) {
                Icon(GaliaisIcons.Add, contentDescription = "新建环境", tint = G.ink, modifier = Modifier.size(20.dp))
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
            if (!activeTask.isNullOrBlank()) {
                item(key = "active-task") {
                    CrispCard(background = G.accentContainer.copy(alpha = 0.45f), borderColor = G.accent.copy(alpha = 0.5f)) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(activeTask!!, style = MaterialTheme.typography.titleSmall, color = G.ink)
                            GaliaisProgressBar(thin = false)
                        }
                    }
                }
            }

            item(key = "top-actions") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = "新建发行版环境",
                        icon = GaliaisIcons.Add,
                        onClick = { showCreate = true },
                        modifier = Modifier.weight(1f),
                    )
                    SecondaryPillButton(
                        text = "Agent 克隆",
                        icon = GaliaisIcons.Copy,
                        onClick = onOpenAgentClones,
                    )
                }
            }

            item(key = "list-header") {
                SectionHeader(title = "已配置环境") {
                    TagPill("${settings.linuxEnvs.size} 个", fg = G.inkMuted, bg = G.surfaceSubtle)
                }
            }

            items(settings.linuxEnvs, key = { it.id }) { env ->
                val st = envStates[env.id]
                val phase = st?.phase ?: "stopped"
                val (statusLabel, statusVisual, statusColor, statusBg) = when (phase) {
                    "running" -> Quad("运行中", StatusVisual.SUCCESS, G.success, G.successTint)
                    "installing" -> Quad("安装中", StatusVisual.RUNNING, G.accent, G.accentContainer)
                    "starting" -> Quad("启动中", StatusVisual.RUNNING, G.accent, G.accentContainer)
                    "error" -> Quad("异常", StatusVisual.DANGER, G.danger, G.dangerTint)
                    else -> Quad("已停止", StatusVisual.STOPPED, G.inkMuted, G.surfaceSubtle)
                }
                val backendLabel = if (env.backend == RUNTIME_MODE_PROOT) "PRoot" else "Root"
                CrispCard(
                    onClick = { onOpenDetail(env.id) },
                    borderColor = if (env.isDefault) G.accent.copy(alpha = 0.45f) else G.border,
                    padding = PaddingValues(14.dp),
                ) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        env.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = G.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (env.isDefault) {
                                        TagPill("默认", fg = G.accent, bg = G.accentContainer)
                                    }
                                }
                                Text(
                                    "${env.distroLabel} · $backendLabel · ${formatEnvSize(st?.diskBytes ?: 0L)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = G.inkMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                StatusGlyph(visual = statusVisual, color = statusColor, size = 13.dp)
                                TagPill(statusLabel, fg = statusColor, bg = statusBg)
                            }
                        }

                        st?.progressMessage?.takeIf { it.isNotBlank() }?.let { msg ->
                            Text(msg, style = MaterialTheme.typography.bodySmall, color = G.accent)
                        }
                        st?.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                            Text(err, style = MaterialTheme.typography.bodySmall, color = G.danger)
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CompactActionButton(
                                text = if (phase == "running") "停止" else "启动",
                                icon = if (phase == "running") GaliaisIcons.Stop else GaliaisIcons.Play,
                                onClick = {
                                    scope.launch {
                                        runCatching {
                                            if (phase == "running") app.linuxEnvs.stopEnv(env.id) else app.linuxEnvs.startEnv(env.id)
                                        }.onFailure { app.conversations.notify("操作失败：${it.message}") }
                                    }
                                },
                            )
                            CompactActionButton(
                                text = "终端",
                                icon = GaliaisIcons.Terminal,
                                onClick = { onOpenEnvTerminal(env.id) },
                            )
                            CompactActionButton(
                                text = "管理",
                                icon = GaliaisIcons.Gear,
                                tonal = true,
                                onClick = { onOpenDetail(env.id) },
                            )
                        }
                    }
                }
            }
            item(key = "bottom-spacer") { Spacer(Modifier.height(24.dp)) }
        }
    }

    if (showCreate) {
        LinuxEnvCreateDialog(
            app = app,
            onDismiss = { showCreate = false },
            onCreated = { id ->
                showCreate = false
                onOpenDetail(id)
            },
        )
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
