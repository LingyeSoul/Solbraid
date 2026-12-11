package com.galiais.agent.ui

import android.content.ClipData
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.engine.AgentInstallSpec
import com.galiais.agent.engine.AgentLaunchSpec
import com.galiais.agent.engine.AgentManifest
import com.galiais.agent.engine.AgentProtocol
import com.galiais.agent.engine.AgentProviderBridge
import com.galiais.agent.engine.AgyArtifactEntry
import com.galiais.agent.engine.AgyGrantRule
import com.galiais.agent.engine.AgyGrantsSnapshot
import com.galiais.agent.engine.AgyPluginSummary
import com.galiais.agent.engine.ArtifactKind
import com.galiais.agent.engine.ChatArtifact
import com.galiais.agent.engine.CliAuthStatus
import com.galiais.agent.engine.FilePreview
import com.galiais.agent.engine.ModelOption
import com.galiais.agent.engine.PERMISSION_CAPABLE_AGENTS
import com.galiais.agent.engine.WorkspaceFiles
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
fun UniversalAgentDetailScreen(
    app: GaliaisApplication,
    agentId: String,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onOpenProviders: () -> Unit,
    onOpenExtensions: () -> Unit = {},
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val settings by app.settings.state.collectAsState()
    val statuses by app.conversations.hub.statuses.collectAsState()
    val logsMap by app.conversations.hub.installLogs.collectAsState()
    val authMap by app.conversations.hub.authStates.collectAsState()
    val authCompletedVersion by app.conversations.hub.authCompletedVersion.collectAsState()
    val cliStates by app.conversations.cliUpdates.states.collectAsState()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val context = LocalContext.current

    val manifest = remember(agentId) { AgentCatalog.find(agentId) }
    if (manifest == null) {
        SubPageScaffold(title = "Agent 详情", onBack = onBack, snackbar = snackbar) {
            Text("未找到 Agent：$agentId", style = MaterialTheme.typography.bodyMedium, color = G.inkMuted, modifier = Modifier.padding(16.dp))
        }
        return
    }

    val status = statuses[agentId]
    var brainStudioTarget by remember { mutableStateOf<Pair<ChatArtifact, String>?>(null) }
    var brainImageTarget by remember { mutableStateOf<Pair<String, ByteArray>?>(null) }
    val brainFiles = remember { WorkspaceFiles(app.runtime, app.envSsh) }
    val cliStateId = manifest.baseEngineId ?: agentId
    val installed = status?.installed == true || cliStates[cliStateId]?.installedVersion?.isNotBlank() == true
    val installing = status?.installing == true
    val logs = logsMap[agentId].orEmpty()
    val authState = authMap[agentId]
    val accent = agentAccent(manifest.engineKind)
    val tint = agentTint(manifest.engineKind)
    val isAgy = manifest.engineKind.isAntigravityFamily
    val isPi = manifest.engineKind.isPiFamily
    val selectedProviderId = settings.agentProviders[agentId]
    val selectedProvider = settings.provider(selectedProviderId)
    val selectedModel = settings.agentModels[agentId] ?: ""

    var showAcceleration by remember { mutableStateOf(false) }
    var confirmUninstall by remember { mutableStateOf(false) }
    var providerMenu by remember { mutableStateOf(false) }
    var modelMenu by remember { mutableStateOf(false) }
    var modelDraft by remember(selectedModel) { mutableStateOf(selectedModel) }
    var authStatus by remember { mutableStateOf<CliAuthStatus?>(null) }
    var agyKeyDraft by remember { mutableStateOf("") }
    var agyModels by remember { mutableStateOf<List<ModelOption>>(emptyList()) }
    var agyAgents by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var agyPlugins by remember { mutableStateOf<List<AgyPluginSummary>>(emptyList()) }
    var agyArtifacts by remember { mutableStateOf<List<AgyArtifactEntry>>(emptyList()) }
    var agyGrantsSnapshot by remember { mutableStateOf(AgyGrantsSnapshot()) }
    var agyGrantsError by remember { mutableStateOf<String?>(null) }
    val agyGrants = agyGrantsSnapshot.rules
    var grantsBusy by remember { mutableStateOf(false) }
    var confirmClearGrants by remember { mutableStateOf(false) }
    var confirmCleanOldSessions by remember { mutableStateOf(false) }
    var installPluginDialog by remember { mutableStateOf(false) }
    var uninstallPluginTarget by remember { mutableStateOf<AgyPluginSummary?>(null) }
    var pluginBusy by remember { mutableStateOf(false) }
    var refreshTick by remember { mutableStateOf(0) }
    var loadingDetail by remember { mutableStateOf(false) }

    LaunchedEffect(runtime.ready, agentId, refreshTick, authCompletedVersion, authState?.done, settings.hasAntigravityKey, selectedProviderId) {
        if (runtime.ready) {
            loadingDetail = true
            try {
                try { app.conversations.hub.refreshStatuses(agentId) } catch (_: Exception) {}
                authStatus = runCatching { app.conversations.hub.queryAuthStatus(agentId) }.getOrNull() ?: authStatus
                if (isAgy) {
                    val fetchedModels = runCatching { app.conversations.hub.fetchAgyCatalog(forceRefresh = refreshTick > 0 || authCompletedVersion > 0 || authState?.done == true) }.getOrElse { emptyList() }
                    if (fetchedModels.isNotEmpty()) agyModels = fetchedModels
                    val fetchedAgents = app.conversations.hub.agyAgents()
                    if (fetchedAgents.isNotEmpty()) agyAgents = fetchedAgents
                    agyPlugins = runCatching { app.conversations.hub.listAgyPlugins() }.getOrElse { agyPlugins }
                    agyArtifacts = runCatching { app.conversations.hub.listAgyArtifacts() }.getOrElse { agyArtifacts }
                    try {
                        agyGrantsSnapshot = app.conversations.hub.listAgyGrants(agentId)
                        agyGrantsError = null
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (err: Exception) {
                        agyGrantsError = err.message ?: "读取持久化权限配置失败"
                    }
                }
            } finally {
                loadingDetail = false
            }
        } else {
            authStatus = null
            agyModels = emptyList()
            agyAgents = emptyList()
            agyPlugins = emptyList()
            agyArtifacts = emptyList()
            agyGrantsSnapshot = AgyGrantsSnapshot()
            agyGrantsError = null
            loadingDetail = false
        }
    }

    SubPageScaffold(
        title = manifest.name,
        onBack = onBack,
        snackbar = snackbar,
        loading = loadingDetail,
    ) {
            // 状态与主操作卡
            if (agentId in setOf("codex", "claude", "antigravity")) AgentConfigurationEntry(app, agentId)
            ProviderModelEffortsCard(app, agentId)
            CrispCard {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    AgentAppIcon(engine = manifest.engineKind, size = 42.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(manifest.name, style = MaterialTheme.typography.titleMedium, color = G.ink, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            TagPill(manifest.vendor, fg = G.inkMuted, bg = G.surfaceSubtle)
                            TagPill(if (isAgy) "Antigravity 原生" else manifest.protocol.badge, fg = accent, bg = tint)
                        }
                    }
                    val builtInReady = manifest.preinstalled && runtime.ready && status?.error == null
                    TagPill(
                        text = when {
                            installing -> "安装中…"
                            status?.error != null -> "启动失败"
                            (installed || builtInReady) && status?.running == true -> "运行中"
                            installed || builtInReady -> "已连接"
                            !runtime.ready && manifest.preinstalled -> "待启动"
                            else -> "未安装"
                        },
                        fg = if (status?.error != null) G.danger else if (installed || builtInReady) G.success else if (installing) G.warning else G.inkMuted,
                        bg = if (status?.error != null) G.dangerTint else if (installed || builtInReady) G.successTint else if (installing) G.warningTint else G.surfaceSubtle,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(manifest.description, style = MaterialTheme.typography.bodyMedium, color = G.inkMuted)
                status?.version?.let {
                    Spacer(Modifier.height(6.dp))
                    Text("版本：$it", fontFamily = Mono, fontSize = 12.sp, color = G.ink)
                }
                status?.binaryPath?.let {
                    Text("路径：$it", fontFamily = Mono, fontSize = 11.sp, color = G.inkSubtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (status?.showInstallationProgress == true) {
                    Spacer(Modifier.height(12.dp))
                    AgentInstallProgressView(status)
                }
                (status?.installError ?: status?.error)?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = G.danger)
                }
                Spacer(Modifier.height(12.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (installing) {
                        val cancelling = status.installation?.phase == com.galiais.agent.engine.AgentInstallPhase.CANCELLING
                        SecondaryPillButton(if (cancelling) "取消中…" else "取消安装", enabled = !cancelling && runtime.ready, danger = true, onClick = {
                            app.conversations.launchOperation("取消安装失败") { app.conversations.hub.cancelInstall(agentId) }
                        })
                    } else {
                        if (!manifest.preinstalled && !installed) {
                            PrimaryPillButton("安装 ${manifest.name}", enabled = runtime.ready, onClick = {
                                app.conversations.launchOperation("安装 ${manifest.name} 失败") {
                                    app.conversations.hub.install(manifest)
                                    refreshTick++
                                }
                            })
                        }
                        if (!manifest.preinstalled && installed) {
                            SecondaryPillButton("更新", enabled = runtime.ready, onClick = {
                                app.conversations.launchOperation("更新 ${manifest.name} 失败") {
                                    app.conversations.hub.install(manifest)
                                    refreshTick++
                                }
                            })
                            SecondaryPillButton("卸载", enabled = runtime.ready, danger = true, onClick = { confirmUninstall = true })
                        }
                        SecondaryPillButton("下载与网络", onClick = { showAcceleration = true })
                    }
                    val downloadable = agentId in setOf("opencode2", "pi", "omp")
                    if (downloadable && !installed) {
                        PrimaryPillButton("下载并安装", enabled = runtime.ready, onClick = {
                            scope.launch {
                                try {
                                    app.conversations.hub.install(manifest)
                                    app.conversations.notify("${manifest.name} 安装完成")
                                } catch (error: Exception) {
                                    app.conversations.notify("安装失败：${error.message ?: "请重试"}")
                                }
                            }
                        })
                    }
                    if (downloadable && installed) {
                        SecondaryPillButton("卸载", danger = true, onClick = {
                            scope.launch {
                                try {
                                    app.conversations.hub.uninstall(manifest)
                                    app.conversations.notify("已卸载 ${manifest.name}")
                                } catch (error: Exception) {
                                    app.conversations.notify("卸载失败：${error.message ?: "请重试"}")
                                }
                            }
                        })
                    }
                    if (installed && status?.running == true) {
                        SecondaryPillButton("停止 Agent", onClick = {
                            scope.launch { app.conversations.hub.stopAgent(agentId); app.conversations.notify("已停止 ${manifest.name}") }
                        })
                    }
                }
            }

            if (agentId in PERMISSION_CAPABLE_AGENTS) AgentPermissionSection(app, agentId)

            if (logs.isNotEmpty() && (status?.showInstallationProgress == true || !status?.installError.isNullOrBlank())) {
                CrispCard(background = G.codeBg, borderColor = G.codeBorder, padding = PaddingValues(12.dp)) {
                    androidx.compose.runtime.key(installing, status.installError != null) {
                        Collapsible("安装日志 (${logs.size} 行)", initiallyOpen = installing || status.installError != null) {
                            Column(Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState())) {
                                Text(logs.joinToString("\n"), fontFamily = Mono, fontSize = 11.sp, lineHeight = 16.sp, color = G.codeInk)
                            }
                        }
                    }
                }
            }

            if (agentId in setOf("codex", "claude", "antigravity")) CrispCard { CliUpdateControls(app, agentId) }

            if (isPi) {
                CrispCard(background = G.surfaceSubtle, padding = PaddingValues(12.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Pi 多服务商与协议特性", style = MaterialTheme.typography.titleSmall, color = G.ink)
                        Text(
                            "Pi 通过结构化 JSONL RPC 协议运行：自动复用 Solbraid 自定义服务商与本地网关，原生支持实时引导（steer）、队列续接（follow-up）、上下文压缩、多级推理强度切换及扩展目录（~/.pi/agent）。",
                            style = MaterialTheme.typography.bodySmall,
                            color = G.inkMuted,
                        )
                    }
                }
            }

            // OAuth / 交互式账号登录与 API Key 凭据
            if (!manifest.launch.authLoginCommand.isNullOrBlank()) {
                SectionLabel("账号登录与认证")
                CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        val cleanAuthEmail = authStatus?.email?.takeIf { it.isNotBlank() && !it.equals("null", true) }
                        val cleanAuthMethod = authStatus?.authMethod?.takeIf { it.isNotBlank() && !it.equals("null", true) }
                        val statusSummary = when {
                            !runtime.ready -> "运行环境未就绪"
                            authStatus?.loggedIn == true -> when (cleanAuthMethod) {
                                "llm-gateway" -> "已通过本地网关连接"
                                "oauth-personal", "consumer" -> "已登录 · Google 个人" + (cleanAuthEmail?.let { " · $it" } ?: "")
                                "oauth-business", "enterprise", "business" -> "已登录 · Gemini Enterprise" + (cleanAuthEmail?.let { " · $it" } ?: "")
                                "gemini-api-key" -> "已认证 · Gemini API Key"
                                "agent-platform" -> "已认证 · Agent Platform"
                                "pi-auth" -> "已认证 · Pi auth.json" + (cleanAuthEmail?.let { " · $it" } ?: "")
                                "env" -> "已认证 · 环境变量凭据" + (cleanAuthEmail?.let { " · $it" } ?: "")
                                null, "none" -> "已登录" + (cleanAuthEmail?.let { " · $it" } ?: "")
                                else -> "已认证 · $cleanAuthMethod" + (cleanAuthEmail?.let { " · $it" } ?: "")
                            }
                            isAgy && settings.hasAntigravityKey -> "已保存 Gemini API Key"
                            else -> "未登录"
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                statusSummary,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (authStatus?.loggedIn == true || (isAgy && settings.hasAntigravityKey)) G.success else G.inkMuted,
                                modifier = Modifier.weight(1f),
                            )
                            if (runtime.ready) {
                                CompactActionButton(text = "刷新", onClick = { refreshTick++ })
                            } else if (!runtime.busy && runtime.bound) {
                                TagPill("启动环境", fg = G.onAccent, bg = G.accent, onClick = app.runtime::start)
                            }
                        }
                        if (isAgy && runtime.ready) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("认证方式", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    listOf(
                                        "oauth-personal" to "Google 个人",
                                        "oauth-business" to "Gemini Enterprise",
                                        "gemini-api-key" to "Gemini API Key",
                                        "agent-platform" to "Agent Platform",
                                    ).forEach { (methodId, label) ->
                                        val active = (cleanAuthMethod == methodId || (methodId == "oauth-personal" && cleanAuthMethod == "consumer")) && authStatus?.loggedIn == true
                                        TagPill(
                                            text = label,
                                            fg = if (active) G.onAccent else G.ink,
                                            bg = if (active) accent else G.surfaceSubtle,
                                            border = if (active) null else G.border,
                                            onClick = {
                                                scope.launch {
                                                    if (methodId == "gemini-api-key" && !settings.hasAntigravityKey) {
                                                        app.conversations.notify("请先在下方填写并保存 GEMINI_API_KEY")
                                                        return@launch
                                                    }
                                                    runCatching { app.conversations.hub.authenticateAgyMethod(methodId) }
                                                        .onSuccess {
                                                            refreshTick++
                                                            app.conversations.notify("已切换 Antigravity 认证通道：$label")
                                                        }
                                                        .onFailure { err ->
                                                            if (methodId == "oauth-personal" || methodId == "oauth-business") {
                                                                runCatching { app.conversations.hub.startAuth(manifest, "oauth") }
                                                                    .onSuccess { app.conversations.notify("正在启动 $label 交互式 OAuth 登录…") }
                                                                    .onFailure { app.conversations.notify("认证失败：${err.message}") }
                                                            } else {
                                                                app.conversations.notify("切换 $label 认证失败：${err.message}")
                                                            }
                                                        }
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            PrimaryPillButton(
                                text = if (authState?.running == true) "等待授权完成…" else "开始 OAuth 登录",
                                enabled = runtime.ready && installed && authState?.running != true,
                                onClick = {
                                    scope.launch {
                                        try { app.conversations.hub.startAuth(manifest, "oauth") }
                                        catch (e: Exception) { app.conversations.notify("启动登录失败：${e.message}") }
                                    }
                                },
                            )
                            if (runtime.ready && authStatus?.loggedIn == true) {
                                SecondaryPillButton("退出登录", danger = true, onClick = {
                                    scope.launch {
                                        runCatching {
                                            if (agentId == "antigravity") app.conversations.hub.logoutAgyAccount()
                                            else app.conversations.hub.logoutAuth(agentId)
                                        }
                                            .onSuccess { refreshTick++; app.conversations.notify("已退出 ${manifest.name} 登录凭据") }
                                            .onFailure { app.conversations.notify("退出失败：${it.message}") }
                                    }
                                })
                            }
                        }
                        if (authState?.shouldShowPanel == true) {
                            CliInteractiveAuthCard(
                                app = app,
                                agentId = agentId,
                                authState = authState,
                                onCancel = { scope.launch { app.conversations.hub.cancelAuth(agentId) } },
                                onDismiss = { app.conversations.hub.dismissAuthState(agentId) },
                            )
                        }
                        if (isAgy && selectedProvider == null) {
                            Hairline()
                            Text(
                                if (settings.hasAntigravityKey) "已保存 Gemini API Key" else "Gemini API Key",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (settings.hasAntigravityKey) G.success else G.inkMuted,
                            )
                            GaliaisTextField(
                                value = agyKeyDraft,
                                onValueChange = { agyKeyDraft = it.trim() },
                                label = { Text("GEMINI_API_KEY") },
                                singleLine = true,
                                shape = D.fieldShape,
                                colors = galiaisTextFieldColors(),
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SecondaryPillButton(
                                    text = "保存 API Key",
                                    enabled = agyKeyDraft.isNotBlank(),
                                    onClick = {
                                        runCatching {
                                            app.settings.setAntigravityApiKey(agyKeyDraft)
                                            agyKeyDraft = ""
                                            app.conversations.notify("已保存 Gemini API Key，新会话生效")
                                        }.onFailure { app.conversations.notify("保存失败：${it.message}") }
                                    },
                                )
                                if (settings.hasAntigravityKey) {
                                    SecondaryPillButton("删除密钥", danger = true, onClick = {
                                        app.settings.setAntigravityApiKey(null)
                                        app.conversations.notify("已删除 Gemini API Key")
                                    })
                                }
                            }
                        }
                    }
                }
                AgentMultiAccountPoolCard(
                    app = app,
                    agentId = agentId,
                    refreshTrigger = refreshTick + authCompletedVersion,
                    onAccountChanged = { refreshTick++ },
                )
            }

            if (isAgy) {
                AgyHiddenModelRouterCard(
                    app = app,
                    onChanged = { refreshTick++ },
                )
                SectionLabel("执行权限与推理强度")
                CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        var showAgyCustomEffort by remember { mutableStateOf(false) }
                        val agyBaseEfforts = selectedProvider?.reasoningEffortsFor(
                            selectedModel.ifBlank { selectedProvider.models.firstOrNull().orEmpty() },
                            extraCustomEfforts = settings.customReasoningEfforts,
                        ) ?: com.galiais.agent.engine.mergeReasoningEfforts(
                            agyModels.firstOrNull { it.id == selectedModel }?.efforts.orEmpty(),
                            settings.customReasoningEfforts,
                        )
                        AgentOptionChips(
                            title = "默认推理强度",
                            options = listOf(null to "默认") + agyBaseEfforts.map { it to effortLabel(it) },
                            selected = settings.antigravityEffort,
                            enabled = true,
                            onManageCustom = { showAgyCustomEffort = true },
                            onSelect = app.settings::setAntigravityEffort,
                        )
                        if (showAgyCustomEffort) {
                            CustomModelOptionDialog(
                                title = "自定义推理强度",
                                placeholder = "例如：deep、turbo、xhigh",
                                hint = "添加后全局可用，点击已添加标签可删除。",
                                customItems = settings.customReasoningEfforts,
                                onAdd = { raw ->
                                    val added = app.settings.addCustomReasoningEffort(raw)
                                    app.settings.setAntigravityEffort(added)
                                    app.conversations.notify("已添加默认推理强度：$added")
                                },
                                onDelete = { value ->
                                    app.settings.removeCustomReasoningEffort(value)
                                    app.conversations.notify("已删除自定义推理强度：$value")
                                },
                                onDismiss = { showAgyCustomEffort = false },
                            )
                        }
                        Hairline()
                        Text("默认权限模式", style = MaterialTheme.typography.titleSmall, color = G.ink)
                        listOf(
                            Triple("default", "默认询问", "编辑文件与执行命令前确认"),
                            Triple("accept-edits", "自动允许编辑", "自动放行文件修改，命令仍确认"),
                            Triple("auto", "智能自动", "自动放行安全操作，高风险前确认"),
                            Triple("plan", "计划模式", "先制定计划，确认后再执行"),
                            Triple("bypass", "完全访问", "跳过全部权限确认"),
                        ).forEach { (modeId, title, desc) ->
                            val active = settings.antigravityPermissionMode == modeId
                            Surface(
                                onClick = { app.settings.setAntigravityPermissionMode(modeId) },
                                shape = D.shape(10.dp),
                                color = if (active) (if (modeId == "bypass") G.warningTint else tint) else G.surfaceSubtle,
                                border = BorderStroke(D.borderWidth, if (active) (if (modeId == "bypass") G.warning else accent).copy(alpha = 0.45f) else G.border),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    GaliaisRadio(active)
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                        Text(title, style = MaterialTheme.typography.bodyMedium, color = if (modeId == "bypass" && active) G.warning else G.ink, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
                                        Text(desc, style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                                    }
                                }
                            }
                        }
                        Hairline()
                        SettingsToggleRow(
                            title = "终端沙箱隔离",
                            subtitle = "限制命令的文件与网络访问，新会话生效",
                            checked = settings.antigravitySandbox,
                            onCheckedChange = app.settings::setAntigravitySandbox,
                        )
                        Hairline()
                        AgentOptionChips(
                            title = "通信协议",
                            options = listOf(
                                "acp" to "ACP（默认，支持实时审批）",
                                "stream-json" to "Headless (Stream-JSON)",
                            ),
                            selected = settings.antigravityTransport,
                            onSelect = { mode -> if (mode != null) app.settings.setAntigravityTransport(mode) },
                        )
                        if (agyAgents.isNotEmpty()) {
                            Hairline()
                            AgentOptionChips(
                                title = "默认子代理",
                                options = listOf(null to "默认") + agyAgents.map { it.first to it.first },
                                selected = settings.antigravityAgent,
                                onSelect = app.settings::setAntigravityAgent,
                            )
                        }
                    }
                }
            }

            if (isAgy && runtime.ready) {
                SectionLabel("会话库与原生同步")
                CrispCard {
                    var dbBusy by remember { mutableStateOf(false) }
                    var dbOutput by remember { mutableStateOf<String?>(null) }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("管理 Antigravity 原生 CLI 会话与 SQLite 存储库。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            SecondaryPillButton(
                                text = "同步原生会话",
                                enabled = !dbBusy,
                                onClick = {
                                    dbBusy = true
                                    scope.launch {
                                        runCatching { app.conversations.hub.syncAgyNativeSessions(agentId = agentId) }
                                            .onSuccess { count ->
                                                app.conversations.refresh()
                                                app.conversations.notify(if (count > 0) "已导入 $count 个原生会话" else "原生会话已是最新")
                                            }
                                            .onFailure { app.conversations.notify("同步失败：${it.message}") }
                                        dbBusy = false
                                    }
                                },
                            )
                            SecondaryPillButton(
                                text = "瘦身会话库",
                                enabled = !dbBusy,
                                onClick = {
                                    dbBusy = true
                                    scope.launch {
                                        runCatching { app.conversations.hub.compactAgyDb(agentId = agentId, dryRun = false) }
                                            .onSuccess { out -> dbOutput = out; app.conversations.notify("会话库瘦身已完成") }
                                            .onFailure { app.conversations.notify("瘦身失败：${it.message}") }
                                        dbBusy = false
                                    }
                                },
                            )
                            SecondaryPillButton(
                                text = "恢复压缩备份",
                                enabled = !dbBusy,
                                onClick = {
                                    dbBusy = true
                                    scope.launch {
                                        runCatching { app.conversations.hub.compactAgyDb(agentId = agentId, undo = true) }
                                            .onSuccess { out ->
                                                dbOutput = out
                                                app.conversations.refresh()
                                                app.conversations.notify("已尝试从压缩前备份恢复会话")
                                            }
                                            .onFailure { app.conversations.notify("恢复备份失败：${it.message}") }
                                        dbBusy = false
                                    }
                                },
                            )
                            SecondaryPillButton(
                                text = "检查旧会话",
                                enabled = !dbBusy,
                                onClick = {
                                    dbBusy = true
                                    scope.launch {
                                        runCatching { app.conversations.hub.cleanAgyConversations(agentId = agentId, dryRun = true, keepRecent = 20) }
                                            .onSuccess { out -> dbOutput = out }
                                            .onFailure { app.conversations.notify("检查失败：${it.message}") }
                                        dbBusy = false
                                    }
                                },
                            )
                            SecondaryPillButton(
                                text = "清理旧会话",
                                danger = true,
                                enabled = !dbBusy,
                                onClick = { confirmCleanOldSessions = true },
                            )
                        }
                        if (confirmCleanOldSessions) {
                            GaliaisConfirmDialog(
                                title = "清理旧会话？",
                                message = "将保留最近 20 条 Antigravity 原生会话，清理其余历史记录以释放存储空间。",
                                confirmText = "确认清理",
                                danger = true,
                                onConfirm = {
                                    confirmCleanOldSessions = false
                                    dbBusy = true
                                    scope.launch {
                                        runCatching { app.conversations.hub.cleanAgyConversations(agentId = agentId, dryRun = false, keepRecent = 20) }
                                            .onSuccess { out ->
                                                dbOutput = out
                                                app.conversations.refresh()
                                                app.conversations.notify("旧会话清理已完成")
                                            }
                                            .onFailure { app.conversations.notify("清理失败：${it.message}") }
                                        dbBusy = false
                                    }
                                },
                                onDismiss = { confirmCleanOldSessions = false },
                            )
                        }
                        dbOutput?.takeIf { it.isNotBlank() }?.let { out ->
                            Text(
                                out.take(800),
                                fontFamily = Mono,
                                fontSize = 11.sp,
                                color = G.inkMuted,
                                modifier = Modifier.fillMaxWidth().clip(D.shape(8.dp)).background(G.surfaceSubtle).padding(8.dp),
                            )
                        }
                    }
                }
                SectionLabel("持久化权限授权")
                CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                if (agyGrants.isEmpty()) "暂无持久化授权规则" else "已保存 ${agyGrants.size} 条授权规则",
                                style = MaterialTheme.typography.titleSmall,
                                color = G.ink,
                                modifier = Modifier.weight(1f),
                            )
                            if (agyGrants.isNotEmpty()) {
                                TagPill(
                                    "全部清空",
                                    fg = G.danger,
                                    bg = G.dangerTint,
                                    onClick = if (!grantsBusy) ({ confirmClearGrants = true }) else null,
                                )
                            }
                            CompactActionButton(text = "刷新", tonal = true, enabled = !grantsBusy, onClick = { refreshTick++ })
                        }
                        if (agyGrantsError != null) {
                            Text(agyGrantsError!!, style = MaterialTheme.typography.bodySmall, color = G.danger)
                        } else if (agyGrants.isEmpty()) {
                            Text("在审批弹窗选择「始终允许」后，规则会保存在这里，可随时按条撤销。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                        } else {
                            ScrollableItems(agyGrants, maxHeight = 240.dp, gap = 8.dp) { grant ->
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(grant.label, style = MaterialTheme.typography.labelMedium, color = G.ink, fontWeight = FontWeight.Medium)
                                        Text(grant.detail, fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                    TagPill(
                                        "撤销",
                                        fg = G.danger,
                                        bg = G.dangerTint,
                                        onClick = if (!grantsBusy) ({
                                            grantsBusy = true
                                            scope.launch {
                                                runCatching {
                                                    app.conversations.hub.revokeAgyGrant(
                                                        agentId = agentId,
                                                        bucket = grant.bucket,
                                                        rule = grant.rule,
                                                        fingerprint = grant.fingerprint,
                                                        index = if (grant.fingerprint == null) grant.grantV2Index else null,
                                                        expectedRevision = agyGrantsSnapshot.revision,
                                                    )
                                                }.onSuccess { updated ->
                                                    agyGrantsSnapshot = updated
                                                    agyGrantsError = null
                                                    app.conversations.notify("已撤销授权规则")
                                                }.onFailure { err ->
                                                    app.conversations.notify("撤销失败：${err.message}")
                                                }
                                                grantsBusy = false
                                            }
                                        }) else null,
                                    )
                                }
                            }
                        }
                    }
                }
                if (confirmClearGrants) {
                    GaliaisConfirmDialog(
                        title = "清空全部持久化授权？",
                        message = "清空后，Antigravity 再次执行受限工具或命令时将重新请求你的确认。",
                        confirmText = "确认清空",
                        danger = true,
                        onConfirm = {
                            confirmClearGrants = false
                            grantsBusy = true
                            scope.launch {
                                runCatching {
                                    app.conversations.hub.revokeAgyGrant(
                                        agentId = agentId,
                                        expectedRevision = agyGrantsSnapshot.revision,
                                        clearAll = true,
                                    )
                                }
                                    .onSuccess { updated ->
                                        agyGrantsSnapshot = updated
                                        agyGrantsError = null
                                        app.conversations.notify("已清空全部持久化授权")
                                    }
                                    .onFailure { err -> app.conversations.notify("清空失败：${err.message}") }
                                grantsBusy = false
                            }
                        },
                        onDismiss = { confirmClearGrants = false },
                    )
                }
                SectionLabel("Antigravity 插件与产物")
                CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("插件（${agyPlugins.size}）", style = MaterialTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
                            TagPill("安装", fg = G.accent, bg = G.accentContainer, onClick = if (!pluginBusy) ({ installPluginDialog = true }) else null)
                            TagPill("导入", fg = G.inkMuted, bg = G.surfaceSubtle, onClick = if (!pluginBusy) ({
                                pluginBusy = true
                                scope.launch {
                                    runCatching { app.conversations.hub.importAgyPlugins("claude") }
                                        .onSuccess { refreshTick++; app.conversations.notify(it.ifBlank { "已尝试导入 Claude 插件" }) }
                                        .onFailure { app.conversations.notify("导入失败：${it.message}") }
                                    pluginBusy = false
                                }
                            }) else null)
                            CompactActionButton(text = "刷新", tonal = true, onClick = { refreshTick++ })
                            CompactActionButton(text = "资源库", onClick = onOpenExtensions)
                        }
                        if (agyPlugins.isEmpty()) {
                            Text("暂无已安装插件，资源库的 MCP 与技能会自动同步。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                        } else {
                            ScrollableItems(agyPlugins) { plugin ->
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(plugin.name, fontFamily = Mono, fontSize = 12.sp, color = G.ink, fontWeight = FontWeight.Medium)
                                        if (plugin.description.isNotBlank()) {
                                            Text(plugin.description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                    TagPill(
                                        "卸载",
                                        fg = G.danger,
                                        bg = G.dangerTint,
                                        onClick = if (!pluginBusy) ({ uninstallPluginTarget = plugin }) else null,
                                    )
                                    GaliaisSwitch(checked = plugin.enabled, onCheckedChange = { enabled ->
                                        scope.launch {
                                            runCatching {
                                                app.conversations.hub.toggleAgyPlugin(plugin.name, enabled)
                                                refreshTick++
                                            }.onFailure { app.conversations.notify("切换插件失败：${it.message}") }
                                        }
                                    })
                                }
                            }
                        }
                        if (agyArtifacts.isNotEmpty()) {
                            Hairline()
                            Text("产物记录（${agyArtifacts.size}）", style = MaterialTheme.typography.titleSmall, color = G.ink)
                            agyArtifacts.take(12).forEach { art ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(D.shape(8.dp))
                                        .clickable {
                                            scope.launch {
                                                runCatching { brainFiles.read(art.path) }
                                                    .onSuccess { res ->
                                                        when (res) {
                                                            is FilePreview.Image -> brainImageTarget = art.name to res.bytes
                                                            is FilePreview.Text -> {
                                                                val kind = visualArtifactKindForFile(art.path) ?: ArtifactKind.MARKDOWN
                                                                brainStudioTarget = ChatArtifact(
                                                                    id = "brain:${art.id}",
                                                                    identifier = art.name.substringBeforeLast('.').ifBlank { "brain" },
                                                                    title = art.name,
                                                                    kind = kind,
                                                                    language = art.name.substringAfterLast('.', kind.extension),
                                                                    content = res.content,
                                                                ) to art.path
                                                            }
                                                            is FilePreview.Binary -> app.conversations.notify("二进制产物（${res.bytes} 字节），暂不支持文本预览")
                                                        }
                                                    }
                                                    .onFailure { app.conversations.notify("读取产物失败：${it.message}") }
                                            }
                                        }
                                        .padding(horizontal = 6.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(art.name, fontFamily = Mono, fontSize = 12.sp, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                    TagPill(formatBytes(art.size), fg = G.inkMuted, bg = G.surfaceSubtle)
                                    TagPill("预览", fg = G.accent, bg = G.accentContainer)
                                }
                            }
                        }
                    }
                }
            }

            UniversalAgentEcosystemSection(
                app = app,
                agentId = agentId,
                cwd = settings.defaultCwd,
                accent = accent,
                tint = tint,
                isPi = isPi,
                runtimeReady = runtime.ready,
                installed = installed,
                onOpenExtensions = onOpenExtensions,
            )

            // 服务商透传与默认模型
            if (manifest.providerBridge != null) {
                SectionLabel("服务商与默认模型")
                CrispCard {
                    Box(Modifier.fillMaxWidth()) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text("默认服务商", style = MaterialTheme.typography.titleSmall, color = G.ink)
                                Text(
                                    selectedProvider?.let { "${it.name}（${it.displayTypeBadge()}）" } ?: if (isAgy) "Google 官方账号 / API Key" else "使用 Agent 自带配置",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = G.inkMuted,
                                )
                            }
                            SecondaryPillButton("选择", onClick = { providerMenu = true })
                        }
                        GaliaisDropdownMenu(expanded = providerMenu, onDismissRequest = { providerMenu = false }, matchAnchorWidth = true) {
                            Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                GaliaisMenuRow(
                                    title = if (isAgy) "Google 官方账号 / API Key" else "使用 Agent 自带配置",
                                    selected = settings.agentProviders[agentId] == null,
                                    onClick = { app.settings.setAgentProvider(agentId, null); providerMenu = false },
                                )
                                settings.allSelectableProviders().forEach { p ->
                                    GaliaisMenuRow(
                                        title = p.name,
                                        subtitle = p.displayTypeBadge(),
                                        selected = settings.agentProviders[agentId] == p.id,
                                        onClick = { app.settings.setAgentProvider(agentId, p.id); providerMenu = false },
                                    )
                                }
                                MenuDivider()
                                GaliaisMenuRow(
                                    title = "管理自定义服务商…",
                                    tintOverride = G.accent,
                                    onClick = { providerMenu = false; onOpenProviders() },
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    if (selectedProvider == null && isAgy && agyModels.isNotEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("可用模型（${agyModels.size}）", style = MaterialTheme.typography.labelMedium, color = G.success, modifier = Modifier.weight(1f))
                            CompactActionButton(text = "刷新", tonal = true, onClick = { refreshTick++ })
                            CompactActionButton(text = "资源库", onClick = onOpenExtensions)
                        }
                        Spacer(Modifier.height(6.dp))
                        Box {
                            PickerField(
                                label = "选择模型",
                                value = agyModels.firstOrNull { it.id == modelDraft }?.label ?: modelDraft.ifBlank { "引擎默认" },
                                onClick = { modelMenu = true },
                            )
                            GaliaisDropdownMenu(expanded = modelMenu, onDismissRequest = { modelMenu = false }, matchAnchorWidth = true, maxHeight = 320.dp) {
                                Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    GaliaisMenuRow(title = "引擎默认", selected = modelDraft.isBlank(), onClick = {
                                        modelDraft = ""; app.settings.setAgentModel(agentId, null); modelMenu = false
                                    })
                                    agyModels.forEach { opt ->
                                        val effSummary = if (opt.efforts.isNotEmpty()) {
                                            " · 强度: ${opt.efforts.joinToString("/") { effortLabel(it) }}"
                                        } else ""
                                        GaliaisMenuRow(
                                            title = opt.label,
                                            subtitle = "${opt.id}$effSummary",
                                            selected = modelDraft == opt.id,
                                            onClick = {
                                                modelDraft = opt.id
                                                app.settings.setAgentModel(agentId, opt.id)
                                                modelMenu = false
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                    GaliaisTextField(
                        value = modelDraft,
                        onValueChange = { modelDraft = it.trim() },
                        label = { Text("默认模型 ID（留空为默认）") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (selectedProvider != null && selectedProvider.models.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            selectedProvider.models.forEach { m ->
                                SelectableChip(text = m, selected = modelDraft == m, onClick = {
                                    modelDraft = m
                                    app.settings.setAgentModel(agentId, m)
                                })
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryPillButton("保存模型", onClick = {
                            app.settings.setAgentModel(agentId, modelDraft.ifBlank { null })
                            app.conversations.notify("已保存 ${manifest.name} 默认模型")
                        })
                    }
                }
            }

            // 能力矩阵与清单查看
            SectionLabel("协议与功能")
            CrispCard {
                Text(manifest.protocol.description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                Spacer(Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val c = manifest.capabilities
                    if (c.streaming) TagPill("流式输出", fg = G.accent, bg = G.accentContainer)
                    if (c.approval) TagPill("操作审批", fg = G.success, bg = G.successTint)
                    if (c.reasoning) TagPill("推理摘要", fg = G.inkMuted, bg = G.surfaceSubtle)
                    if (c.plan) TagPill("任务计划", fg = G.inkMuted, bg = G.surfaceSubtle)
                    if (c.diff) TagPill("文件差异", fg = G.inkMuted, bg = G.surfaceSubtle)
                    if (c.images) TagPill("图片输入", fg = G.inkMuted, bg = G.surfaceSubtle)
                    if (c.modes) TagPill("模式切换", fg = G.inkMuted, bg = G.surfaceSubtle)
                    if (c.slashCommands) TagPill("斜杠指令", fg = G.inkMuted, bg = G.surfaceSubtle)
                    if (c.mcp) TagPill("MCP", fg = G.inkMuted, bg = G.surfaceSubtle)
                    if (c.customProvider) TagPill("自定义服务商", fg = G.inkMuted, bg = G.surfaceSubtle)
                }
                Spacer(Modifier.height(10.dp))
                Collapsible("查看 JSON 清单", initiallyOpen = false) {
                    val pretty = remember(manifest) { manifest.toJson().toString(2) }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Surface(shape = D.shape(8.dp), color = G.codeBg, border = BorderStroke(D.borderWidth, G.codeBorder)) {
                            Text(
                                pretty,
                                fontFamily = Mono,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = G.codeInk,
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(10.dp),
                            )
                        }
                        SecondaryPillButton("复制 JSON 清单", onClick = {
                            scope.launch {
                                clipboard.setClipEntry(ClipData.newPlainText("agent.manifest.json", pretty).toClipEntry())
                                app.conversations.notify("已复制 JSON 清单")
                            }
                        })
                    }
                }
            }

    }

    uninstallPluginTarget?.let { target ->
        GaliaisConfirmDialog(
            title = "卸载 Antigravity 插件？",
            message = "将从本地运行时卸载插件「${target.name}」。之后可随时重新安装。",
            confirmText = "卸载",
            danger = true,
            onConfirm = {
                uninstallPluginTarget = null
                pluginBusy = true
                scope.launch {
                    runCatching { app.conversations.hub.uninstallAgyPlugin(target.name) }
                        .onSuccess { refreshTick++; app.conversations.notify("已卸载插件 ${target.name}") }
                        .onFailure { app.conversations.notify("卸载失败：${it.message}") }
                    pluginBusy = false
                }
            },
            onDismiss = { uninstallPluginTarget = null },
        )
    }
    if (installPluginDialog) {
        TextInputDialog(
            title = "安装 Antigravity 插件",
            initial = "",
            onDismiss = { installPluginDialog = false },
        ) { target ->
            val clean = target.trim()
            installPluginDialog = false
            if (clean.isNotEmpty()) {
                pluginBusy = true
                scope.launch {
                    runCatching { app.conversations.hub.installAgyPlugin(clean) }
                        .onSuccess { out ->
                            refreshTick++
                            app.conversations.notify(out.lineSequence().firstOrNull { it.isNotBlank() }?.take(100) ?: "已安装插件 $clean")
                        }
                        .onFailure { app.conversations.notify("安装插件失败：${it.message}") }
                    pluginBusy = false
                }
            }
        }
    }
    if (confirmUninstall) {
        GaliaisConfirmDialog(
            title = "卸载 ${manifest.name}？",
            message = "将卸载 ${manifest.name} 的本地 CLI 程序，已保存的会话历史与配置目录不会删除。",
            confirmText = "确认卸载",
            danger = true,
            onConfirm = {
                confirmUninstall = false
                app.conversations.launchOperation("卸载 ${manifest.name} 失败") {
                    app.conversations.hub.uninstall(manifest)
                    refreshTick++
                    app.conversations.notify("已卸载 ${manifest.name}")
                }
            },
            onDismiss = { confirmUninstall = false },
        )
    }
    if (showAcceleration) {
        DownloadAccelerationSheet(app = app, onDismiss = { showAcceleration = false })
    }
    brainStudioTarget?.let { (art, filePath) ->
        ArtifactStudioSheet(
            app = app,
            artifacts = listOf(art),
            initialArtifactId = art.id,
            cwd = filePath.substringBeforeLast('/', "/home/agent"),
            savePath = filePath,
            onDismiss = { brainStudioTarget = null },
        )
    }
    brainImageTarget?.let { (name, bytes) ->
        val decoded by rememberBackgroundValue<Pair<Boolean, android.graphics.Bitmap?>>(false to null, bytes) {
            true to runCatching { decodePreviewBitmap(bytes) }.getOrNull()
        }
        val bmp = decoded.second
        GaliaisAlertDialog(
            title = name,
            onDismissRequest = { brainImageTarget = null },
            confirmText = "关闭",
            onConfirm = { brainImageTarget = null },
            dismissText = null,
        ) {
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                )
            } else {
                Text(if (decoded.first) "图片解码失败" else "正在读取图片…", color = G.inkMuted)
            }
        }
    }
}

