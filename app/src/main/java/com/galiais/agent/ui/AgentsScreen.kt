package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.ui.ds.solVerticalScrollFade
import com.galiais.agent.engine.AgentManifest
import com.galiais.agent.engine.AgentRuntimeStatus
import kotlinx.coroutines.launch

@Composable
fun AgentsScreen(
    app: GaliaisApplication,
    modifier: Modifier,
    snackbar: SnackbarHostState? = null,
    onOpenAgent: (String) -> Unit,
    onOpenDesktopConnect: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null,
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val settings by app.settings.state.collectAsState()
    val statuses by app.conversations.hub.statuses.collectAsState()
    val cliStates by app.conversations.cliUpdates.states.collectAsState()
    val remoteState by app.remoteConnections.state.collectAsState()
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    var showAcceleration by remember { mutableStateOf(false) }
    var showWebSearch by remember { mutableStateOf(false) }

    LaunchedEffect(runtime.ready) {
        if (runtime.ready && statuses.isEmpty()) {
            refreshing = true
            try {
                app.conversations.hub.configureAndProbe()
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (e: Exception) {
                app.conversations.notify("初始化 Agent 状态失败：${e.message}")
            } finally {
                refreshing = false
            }
        }
    }

    val installedAgents = AgentCatalog.all()
    val headerActions: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {
        CompactActionButton(
            text = "检查更新",
            enabled = runtime.ready,
            onClick = { app.conversations.cliUpdates.check() },
        )
        IconButton(
            enabled = runtime.ready && !refreshing,
            modifier = Modifier.size(38.dp),
            onClick = {
                scope.launch {
                    refreshing = true
                    try { app.conversations.hub.refreshStatuses() }
                    catch (e: Exception) { app.conversations.notify("刷新 Agent 状态失败：${e.message}") }
                    finally { refreshing = false }
                }
            },
        ) {
            Icon(GaliaisIcons.Refresh, contentDescription = "刷新 Agent 状态", tint = if (runtime.ready && !refreshing) G.inkMuted else G.inkSubtle, modifier = Modifier.size(19.dp))
        }
    }

    val bodyContent: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit = {
        if (!runtime.ready) {
            CrispCard(background = G.surfaceSubtle, padding = PaddingValues(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("本地运行环境未就绪", style = MaterialTheme.typography.titleSmall, color = G.ink)
                        Text("启动后可安装并运行 Codex、Claude Code、Antigravity、OpenCode、Pi 与 OMP。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    }
                    PrimaryPillButton("启动", onClick = app.runtime::start, enabled = runtime.bound && !runtime.busy)
                }
            }
        }

        if (onOpenDesktopConnect != null) {
            val activeCnt = remoteState.activeByEngine.size
            CrispCard(onClick = onOpenDesktopConnect, padding = PaddingValues(D.space(12.dp))) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(D.shape(10.dp))
                            .background(if (activeCnt > 0) G.successTint else G.accentContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            GaliaisIcons.QrCode,
                            contentDescription = null,
                            tint = if (activeCnt > 0) G.success else G.accent,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("连接电脑桌面端", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                            if (activeCnt > 0) {
                                TagPill("已连 $activeCnt 台", fg = G.success, bg = G.successTint)
                            }
                        }
                        Text("扫码或同账号直连电脑版 Codex / Claude / Antigravity", style = MaterialTheme.typography.labelSmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    Icon(GaliaisIcons.ChevronRight, contentDescription = null, tint = G.inkSubtle, modifier = Modifier.size(16.dp))
                }
            }
        }

        SectionHeader(
            title = "编码 Agent（${installedAgents.size}）",
            trailing = {
                CompactActionButton("网页搜索", onClick = { showWebSearch = true })
                CompactActionButton("镜像与代理", onClick = { showAcceleration = true })
            },
        )
        CrispCard(padding = PaddingValues(0.dp)) {
            installedAgents.forEachIndexed { idx, agent ->
                val status = statuses[agent.id]
                val cliStateId = agent.baseEngineId ?: agent.id
                val cliVer = cliStates[cliStateId]?.currentVersion?.takeIf { it.isNotBlank() }
                val cliInstalled = cliStates[cliStateId]?.installedVersion?.isNotBlank() == true
                val provName = settings.provider(settings.defaultProviderIdFor(agent.engineKind))?.name
                val modelName = settings.defaultModelFor(agent.engineKind)
                InstalledAgentRow(
                    app = app,
                    manifest = agent,
                    status = status,
                    cliInstalled = cliInstalled,
                    versionFallback = cliVer,
                    runtimeReady = runtime.ready,
                    providerSummary = buildString {
                        append(provName ?: when (agent.id) {
                            "codex" -> "OpenAI 官方"
                            "claude" -> "Anthropic 官方"
                            "antigravity" -> "Google 官方"
                            "pi" -> "Pi / 多服务商"
                            else -> "Agent 自带配置"
                        })
                        if (!modelName.isNullOrBlank()) append(" · $modelName")
                    },
                    onOpenDetail = { onOpenAgent(agent.id) },
                )
                if (idx < installedAgents.lastIndex) {
                    Hairline(Modifier.padding(start = 66.dp))
                }
            }
        }

        Spacer(Modifier.height(16.dp + LocalFloatingNavBottomInset.current))
    }

    if (onBack != null) {
        SubPageScaffold(
            title = "Agent 管理",
            onBack = onBack,
            snackbar = snackbar,
            loading = refreshing,
            actions = headerActions,
            content = bodyContent,
        )
    } else {
        Column(modifier.fillMaxSize().galiaisCanvasBackground()) {
            GaliaisTopBar(
                title = "Agent 管理",
                subtitle = "所有 Agent 均在应用内下载安装",
                loading = refreshing,
                actions = headerActions,
            )
            val scrollState = rememberScrollState()
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .solVerticalScrollFade(scrollState)
                    .verticalScroll(scrollState)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(D.space(10.dp)),
                content = bodyContent,
            )
        }
    }

    if (showAcceleration) {
        DownloadAccelerationSheet(app = app, onDismiss = { showAcceleration = false })
    }
    if (showWebSearch) {
        WebSearchProxySheet(app = app, onDismiss = { showWebSearch = false })
    }
}

@Composable
private fun InstalledAgentRow(
    app: GaliaisApplication,
    manifest: AgentManifest,
    status: AgentRuntimeStatus?,
    cliInstalled: Boolean,
    versionFallback: String?,
    runtimeReady: Boolean,
    providerSummary: String,
    onOpenDetail: () -> Unit,
) {
    val accent = agentAccent(manifest.engineKind)
    val tint = agentTint(manifest.engineKind)
    val available = status?.installed == true || cliInstalled || manifest.preinstalled
    val stateLabel = when {
        !available -> "未安装"
        !runtimeReady -> "待启动"
        status?.installing == true -> "安装中…"
        status?.error != null -> "启动失败"
        status?.running == true -> "运行中"
        manifest.protocol.isNative || manifest.id == "antigravity" -> "已就绪"
        else -> "已就绪"
    }
    val stateFg = when {
        status?.error != null -> G.danger
        status?.installing == true -> G.warning
        runtimeReady && available -> G.success
        else -> G.inkMuted
    }
    val stateBg = when {
        status?.error != null -> G.dangerTint
        status?.installing == true -> G.warningTint
        runtimeReady && available -> G.successTint
        else -> G.surfaceSubtle
    }
    val versionStr = (status?.version?.takeIf { it.isNotBlank() } ?: versionFallback)?.take(28)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenDetail)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            AgentAppIcon(engine = manifest.engineKind, size = 40.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        manifest.name,
                        style = MaterialTheme.typography.titleSmall,
                        color = G.ink,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    TagPill(
                        stateLabel,
                        fg = stateFg,
                        bg = stateBg,
                    )
                }
                Text(providerSummary, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(GaliaisIcons.ChevronRight, contentDescription = null, tint = G.inkSubtle, modifier = Modifier.size(16.dp))
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            TagPill(if (manifest.id == "antigravity") "Antigravity 原生" else manifest.protocol.badge, fg = accent, bg = tint)
            versionStr?.let { TagPill(it, fg = G.inkMuted, bg = G.surfaceSubtle) }
        }
        status?.let { AgentInstallProgressView(it) }
        (status?.installError ?: status?.error)?.let {
            Text(it.lineSequence().first(), style = MaterialTheme.typography.bodySmall, color = G.danger)
        }
        if (manifest.preinstalled) {
            CliUpdateControls(app, manifest.id, showCheck = false, showVersionLine = false, onlyWhenActionable = true)
        }
    }
}

