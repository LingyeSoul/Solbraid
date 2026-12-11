package com.galiais.agent.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.DiscoveredDesktopItem
import com.galiais.agent.engine.EngineDiscoveryState
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ParsedRemoteQr
import com.galiais.agent.engine.RemoteControlDaemonState
import com.galiais.agent.engine.RemoteEndpointConfig
import com.galiais.agent.engine.RemoteEndpointKind
import com.galiais.agent.engine.RemoteQrParser
import kotlinx.coroutines.launch

/** 独立「连接电脑桌面端」页面（从 设置 / Agent 管理 直达）。 */
@Composable
fun DesktopConnectScreen(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onNavigateAgent: (String) -> Unit,
    onOpenComputerUse: () -> Unit = {},
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val settings by app.settings.state.collectAsState()
    val state by app.remoteConnections.state.collectAsState()
    val scope = rememberCoroutineScope()
    SubPageScaffold(
        title = "连接电脑桌面端",
        onBack = onBack,
        snackbar = snackbar,
        loading = state.loading || state.discovery.loading,
        actions = {
            IconButton(
                enabled = runtime.ready && !state.discovery.loading,
                modifier = Modifier.size(38.dp),
                onClick = { scope.launch { app.remoteConnections.discoverDesktops() } },
            ) {
                Icon(
                    GaliaisIcons.Refresh,
                    contentDescription = "刷新同账号桌面",
                    tint = if (runtime.ready && !state.discovery.loading) G.inkMuted else G.inkSubtle,
                    modifier = Modifier.size(18.dp),
                )
            }
        },
    ) {
        if (!runtime.ready) {
            CrispCard(background = G.surfaceSubtle, padding = PaddingValues(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("本地运行环境未启动", style = MaterialTheme.typography.titleSmall, color = G.ink)
                        Text("启动后即可扫码或同账号连接电脑端 Codex、Claude 与 Antigravity。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    }
                    PrimaryPillButton("启动", onClick = app.runtime::start, enabled = runtime.bound && !runtime.busy)
                }
            }
        }
        RemoteConnectionsPanel(
            app = app,
            defaultCwd = settings.defaultCwd,
            runtimeReady = runtime.ready,
            onNavigateAgent = onNavigateAgent,
            onOpenComputerUse = onOpenComputerUse,
        )
        Spacer(Modifier.height(16.dp))
    }
}

/**
 * 手机连电脑桌面端主控面板：
 * 1) 顶部聚焦操作卡：全宽实心「扫码连接电脑桌面」主按钮 + 等宽均衡副操作行（零孤立换行）
 * 2) 同账号桌面发现：三引擎分组单卡 + 缩进细分隔线 + 柔和主次按钮层级 + 顺滑展开命令指引
 * 3) 已保存桌面端点：精致空态或一键切换本机/桌面卡片
 * 4) 折叠区：反向远控本机（电脑连手机，平滑展开 + 可扫二维码）
 */
@Composable
fun RemoteConnectionsPanel(
    app: GaliaisApplication,
    defaultCwd: String,
    runtimeReady: Boolean,
    onNavigateAgent: ((String) -> Unit)? = null,
    onOpenComputerUse: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val state by app.remoteConnections.state.collectAsState()
    val sshHosts by app.envSsh.sshHosts.collectAsState()
    val scope = rememberCoroutineScope()

    var showScanner by remember { mutableStateOf(false) }
    var showAddDialog by remember { mutableStateOf(false) }
    var draftEndpoint by remember { mutableStateOf<RemoteEndpointConfig?>(null) }
    var showSshQuickDialog by remember { mutableStateOf(false) }
    var pendingWebAction by remember { mutableStateOf<ParsedRemoteQr.OpenWeb?>(null) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var showReverseDaemons by remember { mutableStateOf(false) }

    LaunchedEffect(runtimeReady) {
        if (runtimeReady) {
            app.remoteConnections.refresh()
            if (state.discovery.refreshedAt == 0L) {
                app.remoteConnections.discoverDesktops()
            }
        }
    }

    fun openExternalUrl(url: String) {
        runCatching {
            require(RemoteQrParser.officialWebService(url) != null) { "远控地址未通过官方域名与路径校验" }
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.onFailure {
            app.conversations.notify("打开浏览器失败：${it.message}")
        }
    }

    fun copyCommand(cmd: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("desktop-command", cmd))
        app.conversations.notify("已复制命令")
    }

    Column(verticalArrangement = Arrangement.spacedBy(D.space(12.dp))) {
        // 顶部主操作卡：全宽 Hero 主 CTA + 等宽均衡副按钮行
        CrispCard(background = G.surface, padding = PaddingValues(14.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("手机连电脑桌面端", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                    Text(
                        "扫码或复用同账号连接电脑版 Claude Code、Codex 与 Antigravity，自动屏蔽本机高危工具。",
                        style = MaterialTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                }
                PrimaryPillButton(
                    text = "扫码连接电脑桌面",
                    icon = GaliaisIcons.QrCode,
                    solid = true,
                    enabled = runtimeReady,
                    onClick = { showScanner = true },
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SecondaryPillButton(
                        text = if (state.discovery.loading) "发现中…" else "刷新同账号",
                        enabled = runtimeReady && !state.discovery.loading,
                        onClick = { scope.launch { app.remoteConnections.discoverDesktops() } },
                        modifier = Modifier.weight(1f),
                    )
                    if (sshHosts.isNotEmpty()) {
                        SecondaryPillButton(
                            text = "SSH 快连",
                            enabled = runtimeReady,
                            onClick = { showSshQuickDialog = true },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    SecondaryPillButton(
                        text = "手动添加",
                        enabled = runtimeReady,
                        onClick = {
                            draftEndpoint = null
                            showAddDialog = true
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                if (state.tampered) {
                    Text(
                        "安全告警：远端端点策略 HMAC 验签失败，已按 Fail-Closed 保护，请重新保存端点。",
                        style = MaterialTheme.typography.labelSmall,
                        color = G.danger,
                    )
                }
            }
        }

        // Section 1: 同账号桌面发现（三大引擎统一分组卡，与设置页视觉语言对齐）
        SectionLabel("同账号桌面发现")
        CrispCard(background = G.surface, padding = PaddingValues(0.dp)) {
            val engineSpecs = remember {
                listOf(
                    Triple("claude", "Claude Code", EngineKind.CLAUDE),
                    Triple("codex", "Codex", EngineKind.CODEX),
                    Triple("antigravity", "Antigravity", EngineKind.of("antigravity")),
                )
            }
            engineSpecs.forEachIndexed { idx, (engId, title, engineKind) ->
                val disc = state.discovery.forEngine(engId)
                val activeEp = state.activeEndpointFor(engId)
                EngineDiscoveryRow(
                    engId = engId,
                    title = title,
                    engineKind = engineKind,
                    discovery = disc,
                    activeEndpoint = activeEp,
                    runtimeReady = runtimeReady,
                    busyId = busyId,
                    onLogin = onNavigateAgent?.let { nav -> { nav(engId) } },
                    onCopySetup = ::copyCommand,
                    onConnectItem = { item ->
                        scope.launch {
                            busyId = item.id
                            runCatching { app.remoteConnections.connectDiscovered(item) }
                                .onFailure { app.conversations.notify("连接失败：${it.message}") }
                            busyId = null
                        }
                    },
                    onOpenWeb = ::openExternalUrl,
                    onDisconnectActive = {
                        scope.launch {
                            busyId = activeEp?.id
                            runCatching { app.remoteConnections.setActive(engId, null) }
                                .onFailure { app.conversations.notify("切回本机失败：${it.message}") }
                            busyId = null
                        }
                    },
                )
                if (idx < engineSpecs.lastIndex) {
                    Hairline(Modifier.padding(start = 62.dp))
                }
            }
        }

        // Section 2: 已保存桌面端点
        SectionLabel("已保存桌面端点（${state.endpoints.size}）")
        if (state.endpoints.isEmpty()) {
            CrispCard(background = G.surface, padding = PaddingValues(horizontal = 14.dp, vertical = 14.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(D.shape(10.dp))
                            .background(G.surfaceSubtle),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(GaliaisIcons.Monitor, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(18.dp))
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("暂未保存桌面端点", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = G.ink)
                        Text(
                            "可通过扫码、同账号连接或手动添加导入。",
                            style = MaterialTheme.typography.labelSmall,
                            color = G.inkMuted,
                        )
                    }
                }
            }
        } else {
            state.endpoints.forEach { ep ->
                val isActive = state.activeByEngine[ep.engine] == ep.id
                SavedEndpointCard(
                    ep = ep,
                    isActive = isActive,
                    runtimeReady = runtimeReady,
                    busyId = busyId,
                    onToggleActive = {
                        scope.launch {
                            busyId = ep.id
                            runCatching {
                                app.remoteConnections.setActive(ep.engine, if (isActive) null else ep.id)
                            }.onFailure { app.conversations.notify("切换失败：${it.message}") }
                            busyId = null
                        }
                    },
                    onTest = {
                        scope.launch {
                            busyId = ep.id
                            runCatching {
                                val detail = app.remoteConnections.testEndpoint(ep.id)
                                app.conversations.notify(detail)
                            }.onFailure { app.conversations.notify("探测失败：${it.message}") }
                            busyId = null
                        }
                    },
                    onOpenWeb = ep.webUrl.takeIf { RemoteQrParser.officialWebService(it) == ep.engine }?.let { u -> { openExternalUrl(u) } },
                    onDelete = {
                        scope.launch {
                            runCatching { app.remoteConnections.remove(ep.id) }
                                .onFailure { app.conversations.notify("删除失败：${it.message}") }
                        }
                    },
                )
            }
        }

        // Section 3: 折叠区 — 高级：反向远控本机（电脑连手机）
        ReverseRemoteControlSection(
            expanded = showReverseDaemons,
            onToggleExpand = { showReverseDaemons = !showReverseDaemons },
            claudeDaemon = state.claudeRemoteControl,
            antigravityDaemon = state.antigravityRemoteControl,
            runtimeReady = runtimeReady,
            onToggleDaemon = { engine, start ->
                scope.launch {
                    runCatching {
                        if (start) app.remoteConnections.startRemoteControl(engine, defaultCwd)
                        else app.remoteConnections.stopRemoteControl(engine)
                    }.onFailure { app.conversations.notify("操作失败：${it.message}") }
                }
            },
        )
    }

    if (showScanner) {
        QrScannerDialog(
            onDismiss = { showScanner = false },
            onScanned = { raw ->
                showScanner = false
                runCatching { RemoteQrParser.parse(raw) }
                    .onSuccess { parsed ->
                        when (parsed) {
                            is ParsedRemoteQr.UpsertEndpoint -> {
                                draftEndpoint = parsed.endpoint
                                showAddDialog = true
                            }
                            is ParsedRemoteQr.OpenWeb -> pendingWebAction = parsed
                            is ParsedRemoteQr.PcAgentHint -> {
                                app.conversations.notify(parsed.detail)
                                onOpenComputerUse?.invoke()
                            }
                        }
                    }
                    .onFailure { app.conversations.notify(it.message ?: "无法识别该二维码") }
            },
        )
    }

    if (showAddDialog) {
        AddRemoteEndpointDialog(
            initial = draftEndpoint,
            onDismiss = { showAddDialog = false; draftEndpoint = null },
            onSave = { cfg, active ->
                showAddDialog = false
                draftEndpoint = null
                scope.launch {
                    runCatching { app.remoteConnections.upsert(cfg, setActive = active) }
                        .onFailure { app.conversations.notify("连接失败：${it.message}") }
                }
            },
        )
    }

    if (showSshQuickDialog) {
        QuickSshDesktopDialog(
            hosts = sshHosts,
            onDismiss = { showSshQuickDialog = false },
            onCreate = { cfg ->
                showSshQuickDialog = false
                scope.launch {
                    runCatching { app.remoteConnections.upsert(cfg, setActive = true) }
                        .onFailure { app.conversations.notify("连接失败：${it.message}") }
                }
            },
        )
    }

    pendingWebAction?.let { webAction ->
        QrParsedActionDialog(
            parsed = webAction,
            onDismiss = { pendingWebAction = null },
            onOpenBrowser = { url ->
                pendingWebAction = null
                openExternalUrl(url)
            },
        )
    }
}

@Composable
private fun EngineDiscoveryRow(
    engId: String,
    title: String,
    engineKind: EngineKind,
    discovery: EngineDiscoveryState,
    activeEndpoint: RemoteEndpointConfig?,
    runtimeReady: Boolean,
    busyId: String?,
    onLogin: (() -> Unit)?,
    onCopySetup: (String) -> Unit,
    onConnectItem: (DiscoveredDesktopItem) -> Unit,
    onOpenWeb: (String) -> Unit,
    onDisconnectActive: () -> Unit,
) {
    var showGuide by remember { mutableStateOf(false) }
    val accent = agentAccent(engineKind)
    val tint = agentTint(engineKind)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AgentAppIcon(engine = engineKind, size = 36.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = G.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (activeEndpoint != null) {
                        TagPill("已连桌面", fg = G.success, bg = G.successTint)
                    } else if (discovery.loggedIn) {
                        TagPill(
                            if (discovery.expired) "待刷新" else "已登录",
                            fg = if (discovery.expired) G.warning else accent,
                            bg = if (discovery.expired) G.warningTint else tint,
                        )
                    } else {
                        TagPill("未登录", fg = G.inkMuted, bg = G.surfaceSubtle)
                    }
                }
                val accountLine = when {
                    activeEndpoint != null -> "已路由至：${activeEndpoint.name}"
                    discovery.loggedIn && discovery.email.isNotBlank() -> buildString {
                        append(discovery.email)
                        if (discovery.plan.isNotBlank()) append(" · ${discovery.plan}")
                    }
                    discovery.hasApiKeyOnly -> "仅 API Key，同账号发现需登录官方账号"
                    discovery.loggedIn -> "已就绪 · 支持同账号发现"
                    else -> "登录官方账号后自动发现桌面会话"
                }
                Text(
                    accountLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = G.inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (activeEndpoint != null) {
                CompactActionButton(
                    text = "切回本机",
                    enabled = runtimeReady && busyId == null,
                    onClick = onDisconnectActive,
                )
            } else if (!discovery.loggedIn && onLogin != null) {
                CompactActionButton(
                    text = "去登录",
                    tonal = true,
                    onClick = onLogin,
                )
            } else {
                CompactActionButton(
                    text = if (showGuide) "收起" else "开启指引",
                    onClick = { showGuide = !showGuide },
                )
            }
        }

        if (discovery.error.isNotBlank()) {
            Text(
                discovery.error,
                style = MaterialTheme.typography.labelSmall,
                color = G.danger,
                modifier = Modifier.padding(start = 48.dp),
            )
        }

        if (discovery.items.isNotEmpty()) {
            Column(
                modifier = Modifier.padding(start = 48.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                discovery.items.take(6).forEach { item ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(D.shape(10.dp))
                            .background(G.surfaceSubtle)
                            .border(0.75.dp, G.border, D.shape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                item.title,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = G.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val meta = listOfNotNull(
                                item.status.takeIf { it.isNotBlank() },
                                item.machineName.takeIf { it.isNotBlank() },
                                item.repo.takeIf { it.isNotBlank() },
                            ).joinToString(" · ")
                            if (meta.isNotBlank()) {
                                Text(meta, fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (item.connectable) {
                            CompactActionButton(
                                text = if (busyId == item.id) "连接中…" else "连接",
                                primary = true,
                                enabled = runtimeReady && busyId == null,
                                onClick = { onConnectItem(item) },
                            )
                        } else if (RemoteQrParser.officialWebService(item.webUrl) == item.engine) {
                            CompactActionButton(
                                text = "打开远控页",
                                tonal = true,
                                onClick = { onOpenWeb(item.webUrl) },
                            )
                        }
                    }
                }
            }
        } else if (discovery.loggedIn && discovery.error.isBlank() && activeEndpoint == null && engId == "antigravity") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "同 Google 账号可在网页端远控电脑",
                    style = MaterialTheme.typography.labelSmall,
                    color = G.inkMuted,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                CompactActionButton(
                    text = "打开远控页",
                    tonal = true,
                    icon = GaliaisIcons.Link,
                    onClick = { onOpenWeb("https://antigravity.google.com") },
                )
            }
        }

        AnimatedExpandable(expanded = showGuide && discovery.setupCommand.isNotBlank()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 48.dp, top = 2.dp)
                    .clip(D.shape(10.dp))
                    .background(G.surfaceSubtle)
                    .border(0.75.dp, G.border, D.shape(10.dp))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (discovery.setupHint.isNotBlank()) {
                    Text(discovery.setupHint, style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        discovery.setupCommand,
                        fontFamily = Mono,
                        fontSize = 11.sp,
                        color = G.ink,
                        modifier = Modifier.weight(1f),
                    )
                    CompactActionButton("复制", onClick = { onCopySetup(discovery.setupCommand) })
                }
            }
        }
    }
}

@Composable
private fun SavedEndpointCard(
    ep: RemoteEndpointConfig,
    isActive: Boolean,
    runtimeReady: Boolean,
    busyId: String?,
    onToggleActive: () -> Unit,
    onTest: () -> Unit,
    onOpenWeb: (() -> Unit)?,
    onDelete: () -> Unit,
) {
    CrispCard(background = G.surface, padding = PaddingValues(13.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(ep.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                TagPill(ep.kind.label, fg = G.accent, bg = G.accentContainer)
                if (isActive && ep.kind !in setOf(RemoteEndpointKind.ANTIGRAVITY_REMOTE_CONTROL, RemoteEndpointKind.ANTIGRAVITY_DESKTOP_HOST)) TagPill("当前连桌面", fg = G.success, bg = G.successTint)
            }
            val targetDesc = when (ep.kind) {
                RemoteEndpointKind.CODEX_WS -> buildString {
                    append(ep.url)
                    if (ep.hasToken) append(" · Bearer 令牌")
                }
                RemoteEndpointKind.CODEX_DAEMON -> ep.socketPath.ifBlank { "~/.codex/app-server-control/app-server-control.sock" }
                RemoteEndpointKind.CLAUDE_CCR -> buildString {
                    append(ep.sessionId)
                    append(if (ep.hasToken) " · 自定义 Token" else " · 复用已登录账号")
                }
                RemoteEndpointKind.ANTIGRAVITY_DESKTOP_HOST -> "短指纹：${ep.desktopHostFingerprint.ifBlank { "未校验" }}"
                else -> listOfNotNull(
                    ep.sshUser.takeIf { it.isNotBlank() }?.let { "$it@${ep.sshHost}" } ?: ep.sshHost.takeIf { it.isNotBlank() },
                    ep.remoteCwd.takeIf { it.isNotBlank() }?.let { "cwd=$it" },
                ).joinToString(" · ")
            }
            if (targetDesc.isNotBlank()) {
                Text(targetDesc, fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                CompactActionButton(
                    text = if (isActive) "切回本机" else "连到桌面",
                    primary = !isActive,
                    enabled = runtimeReady && busyId == null,
                    onClick = onToggleActive,
                )
                CompactActionButton(
                    text = if (busyId == ep.id) "探测中…" else "测试连通",
                    enabled = runtimeReady && busyId == null,
                    onClick = onTest,
                )
                onOpenWeb?.let { open ->
                    CompactActionButton(text = "网页打开", onClick = open)
                }
                CompactActionButton(
                    text = "删除",
                    danger = true,
                    enabled = runtimeReady && busyId == null,
                    onClick = onDelete,
                )
            }
        }
    }
}

@Composable
private fun ReverseRemoteControlSection(
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    claudeDaemon: RemoteControlDaemonState,
    antigravityDaemon: RemoteControlDaemonState,
    runtimeReady: Boolean,
    onToggleDaemon: (String, Boolean) -> Unit,
) {
    val runningCount = listOf(claudeDaemon, antigravityDaemon).count { it.running }
    CrispCard(background = G.surface, padding = PaddingValues(0.dp)) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpand)
                    .padding(horizontal = 14.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("高级：反向远控本机（电脑连手机）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium, color = G.ink)
                        if (runningCount > 0) TagPill("$runningCount 运行中", fg = G.success, bg = G.successTint)
                    }
                    Text("默认收起；开启后可在电脑浏览器扫码连接本机", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                }
                AnimatedChevron(expanded = expanded, tint = G.inkMuted, size = 16.dp)
            }
            AnimatedExpandable(expanded = expanded) {
                Column {
                    Hairline()
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        RemoteControlRow(
                            title = "Claude Code Remote (CCR)",
                            daemon = claudeDaemon,
                            enabled = runtimeReady,
                            onToggle = { onToggleDaemon("claude", it) },
                        )
                        Hairline()
                        RemoteControlRow(
                            title = "Antigravity Remote Control (Boq Mesh)",
                            daemon = antigravityDaemon,
                            enabled = runtimeReady,
                            onToggle = { onToggleDaemon("antigravity", it) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RemoteControlRow(
    title: String,
    daemon: RemoteControlDaemonState,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = G.ink)
                val sub = buildString {
                    append(if (daemon.running) "运行中 (${daemon.status})" else "未启动")
                    if (daemon.sessionId.isNotBlank()) append(" · ${daemon.sessionId}")
                    if (daemon.bridgeUrl.isNotBlank()) append("\n${daemon.bridgeUrl}")
                }
                Text(sub, fontFamily = Mono, fontSize = 11.sp, color = if (daemon.running) G.success else G.inkMuted)
            }
            CompactActionButton(
                text = if (daemon.running) "停止" else "启动",
                tonal = !daemon.running,
                danger = daemon.running,
                enabled = enabled,
                onClick = { onToggle(!daemon.running) },
            )
        }
        if (daemon.running && daemon.bridgeUrl.isNotBlank()) {
            QrCodeImageCard(
                content = daemon.bridgeUrl,
                caption = "使用其他设备扫码连接此会话",
            )
        }
    }
}
