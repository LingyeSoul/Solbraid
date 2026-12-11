package com.galiais.agent.ui

import androidx.compose.foundation.shape.CircleShape

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.ui.ds.SolLinearProgress
import com.galiais.agent.engine.AgentAuthState
import com.galiais.agent.engine.ClaudeAgentSummary
import com.galiais.agent.engine.CliAuthStatus
import com.galiais.agent.engine.CodexAccountSessionItem
import com.galiais.agent.engine.CodexHookSummary
import com.galiais.agent.engine.CodexPluginSummary
import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ExperimentalFeatureItem
import com.galiais.agent.engine.McpServerSummary
import com.galiais.agent.engine.ModelCapability
import com.galiais.agent.engine.ModelOption
import com.galiais.agent.engine.ParsedProviderDraft
import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.ProviderBalanceSnapshot
import com.galiais.agent.engine.ProviderHealthSnapshot
import com.galiais.agent.engine.RateLimitSummary
import com.galiais.agent.engine.RoutingGroup
import com.galiais.agent.engine.RoutingTarget
import com.galiais.agent.engine.SkillSummary
import com.galiais.agent.engine.WEB_SEARCH_APIS
import com.galiais.agent.engine.buildProviderShareUri
import com.galiais.agent.engine.exportProvidersBundleJson
import com.galiais.agent.engine.newProviderId
import com.galiais.agent.engine.parseModelCatalogCapabilities
import com.galiais.agent.engine.parsePastedProvider
import com.galiais.agent.engine.parseProvidersBundleJson
import com.galiais.agent.engine.cleanStr
import com.galiais.agent.engine.str
import com.galiais.agent.engine.reasoningEfforts
import com.galiais.agent.engine.selectedModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal data class ProviderTestResult(val ok: Boolean, val latencyMs: Int?, val message: String)

private val claudeAliases = listOf(
    ModelOption("sonnet", "Sonnet（别名）"),
    ModelOption("sonnet[1m]", "Sonnet 1M（别名）"),
    ModelOption("opus", "Opus（别名）"),
    ModelOption("opus[1m]", "Opus 1M（别名）"),
    ModelOption("haiku", "Haiku（别名）"),
    ModelOption("fable", "Fable（别名）"),
)

/** 服务商中心（支持多协议端点、密钥池故障转移与跨服务商路由组）。 */
@Composable
fun ProvidersSettingsScreen(app: GaliaisApplication, snackbar: SnackbarHostState, onBack: () -> Unit) {
    val runtime by app.runtime.snapshot.collectAsState()
    val settings by app.settings.state.collectAsState()
    val hostPlugins by app.extensions.hostPlugins.collectAsState()
    val activePluginProtocols = remember(hostPlugins) {
        if (hostPlugins.safeMode) emptySet()
        else hostPlugins.translators.map { "plugin:${it.id.lowercase()}" }.toSet()
    }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    var activeTab by rememberSaveable { mutableStateOf("providers") } // "providers" | "groups"
    var editingProvider by remember { mutableStateOf<CustomProvider?>(null) }
    var addingProvider by remember { mutableStateOf(false) }
    var pendingImportDraft by remember { mutableStateOf<ParsedProviderDraft?>(null) }
    var deletingProvider by remember { mutableStateOf<CustomProvider?>(null) }
    var editingGroup by remember { mutableStateOf<RoutingGroup?>(null) }
    var addingGroup by remember { mutableStateOf(false) }
    var deletingGroup by remember { mutableStateOf<RoutingGroup?>(null) }
    var showImportDialog by remember { mutableStateOf(false) }
    var importJsonText by remember { mutableStateOf("") }
    var importError by remember { mutableStateOf<String?>(null) }
    var fetchedPicker by remember { mutableStateOf<Triple<CustomProvider, List<String>, Map<String, ModelCapability>>?>(null) }
    val testStatus = remember { mutableStateMapOf<String, ProviderTestResult>() }
    val busyActions = remember { mutableStateMapOf<String, String>() }
    val healthMap = remember { mutableStateMapOf<String, ProviderHealthSnapshot>() }
    val balanceMap = remember { mutableStateMapOf<String, ProviderBalanceSnapshot>() }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val incomingDeepLinkDraft by app.conversations.pendingProviderImport.collectAsState()

    LaunchedEffect(incomingDeepLinkDraft) {
        val draft = incomingDeepLinkDraft ?: return@LaunchedEffect
        app.conversations.consumePendingProviderImport(draft)
        activeTab = "providers"
        editingProvider = null
        pendingImportDraft = draft
        addingProvider = true
    }

    fun refreshHealth() {
        if (!runtime.ready) {
            healthMap.clear()
            return
        }
        scope.launch {
            val latest = runCatching { app.conversations.fetchProviderHealth() }.getOrDefault(emptyMap())
            healthMap.clear()
            healthMap.putAll(latest)
        }
    }

    LaunchedEffect(runtime.ready, settings.providers, settings.routingGroups) {
        if (!runtime.ready) {
            healthMap.clear()
            balanceMap.clear()
        } else {
            val latest = runCatching { app.conversations.fetchProviderHealth() }.getOrDefault(emptyMap())
            healthMap.clear()
            healthMap.putAll(latest)
            val bals = runCatching { app.conversations.fetchAllProviderBalances(force = false) }.getOrDefault(emptyMap())
            balanceMap.clear()
            balanceMap.putAll(bals)
        }
    }

    SubPageScaffold(
        title = "服务商",
        onBack = onBack,
        snackbar = snackbar,
        actions = {
            if (settings.providers.isNotEmpty() || settings.routingGroups.isNotEmpty()) {
                CompactActionButton(text = "导出", onClick = {
                    val json = exportProvidersBundleJson(settings.providers, settings.routingGroups)
                    scope.launch {
                        clipboard.setClipEntry(ClipData.newPlainText("solbraid-providers.json", json).toClipEntry())
                        app.conversations.notify("已复制服务商配置 JSON（不含明文 API Key）")
                    }
                })
            }
            CompactActionButton(text = "导入", tonal = true, onClick = {
                importError = null
                showImportDialog = true
            })
        },
        floatingActionButton = {
            PrimaryFab(
                text = if (activeTab == "groups") "新建路由组" else "添加服务商",
                icon = GaliaisIcons.Add,
                onClick = { if (activeTab == "groups") addingGroup = true else addingProvider = true },
            )
        },
    ) {
        if (!runtime.ready) {
            CrispCard(background = G.surfaceSubtle) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "运行环境未启动，启动后可拉取模型与连通性测试。",
                        style = MaterialTheme.typography.bodySmall,
                        color = G.inkMuted,
                        modifier = Modifier.weight(1f),
                    )
                    TagPill(
                        text = if (runtime.busy) "启动中…" else "启动环境",
                        fg = if (!runtime.busy && runtime.bound) G.onAccent else G.inkSubtle,
                        bg = if (!runtime.busy && runtime.bound) G.accent else G.surface,
                        onClick = if (!runtime.busy && runtime.bound) app.runtime::start else null,
                    )
                }
            }
        }

        val allProvidersList = settings.providers
        val resolveRouteLabel: (String?, String) -> Pair<String, Boolean> = { pid, officialLabel ->
            if (pid.isNullOrBlank()) officialLabel to false
            else {
                val p = settings.provider(pid)
                val g = settings.routingGroups.firstOrNull { it.virtualProviderId == pid }
                (g?.name ?: p?.name ?: "已删除") to true
            }
        }
        if (allProvidersList.isNotEmpty() || settings.routingGroups.isNotEmpty()) {
            val (codexLbl, codexCustom) = resolveRouteLabel(settings.codexProviderId, "OpenAI 官方")
            val (claudeLbl, claudeCustom) = resolveRouteLabel(settings.claudeProviderId, "Anthropic 官方")
            val (agyLbl, agyCustom) = resolveRouteLabel(settings.agentProviders["antigravity"], "Antigravity 官方")
            ActiveProviderRoutingOverview(
                codexLabel = codexLbl,
                codexCustom = codexCustom,
                claudeLabel = claudeLbl,
                claudeCustom = claudeCustom,
                agyLabel = agyLbl,
                agyCustom = agyCustom,
            )
        }

        SegmentedPillBar(
            options = listOf(
                "providers" to "服务商 (${allProvidersList.size})",
                "groups" to "路由组 (${settings.routingGroups.size})",
            ),
            selected = activeTab,
            onSelect = { activeTab = it },
        )
        if (activeTab == "providers" && allProvidersList.size >= 4) {
            SearchBar(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = "搜索服务商名称、域名、协议或模型…",
            )
        }

        Box(Modifier.fillMaxWidth().defaultMinSize(minHeight = 260.dp)) {
            KeepAliveTabHost(activeTab = activeTab, modifier = Modifier.fillMaxWidth()) { currentTab ->
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(D.space(10.dp))) {
                    if (currentTab == "groups") {
            if (settings.routingGroups.isEmpty()) {
                EmptyStateView(
                    icon = GaliaisIcons.SwapHoriz,
                    title = "尚未创建路由组",
                    description = "按主备、轮询或最低费率编排多节点路由。",
                    actionLabel = "新建路由组",
                    onAction = { addingGroup = true },
                )
            } else {
                SectionLabel("已配置路由组（${settings.routingGroups.size}）")
                settings.routingGroups.forEach { group ->
                    val vid = group.virtualProviderId
                    val isCodex = settings.codexProviderId == vid
                    val isClaude = settings.claudeProviderId == vid
                    val isAgy = settings.agentProviders["antigravity"] == vid
                    RoutingGroupListCard(
                        group = group,
                        resolveProvider = settings::provider,
                        activePluginProtocols = activePluginProtocols,
                        isCodex = isCodex,
                        isClaude = isClaude,
                        isAgy = isAgy,
                        onEdit = { editingGroup = group },
                        onDelete = { deletingGroup = group },
                        onToggleCodex = { app.settings.setCodexProvider(if (isCodex) null else vid) },
                        onToggleClaude = { app.settings.setClaudeProvider(if (isClaude) null else vid) },
                        onToggleAgy = { app.settings.setAgentProvider("antigravity", if (isAgy) null else vid) },
                    )
                }
            }
        } else if (settings.providers.isEmpty()) {
            EmptyStateView(
                icon = GaliaisIcons.Plug,
                title = "尚未添加服务商",
                description = "配置自定义 API 端点、模型与密钥。",
                actionLabel = "添加服务商",
                onAction = { addingProvider = true },
            )
        } else {
            val filteredProviders = remember(settings.providers, searchQuery) {
                settings.providers.filter { matchesProviderQuery(it, searchQuery) }
            }
            if (filteredProviders.isEmpty()) {
                CrispCard(background = G.surfaceSubtle) {
                    Text("未找到与「${searchQuery.trim()}」匹配的服务商。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                }
            }
            if (filteredProviders.isNotEmpty()) {
                SectionLabel("自定义服务商（${filteredProviders.size}）")
                filteredProviders.forEach { provider ->
                    val pIdx = settings.providers.indexOfFirst { it.id == provider.id }
                    val isCodexDefault = settings.codexProviderId == provider.id
                    val isClaudeDefault = settings.claudeProviderId == provider.id
                    val isAgyDefault = settings.agentProviders["antigravity"] == provider.id
                    val busyAction = busyActions[provider.id]

                    fun runFetchModels() {
                        if (!runtime.ready || busyAction != null) return
                        busyActions[provider.id] = "fetch"
                        scope.launch {
                            try {
                                val res = app.conversations.testProvider(provider, null)
                                val ms = res.optInt("latencyMs")
                                val count = res.optInt("modelCount")
                                val remoteArr = res.optJSONArray("models")
                                val remoteList = buildList {
                                    if (remoteArr != null) {
                                        for (i in 0 until remoteArr.length()) {
                                            val m = remoteArr.optString(i).trim()
                                            if (m.isNotEmpty()) add(m)
                                        }
                                    }
                                }
                                testStatus[provider.id] = ProviderTestResult(true, ms, "已获取 $count 个模型 · $ms ms")
                                if (remoteList.isNotEmpty()) {
                                    fetchedPicker = Triple(provider, remoteList, parseModelCatalogCapabilities(res.optJSONArray("catalog")))
                                }
                            } catch (e: Exception) {
                                testStatus[provider.id] = ProviderTestResult(false, null, "连接失败：${e.message}")
                            } finally {
                                busyActions.remove(provider.id)
                            }
                        }
                    }

                    fun runPingProvider() {
                        if (!runtime.ready || busyAction != null) return
                        busyActions[provider.id] = "ping"
                        scope.launch {
                            try {
                                val res = app.conversations.pingProvider(provider, null)
                                val ttft = res.optInt("ttftMs")
                                val ms = res.optInt("latencyMs")
                                val m = res.optString("mappedModel").ifBlank { res.optString("model") }
                                val prev = res.optString("preview")
                                testStatus[provider.id] = ProviderTestResult(true, ms, "实测成功（$m）· TTFT ${ttft}ms / 总 ${ms}ms" + if (prev.isNotBlank()) " · 「$prev」" else "")
                            } catch (e: Exception) {
                                testStatus[provider.id] = ProviderTestResult(false, null, "推理实测失败：${e.message}")
                            } finally {
                                busyActions.remove(provider.id)
                                refreshHealth()
                            }
                        }
                    }

                    CustomProviderListCard(
                        provider = provider,
                        index = pIdx,
                        totalCount = settings.providers.size,
                        isCodex = isCodexDefault,
                        isClaude = isClaudeDefault,
                        isAgy = isAgyDefault,
                        activePluginProtocols = activePluginProtocols,
                        runtimeReady = runtime.ready,
                        busyAction = busyAction,
                        status = testStatus[provider.id],
                        health = healthMap[provider.id],
                        balance = balanceMap[provider.id],
                        onEdit = { editingProvider = provider },
                        onToggleEnabled = { on -> app.conversations.saveProvider(provider.copy(enabled = on), null) },
                        onFetchModels = ::runFetchModels,
                        onPing = ::runPingProvider,
                        onRefreshBalance = {
                            if (!runtime.ready || busyAction != null) return@CustomProviderListCard
                            busyActions[provider.id] = "balance"
                            scope.launch {
                                runCatching { app.conversations.fetchProviderBalance(provider, force = true) }
                                    .onSuccess { bal ->
                                        balanceMap[provider.id] = bal
                                        if (bal.ok) app.conversations.notify("「${provider.name}」余额：${bal.display}")
                                        else app.conversations.notify(bal.error.ifBlank { "未识别到余额接口" })
                                    }
                                    .onFailure { app.conversations.notify("余额查询失败：${it.message}") }
                                busyActions.remove(provider.id)
                            }
                        },
                        onCopyShareLink = {
                            val link = buildProviderShareUri(provider)
                            scope.launch {
                                clipboard.setClipEntry(ClipData.newPlainText("solbraid-provider-link", link).toClipEntry())
                                app.conversations.notify("已复制安全分享链接（不含 API Key）")
                            }
                        },
                        onMoveUp = { app.conversations.moveProvider(provider.id, -1) },
                        onMoveDown = { app.conversations.moveProvider(provider.id, +1) },
                        onDuplicate = {
                            val copyName = ("${provider.name} 副本").take(80)
                            val clone = provider.copy(id = newProviderId(), name = copyName)
                            val keys = app.settings.providerApiKeys(provider.id)
                            app.conversations.saveProvider(clone, apiKey = keys.firstOrNull(), apiKeysPool = keys)
                            app.conversations.notify("已复制为「$copyName」")
                        },
                        onResetCooldowns = {
                            scope.launch {
                                runCatching { app.conversations.resetProviderCooldowns(provider.id) }
                                    .onSuccess {
                                        app.conversations.notify("已恢复「${provider.name}」冷却密钥")
                                        refreshHealth()
                                    }
                                    .onFailure { app.conversations.notify("恢复失败：${it.message}") }
                            }
                        },
                        onDelete = { deletingProvider = provider },
                        onDismissStatus = { testStatus.remove(provider.id) },
                        onToggleCodex = { app.settings.setCodexProvider(if (isCodexDefault) null else provider.id) },
                        onToggleClaude = { app.settings.setClaudeProvider(if (isClaudeDefault) null else provider.id) },
                        onToggleAgy = { app.settings.setAgentProvider("antigravity", if (isAgyDefault) null else provider.id) },
                    )
                }
            }
        }
                }
            }
        }
        Spacer(Modifier.height(72.dp))
    }

    if (addingProvider || editingProvider != null) {
        ProviderEditorDialog(
            app = app,
            initial = editingProvider,
            importedDraft = if (editingProvider == null) pendingImportDraft else null,
            onDismiss = { addingProvider = false; editingProvider = null; pendingImportDraft = null },
        ) { saved ->
            addingProvider = false; editingProvider = null; pendingImportDraft = null
            app.conversations.notify("已保存服务商「${saved.name}」")
        }
    }

    if (addingGroup || editingGroup != null) {
        RoutingGroupEditorDialog(
            providers = settings.providers,
            initial = editingGroup,
            onDismiss = { addingGroup = false; editingGroup = null },
            onSave = { group ->
                app.conversations.saveRoutingGroup(group)
                addingGroup = false; editingGroup = null
                app.conversations.notify("已保存路由组「${group.name}」")
            },
        )
    }

    deletingGroup?.let { target ->
        GaliaisConfirmDialog(
            title = "删除路由组？",
            message = "将删除路由组「${target.name}」，不会删除其中的服务商。",
            confirmText = "删除",
            danger = true,
            onConfirm = {
                app.conversations.deleteRoutingGroup(target.id)
                deletingGroup = null
                app.conversations.notify("已删除路由组「${target.name}」")
            },
            onDismiss = { deletingGroup = null },
        )
    }

    if (showImportDialog) {
        GaliaisAlertDialog(
            title = "智能导入服务商",
            onDismissRequest = { showImportDialog = false },
            confirmText = "识别并导入",
            confirmEnabled = importJsonText.isNotBlank(),
            onConfirm = {
                val bundleAttempt = runCatching { parseProvidersBundleJson(importJsonText) }
                if (bundleAttempt.isSuccess) {
                    val (providers, groups) = bundleAttempt.getOrThrow()
                    if (providers.size == 1 && groups.isEmpty() && !importJsonText.trim().startsWith("[") && !importJsonText.contains("\"providers\"")) {
                        val draft = parsePastedProvider(importJsonText)
                        if (draft != null) {
                            showImportDialog = false
                            importJsonText = ""
                            pendingImportDraft = draft
                            editingProvider = null
                            addingProvider = true
                            return@GaliaisAlertDialog
                        }
                    }
                    providers.forEach { p -> app.conversations.saveProvider(p, null) }
                    groups.forEach { g -> app.conversations.saveRoutingGroup(g) }
                    showImportDialog = false
                    importJsonText = ""
                    app.conversations.notify("已导入 ${providers.size} 个服务商" + if (groups.isNotEmpty()) "与 ${groups.size} 个路由组" else "")
                } else {
                    val smartDraft = parsePastedProvider(importJsonText)
                    if (smartDraft != null) {
                        showImportDialog = false
                        importJsonText = ""
                        pendingImportDraft = smartDraft
                        editingProvider = null
                        addingProvider = true
                    } else {
                        importError = "未能识别有效配置：支持 JSON 导出包、cURL、.env、Claude settings、OpenCode、solbraid:// 链接或“地址+Key”"
                    }
                }
            },
        ) {
            Text("支持直接粘贴 Solbraid 导出 JSON、cURL 命令、.env / export、Claude settings.json、opencode.json、solbraid:// 分享链接或普通“地址 + API Key”。单条配置将打开编辑确认页。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
            GaliaisTextField(
                value = importJsonText,
                onValueChange = { importJsonText = it; importError = null },
                label = { Text("粘贴任意服务商配置 / 链接 / cURL") },
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                minLines = 4,
                maxLines = 8,
                modifier = Modifier.fillMaxWidth(),
            )
            importError?.let { err ->
                Text(err, style = MaterialTheme.typography.labelSmall, color = G.danger)
            }
        }
    }

    fetchedPicker?.let { (targetProvider, remoteModels, remoteCapabilities) ->
        RemoteModelPickerDialog(
            remote = remoteModels,
            existing = targetProvider.models.toSet(),
            onDismiss = { fetchedPicker = null },
            onConfirm = { chosen ->
                val remoteSet = remoteModels.map { it.trim() }.toHashSet()
                val manualKept = targetProvider.models.filterNot { it.trim() in remoteSet }
                val merged = (manualKept + chosen).distinct()
                // Fetched catalog fills the fields the user has not set; explicit values stay.
                val inheritedCapabilities = remoteCapabilities
                    .filterKeys { it in chosen }
                    .mapValues { (id, capability) -> targetProvider.modelCapabilities[id]?.mergedWith(capability) ?: capability }
                    .filterValues { !it.isEmpty }
                runCatching {
                    app.conversations.saveProvider(
                        targetProvider.copy(models = merged, modelCapabilities = targetProvider.modelCapabilities + inheritedCapabilities),
                        null,
                    )
                    app.conversations.notify("已保存 ${merged.size} 个所选模型到「${targetProvider.name}」")
                }.onFailure {
                    app.conversations.notify("保存模型失败：${it.message}")
                }
                fetchedPicker = null
            },
        )
    }

    deletingProvider?.let { target ->
        GaliaisConfirmDialog(
            title = "删除服务商？",
            message = "将删除「${target.name}」及其加密保存的全部 API Key。",
            confirmText = "删除",
            danger = true,
            onConfirm = {
                app.conversations.deleteProvider(target.id)
                deletingProvider = null
                app.conversations.notify("已删除服务商「${target.name}」")
            },
            onDismiss = { deletingProvider = null },
        )
    }
}

@Composable
private fun RoutingGroupEditorDialog(
    providers: List<CustomProvider>,
    initial: RoutingGroup?,
    onDismiss: () -> Unit,
    onSave: (RoutingGroup) -> Unit,
) {
    val id = remember(initial) { initial?.id ?: newProviderId() }
    var name by remember(initial) { mutableStateOf(initial?.name ?: "") }
    var strategy by remember(initial) { mutableStateOf(initial?.strategy ?: "failover") }
    var targets by remember(initial) { mutableStateOf(initial?.targets ?: emptyList()) }
    var pickProviderId by remember(providers) { mutableStateOf(providers.firstOrNull { it.enabled }?.id ?: providers.firstOrNull()?.id ?: "") }
    var pickModel by remember(pickProviderId, providers) {
        mutableStateOf(providers.firstOrNull { it.id == pickProviderId }?.models?.firstOrNull() ?: "")
    }
    val pickedProvider = providers.firstOrNull { it.id == pickProviderId }

    GaliaisSheetScaffold(
        title = if (initial == null) "新建路由组" else "编辑路由组",
        onDismiss = onDismiss,
        footer = {
            SecondaryPillButton("取消", onClick = onDismiss)
            PrimaryPillButton(
                text = "保存路由组",
                modifier = Modifier.weight(1f),
                enabled = name.isNotBlank() && targets.isNotEmpty(),
                onClick = { onSave(RoutingGroup(id = id, name = name.trim(), strategy = strategy, targets = targets)) },
            )
        },
    ) {
        CrispCard(padding = PaddingValues(13.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                GaliaisTextField(
                    value = name,
                    onValueChange = { name = it.take(60) },
                    label = { Text("路由组名称（如：主力编程高可用）") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("调度策略", style = MaterialTheme.typography.labelMedium, color = G.ink)
                SegmentedPillBar(
                    options = listOf("failover" to "主备故障转移", "round_robin" to "轮询均衡", "cheapest" to "最低费率"),
                    selected = strategy,
                    onSelect = { strategy = it },
                )
                Text(
                    when (strategy) {
                        "round_robin" -> "按权重轮询，点击权重标签可切换 1x–5x。"
                        "cheapest" -> "优先低费率节点，故障自动回退。"
                        else -> "按序请求，异常时自动故障转移。"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = G.inkMuted,
                )
            }
        }

        CrispCard(padding = PaddingValues(13.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text("添加目标节点", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, color = G.ink)
                if (providers.isEmpty()) {
                    Text("请先在「服务商」页添加至少 1 个服务商。", style = MaterialTheme.typography.bodySmall, color = G.warning)
                } else {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        providers.forEach { p ->
                            val chipLabel = if (!p.enabled) "${p.name}(已停用)" else p.name
                            SelectableChip(chipLabel, selected = pickProviderId == p.id, onClick = {
                                pickProviderId = p.id
                                pickModel = p.models.firstOrNull() ?: ""
                            })
                        }
                    }
                    if (pickedProvider != null && (!pickedProvider.enabled || (pickedProvider.authMode != ProviderAuthMode.NONE && !pickedProvider.hasApiKey))) {
                        Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.warningTint) {
                            Text(
                                if (!pickedProvider.enabled) "「${pickedProvider.name}」已停用，路由时将跳过。"
                                else "「${pickedProvider.name}」未设置 API Key。",
                                style = MaterialTheme.typography.labelSmall,
                                color = G.warning,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                            )
                        }
                    }
                    if (pickedProvider != null && pickedProvider.models.isNotEmpty()) {
                        ModelPickerRow(
                            label = "从服务商已启用模型中选择",
                            current = pickModel.ifBlank { null },
                            options = pickedProvider.models.map { ModelOption(it, it) },
                            allowDefault = false,
                        ) { selected ->
                            if (selected != null) pickModel = selected
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GaliaisTextField(
                            value = pickModel,
                            onValueChange = { pickModel = it.trim() },
                            label = { Text("目标模型 ID") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.weight(1f),
                        )
                        PrimaryPillButton("加入", enabled = pickProviderId.isNotBlank() && pickModel.isNotBlank(), onClick = {
                            targets = targets + RoutingTarget(pickProviderId, pickModel.trim(), weight = 1)
                        })
                    }
                }
            }
        }

        if (targets.isNotEmpty()) {
            CrispCard(padding = PaddingValues(13.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("路由节点（${targets.size}）", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, color = G.ink)
                    targets.forEachIndexed { idx, t ->
                        val p = providers.firstOrNull { it.id == t.providerId }
                        val pName = p?.name ?: t.providerId
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = D.shape(9.dp),
                            color = G.surfaceSubtle,
                            border = BorderStroke(D.hairline, G.border),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    "${idx + 1}",
                                    fontFamily = Mono,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = G.accent,
                                )
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                    Text(pName, style = MaterialTheme.typography.labelMedium, color = if (p == null || !p.enabled) G.inkSubtle else G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(t.model, fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (strategy == "round_robin") {
                                    CompactActionButton(text = "${t.weight}x", tonal = true, onClick = {
                                        val nextWeight = if (t.weight >= 5) 1 else t.weight + 1
                                        targets = targets.mapIndexed { i, item -> if (i == idx) item.copy(weight = nextWeight) else item }
                                    })
                                }
                                if (idx > 0) {
                                    IconButton(
                                        onClick = {
                                            val list = targets.toMutableList()
                                            val cur = list.removeAt(idx)
                                            list.add(idx - 1, cur)
                                            targets = list
                                        },
                                        modifier = Modifier.size(28.dp),
                                    ) {
                                        Icon(GaliaisIcons.ArrowUp, contentDescription = "上移", tint = G.inkMuted, modifier = Modifier.size(14.dp))
                                    }
                                }
                                if (idx < targets.lastIndex) {
                                    IconButton(
                                        onClick = {
                                            val list = targets.toMutableList()
                                            val cur = list.removeAt(idx)
                                            list.add(idx + 1, cur)
                                            targets = list
                                        },
                                        modifier = Modifier.size(28.dp),
                                    ) {
                                        Icon(GaliaisIcons.ArrowDown, contentDescription = "下移", tint = G.inkMuted, modifier = Modifier.size(14.dp))
                                    }
                                }
                                IconButton(
                                    onClick = { targets = targets.filterIndexed { i, _ -> i != idx } },
                                    modifier = Modifier.size(38.dp),
                                ) {
                                    Icon(GaliaisIcons.Trash, contentDescription = "移除", tint = G.danger, modifier = Modifier.size(14.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Codex 设置专属设置子页面。 */
@Composable
fun CodexSettingsScreen(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onOpenProviders: () -> Unit,
    onOpenExtensions: () -> Unit = {},
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val settings by app.settings.state.collectAsState()
    val accountVersion by app.conversations.codex.accountVersion.collectAsState()
    val loginFlow by app.conversations.codex.loginFlow.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    var account by remember { mutableStateOf<String?>(null) }
    var accountSessions by remember { mutableStateOf<List<CodexAccountSessionItem>>(emptyList()) }
    var codexModels by remember { mutableStateOf<List<ModelOption>>(emptyList()) }
    var mcpServers by remember { mutableStateOf<List<McpServerSummary>>(emptyList()) }
    var skills by remember { mutableStateOf<List<SkillSummary>>(emptyList()) }
    var nativeHooks by remember { mutableStateOf<List<CodexHookSummary>>(emptyList()) }
    var nativePlugins by remember { mutableStateOf<List<CodexPluginSummary>>(emptyList()) }
    var codexApps by remember { mutableStateOf<List<com.galiais.agent.engine.CodexAppSummary>>(emptyList()) }
    var inspectingPluginDetail by remember { mutableStateOf<com.galiais.agent.engine.CodexPluginDetail?>(null) }
    var addMarketplaceDialog by remember { mutableStateOf(false) }
    var pluginActionBusy by remember { mutableStateOf<String?>(null) }
    var rateLimits by remember { mutableStateOf<List<RateLimitSummary>>(emptyList()) }
    var expFeatures by remember { mutableStateOf<List<ExperimentalFeatureItem>>(emptyList()) }
    var reloadingMcp by remember { mutableStateOf(false) }
    var codexKey by remember { mutableStateOf("") }

    fun report(action: String, block: suspend () -> Unit) = scope.launch {
        try { block() }
        catch (cancel: CancellationException) { throw cancel }
        catch (e: Exception) { app.conversations.notify("$action：${e.message}") }
    }

    LaunchedEffect(runtime.ready, accountVersion) {
        if (!runtime.ready) {
            account = null; accountSessions = emptyList(); mcpServers = emptyList(); skills = emptyList()
            nativeHooks = emptyList(); nativePlugins = emptyList(); codexApps = emptyList(); rateLimits = emptyList(); expFeatures = emptyList()
            return@LaunchedEffect
        }
        account = try {
            val result = app.conversations.codex.account()
            val value = result.optJSONObject("account")
            when (value?.cleanStr("type")) {
                null -> if (result.optBoolean("requiresOpenaiAuth")) "未登录" else "无需登录"
                "apiKey" -> "已使用 API Key 登录"
                "chatgpt" -> "ChatGPT 账号" + (value.cleanStr("email")?.let { " · $it" } ?: "")
                else -> value.cleanStr("type") ?: "已登录"
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (e: Exception) { "读取失败：${e.message}" }
        accountSessions = try { app.conversations.codex.accountSessions() } catch (_: Exception) { emptyList() }
        mcpServers = try { app.conversations.codex.mcpServers() } catch (_: Exception) { emptyList() }
        skills = try { app.conversations.codex.skills(settings.defaultCwd) } catch (_: Exception) { emptyList() }
        nativeHooks = try { app.conversations.codex.listHooks() } catch (_: Exception) { emptyList() }
        nativePlugins = try { app.conversations.codex.listNativePlugins(settings.defaultCwd) } catch (_: Exception) { emptyList() }
        codexApps = try { app.conversations.codex.listApps() } catch (_: Exception) { emptyList() }
        rateLimits = try { app.conversations.codex.rateLimits() } catch (_: Exception) { emptyList() }
        expFeatures = try { app.conversations.codex.experimentalFeatures() } catch (_: Exception) { emptyList() }
    }

    val codexProvider = settings.provider(settings.codexProviderId)
    var codexLoading by remember { mutableStateOf(false) }
    LaunchedEffect(runtime.ready, settings.codexProviderId, settings.provider(settings.codexProviderId), accountVersion) {
        if (!runtime.ready) { codexModels = emptyList(); return@LaunchedEffect }
        codexLoading = true
        try { codexModels = app.conversations.codex.models(null) }
        catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) { app.conversations.notify("读取 Codex 模型选项失败：${error.message}") }
        finally { codexLoading = false }
    }
    val codexModelOption = codexModels.selectedModel(settings.codexModel ?: codexProvider?.models?.firstOrNull())

    SubPageScaffold(title = "Codex 设置", onBack = onBack, snackbar = snackbar, loading = codexLoading) {
        CrispCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AgentAppIcon(engine = EngineKind.CODEX, size = 42.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("OpenAI Codex CLI", style = MaterialTheme.typography.titleMedium, color = G.ink, fontWeight = FontWeight.SemiBold)
                    Text("配置模型、审批和工具", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                }
            }
        }
        CrispCard { CliUpdateControls(app, "codex") }
        AgentConfigurationEntry(app, "codex")
        ProviderModelEffortsCard(app, "codex")
        AgentMultiAccountPoolCard(
            app = app,
            agentId = "codex",
            refreshTrigger = accountVersion,
            onAccountChanged = { app.conversations.codex.notifyAccountChanged() },
        )
        SectionLabel("模型与接入方式")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ProviderPickerRow("默认服务商", settings.codexProviderId, "OpenAI", settings.allSelectableProviders()) { app.settings.setCodexProvider(it) }
                Hairline()
                if (codexProvider == null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("账号：${account ?: if (runtime.busy) "运行环境启动中…" else "运行环境未就绪"}", style = MaterialTheme.typography.bodyMedium, color = G.ink, modifier = Modifier.weight(1f))
                        if (!runtime.ready && !runtime.busy && runtime.bound) {
                            TagPill("启动环境", fg = G.onAccent, bg = G.accent, onClick = app.runtime::start)
                        }
                        if (runtime.ready && account != null && account != "未登录" && !account!!.startsWith("读取失败")) {
                            CompactActionButton(text = "退出登录", danger = true, onClick = {
                                report("退出失败") { app.conversations.codex.logout(); app.conversations.notify("已退出 Codex 账号") }
                            })
                        }
                    }
                    if (runtime.ready && accountSessions.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("已保存账号会话（${accountSessions.size}，点击快切）", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                accountSessions.forEach { sess ->
                                    val baseLabel = buildString {
                                        append(sess.email ?: sess.label)
                                        if (!sess.workspaceName.isNullOrBlank()) {
                                            append(" · ")
                                            append(sess.workspaceName)
                                        }
                                    }
                                    TagPill(
                                        text = baseLabel + if (sess.active) " (当前)" else "",
                                        fg = if (sess.active) G.onAccent else G.ink,
                                        bg = if (sess.active) G.codex else G.surfaceSubtle,
                                        border = if (sess.active) null else G.border,
                                        onClick = if (!sess.active) ({
                                            report("切换账号失败") {
                                                val authUrl = app.conversations.codex.switchAccountSession(sess.id, sess.accountId)
                                                if (!authUrl.isNullOrBlank()) {
                                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authUrl))) }
                                                    app.conversations.notify("请在浏览器中完成工作区 SSO 授权")
                                                } else {
                                                    app.conversations.notify("已切换 Codex 账号：$baseLabel")
                                                }
                                            }
                                        }) else null,
                                    )
                                }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PrimaryPillButton(
                            text = "设备码登录",
                            solid = true,
                            enabled = runtime.ready && loginFlow?.running != true,
                            onClick = {
                                report("启动设备码登录失败") {
                                    val flow = app.conversations.codex.startDeviceCodeLogin()
                                    if (!flow.userCode.isNullOrBlank()) {
                                        clipboard.setClipEntry(ClipData.newPlainText("deviceCode", flow.userCode).toClipEntry())
                                        app.conversations.notify("设备码 ${flow.userCode} 已复制，请打开验证页完成授权")
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        SecondaryPillButton(
                            text = "浏览器 OAuth",
                            enabled = runtime.ready && loginFlow?.running != true,
                            onClick = {
                                report("启动 OAuth 登录失败") {
                                    val flow = app.conversations.codex.startChatGptOAuthLogin()
                                    flow.authUrl?.let { url ->
                                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    loginFlow?.takeIf { it.running || it.error != null }?.let { flow ->
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = D.shape(10.dp),
                            color = if (flow.error != null) G.dangerTint else G.codexTint,
                            border = BorderStroke(0.75.dp, if (flow.error != null) G.danger.copy(alpha = 0.35f) else G.codex.copy(alpha = 0.35f)),
                        ) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(
                                        when {
                                            flow.error != null -> "授权失败：${flow.error}"
                                            flow.type == "chatgptDeviceCode" -> "等待设备码授权…"
                                            else -> "请在浏览器完成授权…"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (flow.error != null) G.danger else G.codex,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (!flow.running) {
                                        CompactActionButton(text = "关闭", onClick = { app.conversations.codex.dismissLoginError() })
                                    }
                                }
                                if (flow.running) {
                                    flow.userCode?.let { code ->
                                        Surface(shape = D.shape(8.dp), color = G.surface) {
                                            Row(
                                                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                SelectionContainer(Modifier.weight(1f)) {
                                                    Text(code, fontFamily = Mono, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = G.ink, letterSpacing = 1.5.sp)
                                                }
                                                CompactActionButton(text = "复制代码", tonal = true, onClick = {
                                                    scope.launch {
                                                        clipboard.setClipEntry(ClipData.newPlainText("deviceCode", code).toClipEntry())
                                                        app.conversations.notify("已复制设备码：$code")
                                                    }
                                                })
                                            }
                                        }
                                    }
                                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        flow.authUrl?.let { url ->
                                            PrimaryPillButton(
                                                text = if (flow.userCode != null) "复制并打开验证页" else "打开授权页面",
                                                solid = true,
                                                onClick = {
                                                    scope.launch {
                                                        flow.userCode?.let { clipboard.setClipEntry(ClipData.newPlainText("deviceCode", it).toClipEntry()) }
                                                    }
                                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                                                },
                                                modifier = Modifier.fillMaxWidth(),
                                            )
                                        }
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            flow.authUrl?.let { url ->
                                                SecondaryPillButton(
                                                    text = "复制链接",
                                                    onClick = {
                                                        scope.launch {
                                                            clipboard.setClipEntry(ClipData.newPlainText("authUrl", url).toClipEntry())
                                                            app.conversations.notify("已复制授权链接")
                                                        }
                                                    },
                                                    modifier = Modifier.weight(1f),
                                                )
                                            }
                                            SecondaryPillButton(
                                                text = "取消登录",
                                                danger = true,
                                                onClick = {
                                                    report("取消登录失败") { app.conversations.codex.cancelLogin() }
                                                },
                                                modifier = Modifier.weight(1f),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Hairline()
                    Text("或使用 OpenAI API Key 登录", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                    GaliaisTextField(
                        value = codexKey,
                        onValueChange = { codexKey = it.trim() },
                        label = { Text("OpenAI API Key") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    PrimaryPillButton(
                        text = "用 Key 登录",
                        enabled = runtime.ready && codexKey.isNotBlank(),
                        onClick = {
                            val key = codexKey; codexKey = ""
                            report("Codex 登录失败") { app.conversations.codex.loginWithApiKey(key); app.conversations.notify("Codex 已登录") }
                        },
                    )
                    Text("订阅账号推荐设备码登录；API Key 仅保存在本机。", style = MaterialTheme.typography.bodySmall, color = G.inkSubtle)
                    ModelPickerRow("默认模型", settings.codexModel, codexModels) { app.settings.setCodexModel(it) }
                } else {
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.codexTint) {
                        Text(
                            "使用「${codexProvider.name}」，无需登录 OpenAI。",
                            style = MaterialTheme.typography.bodySmall,
                            color = G.codex,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                    val options = codexModels.ifEmpty { codexProvider.models.map { ModelOption(it, it) } }
                    ModelPickerRow("默认模型", settings.codexModel ?: codexProvider.models.firstOrNull(), options, allowDefault = false) { app.settings.setCodexModel(it) }
                    if (options.isEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("该服务商尚未配置模型。", style = MaterialTheme.typography.bodySmall, color = G.danger, modifier = Modifier.weight(1f))
                            TagPill("管理服务商", fg = G.accent, bg = G.accentContainer, onClick = onOpenProviders)
                        }
                    }
                }
                val efforts = codexModelOption?.reasoningEfforts().orEmpty()
                var showCodexCustomEffort by remember { mutableStateOf(false) }
                var showCodexCustomTier by remember { mutableStateOf(false) }
                if (efforts.isNotEmpty() || settings.codexEffort != null) {
                    Hairline()
                    AgentOptionChips(
                        title = "默认推理强度",
                        options = listOf(null to "默认") + efforts.map { it to effortLabel(it) },
                        selected = settings.codexEffort,
                        enabled = true,
                        onManageCustom = if (codexProvider != null) ({ showCodexCustomEffort = true }) else null,
                        onSelect = app.settings::setCodexEffort,
                    )
                }
                val codexTiers = if (codexProvider != null) {
                    codexModelOption?.serviceTiers.orEmpty()
                } else {
                    com.galiais.agent.engine.mergeServiceTiers(
                        codexModelOption?.serviceTiers.orEmpty(),
                        emptyList(),
                        includeBuiltinDefaults = true,
                    )
                }
                if (codexTiers.isNotEmpty() || settings.codexServiceTier != null) {
                    AgentOptionChips(
                        title = "默认速度档位",
                        options = listOf(null to "默认") + codexTiers.map { it.id to serviceTierLabel(it.id, it.name) },
                        selected = settings.codexServiceTier,
                        enabled = true,
                        onManageCustom = if (codexProvider != null) ({ showCodexCustomTier = true }) else null,
                        onSelect = app.settings::setCodexServiceTier,
                    )
                }
                if (showCodexCustomEffort) {
                    CustomModelOptionDialog(
                        title = "自定义推理强度",
                        placeholder = "例如：deep、turbo、xhigh",
                        hint = "添加后全局可用，点击已添加标签可删除。",
                        customItems = settings.customReasoningEfforts,
                        onAdd = { raw ->
                            val added = app.settings.addCustomReasoningEffort(raw)
                            app.settings.setCodexEffort(added)
                            app.conversations.notify("已添加默认推理强度：$added")
                        },
                        onDelete = { value ->
                            app.conversations.removeCustomReasoningEffort(value)
                            app.conversations.notify("已删除自定义推理强度：$value")
                        },
                        onDismiss = { showCodexCustomEffort = false },
                    )
                }
                if (showCodexCustomTier) {
                    CustomModelOptionDialog(
                        title = "自定义速度档位",
                        placeholder = "例如：ultrafast、turbo、batch",
                        hint = "已内置 Fast、Ultrafast、Flex；可继续添加服务商支持的速度档位，点击已添加标签可删除。",
                        customItems = settings.customServiceTiers,
                        onAdd = { raw ->
                            val added = app.settings.addCustomServiceTier(raw)
                            app.settings.setCodexServiceTier(added)
                            app.conversations.notify("已添加默认速度档位：${serviceTierLabel(added)}")
                        },
                        onDelete = { value ->
                            app.conversations.removeCustomServiceTier(value)
                            app.conversations.notify("已删除自定义速度档位：$value")
                        },
                        onDismiss = { showCodexCustomTier = false },
                    )
                }
                AgentOptionChips("默认工作模式", listOf("default" to "执行", "plan" to "计划"), settings.codexCollaborationMode) {
                    if (it != null) app.settings.setCodexCollaborationMode(it)
                }
                AgentOptionChips("网页搜索", listOf(null to "默认", "disabled" to "关闭", "cached" to "缓存", "indexed" to "索引", "live" to "实时"),
                    settings.codexWebSearch, app.settings::setCodexWebSearch)
            }
        }

        SectionLabel("操作审批")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val activePosture = when {
                    settings.approvalPolicy == "never" -> "never"
                    settings.approvalsReviewer == "guardian_subagent" -> "guardian_subagent"
                    settings.approvalsReviewer == "auto_review" -> "auto_review"
                    settings.approvalPolicy == "untrusted" -> "untrusted"
                    else -> "on-request"
                }
                RadioChoiceRow("按需审批（推荐）", activePosture == "on-request") {
                    app.settings.setApprovalPolicy("on-request")
                    app.settings.setApprovalsReviewer("user")
                }
                RadioChoiceRow("严格审批（除只读外均确认）", activePosture == "untrusted") {
                    app.settings.setApprovalPolicy("untrusted")
                    app.settings.setApprovalsReviewer("user")
                }
                RadioChoiceRow("AI 自动审校", activePosture == "auto_review") {
                    app.settings.setApprovalPolicy("on-request")
                    app.settings.setApprovalsReviewer("auto_review")
                }
                RadioChoiceRow("Guardian 子代理审校", activePosture == "guardian_subagent") {
                    app.settings.setApprovalPolicy("on-request")
                    app.settings.setApprovalsReviewer("guardian_subagent")
                }
                RadioChoiceRow("完全访问（跳过确认，慎用）", activePosture == "never") {
                    app.settings.setApprovalPolicy("never")
                    app.settings.setApprovalsReviewer("user")
                }
                Text("下轮生效，可在对话中按会话切换。", style = MaterialTheme.typography.bodySmall, color = G.inkSubtle)
            }
        }

        if (runtime.ready && rateLimits.isNotEmpty()) {
            SectionLabel("账号额度")
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    rateLimits.forEach { rl ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(rl.label, style = MaterialTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
                                Text(
                                    rl.formattedPercent() + (rl.resetsAt?.let { " · 重置 $it" } ?: ""),
                                    fontFamily = Mono,
                                    fontSize = 12.sp,
                                    color = if (rl.usedPercent >= 85) G.danger else G.inkMuted,
                                )
                            }
                            SolLinearProgress(
                                progress = rl.progressFraction(),
                                modifier = Modifier.fillMaxWidth(),
                                color = if (rl.usedPercent >= 85) G.danger else if (rl.usedPercent >= 65) G.warning else G.codex,
                                trackColor = G.surfaceSubtle,
                                height = 5.dp,
                                shape = CircleShape,
                            )
                        }
                    }
                }
            }
        }

        if (runtime.ready) {
            SectionLabel("MCP 服务与技能")
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("MCP 服务器（${mcpServers.size}）", style = MaterialTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
                        TagPill(
                            text = if (reloadingMcp) "重新加载中…" else "重新加载 MCP",
                            fg = if (!reloadingMcp) G.accent else G.inkSubtle,
                            bg = if (!reloadingMcp) G.accentContainer else G.surfaceSubtle,
                            onClick = if (!reloadingMcp) {
                                {
                                    reloadingMcp = true
                                    scope.launch {
                                        try {
                                            app.conversations.codex.reloadMcpServers()
                                            mcpServers = app.conversations.codex.mcpServers()
                                            app.conversations.notify("Codex MCP 配置已重新加载")
                                        } catch (e: Exception) {
                                            app.conversations.notify("重新加载 MCP 失败：${e.message}")
                                        } finally {
                                            reloadingMcp = false
                                        }
                                    }
                                }
                            } else null,
                        )
                    }
                    if (mcpServers.isEmpty()) {
                        Text("暂无 MCP 服务。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    } else {
                        mcpServers.forEach { s ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(s.name, fontFamily = Mono, fontSize = 12.sp, color = G.ink, modifier = Modifier.weight(1f))
                                TagPill("${s.toolCount} 工具 · ${s.status}", fg = G.inkMuted, bg = G.surfaceSubtle)
                                CompactActionButton(text = "OAuth", tonal = true, onClick = {
                                    report("MCP OAuth 授权失败") {
                                        val authUrl = app.conversations.codex.startMcpOAuthLogin(s.name)
                                        if (!authUrl.isNullOrBlank()) {
                                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authUrl))) }
                                            app.conversations.notify("已打开 ${s.name} OAuth 授权页")
                                        } else {
                                            app.conversations.notify("${s.name} 未返回 OAuth 链接（可能无需 OAuth）")
                                        }
                                    }
                                })
                            }
                        }
                    }
                    Hairline()
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("工作区技能（${skills.size}）", style = MaterialTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
                        CompactActionButton(text = "刷新", onClick = {
                            report("刷新技能失败") {
                                skills = app.conversations.codex.skills(settings.defaultCwd, forceReload = true)
                            }
                        })
                        CompactActionButton(text = "资源库", tonal = true, onClick = onOpenExtensions)
                    }
                    if (skills.isEmpty()) {
                        Text("当前工作区未发现 Codex 技能。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    } else {
                        ScrollableItems(skills) { sk ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(sk.name, fontFamily = Mono, fontSize = 12.sp, color = if (sk.enabled) G.ink else G.inkSubtle, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                        if (sk.scope.isNotBlank()) TagPill(sk.scope, fg = G.inkMuted, bg = G.surfaceSubtle)
                                    }
                                    if (sk.description.isNotBlank()) Text(sk.description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                GaliaisSwitch(checked = sk.enabled, onCheckedChange = { checked ->
                                    report("切换技能失败") {
                                        app.conversations.codex.setSkillEnabled(sk, checked)
                                        skills = skills.map { if (it.name == sk.name && it.path == sk.path) it.copy(enabled = checked) else it }
                                    }
                                })
                            }
                        }
                    }
                }
            }

            SectionLabel("原生插件与 Hooks")
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Codex 原生插件（${nativePlugins.size}）", style = MaterialTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
                        TagPill("+ 市场", fg = G.codex, bg = G.codexTint, onClick = { addMarketplaceDialog = true })
                        CompactActionButton(text = "刷新", tonal = true, onClick = {
                            report("刷新原生插件失败") {
                                nativePlugins = app.conversations.codex.listNativePlugins(settings.defaultCwd, forceRefetch = true)
                                nativeHooks = app.conversations.codex.listHooks()
                                codexApps = app.conversations.codex.listApps(forceRefetch = true)
                            }
                        })
                        CompactActionButton(text = "资源库", onClick = onOpenExtensions)
                    }
                    if (nativePlugins.isEmpty()) {
                        Text("暂无可用的 Codex 原生插件。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    } else {
                        ScrollableItems(nativePlugins) { pl ->
                            val busy = pluginActionBusy == pl.id
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(pl.name, fontFamily = Mono, fontSize = 12.sp, color = if (pl.enabled || !pl.installed) G.ink else G.inkSubtle, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                        if (pl.version.isNotBlank()) TagPill("v${pl.version}", fg = G.inkMuted, bg = G.surfaceSubtle)
                                        if (pl.marketplaceName.isNotBlank()) TagPill(pl.marketplaceName, fg = G.codex, bg = G.codexTint)
                                    }
                                    if (pl.description.isNotBlank()) {
                                        Text(pl.description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                CompactActionButton(text = "详情", enabled = pluginActionBusy == null, onClick = {
                                    report("读取插件详情失败") {
                                        val detail = app.conversations.codex.readNativePluginDetail(pl)
                                        if (detail != null) inspectingPluginDetail = detail
                                        else app.conversations.notify("未返回插件 ${pl.name} 的更多详情")
                                    }
                                })
                                if (pl.installed) {
                                    GaliaisSwitch(checked = pl.enabled, onCheckedChange = { checked ->
                                        if (pluginActionBusy != null) return@GaliaisSwitch
                                        pluginActionBusy = pl.id
                                        scope.launch {
                                            try {
                                                app.conversations.codex.setNativePluginEnabled(pl.id, checked)
                                                nativePlugins = nativePlugins.map { if (it.id == pl.id) it.copy(enabled = checked) else it }
                                                app.conversations.notify("${if (checked) "已启用" else "已停用"}插件 ${pl.name}")
                                            } catch (e: Exception) {
                                                app.conversations.notify("切换插件失败：${e.message}")
                                            } finally {
                                                pluginActionBusy = null
                                            }
                                        }
                                    })
                                }
                                TagPill(
                                    text = when {
                                        busy -> "处理中…"
                                        pl.installed -> "卸载"
                                        else -> "安装"
                                    },
                                    fg = if (pl.installed) G.danger else G.onAccent,
                                    bg = if (pl.installed) G.dangerTint else G.accent,
                                    onClick = if (pluginActionBusy == null) ({
                                        pluginActionBusy = pl.id
                                        scope.launch {
                                            try {
                                                if (pl.installed) app.conversations.codex.uninstallNativePlugin(pl.id)
                                                else app.conversations.codex.installNativePlugin(pl)
                                                nativePlugins = app.conversations.codex.listNativePlugins(settings.defaultCwd, forceRefetch = true)
                                                app.conversations.notify(if (pl.installed) "已卸载插件 ${pl.name}" else "已安装插件 ${pl.name}")
                                            } catch (e: Exception) {
                                                app.conversations.notify("操作插件失败：${e.message}")
                                            } finally {
                                                pluginActionBusy = null
                                            }
                                        }
                                    }) else null,
                                )
                            }
                        }
                    }
                    Hairline()
                    Text("已加载 Hooks（${nativeHooks.size}）", style = MaterialTheme.typography.titleSmall, color = G.ink)
                    if (nativeHooks.isEmpty()) {
                        Text("暂无 Codex 钩子，可在「资源库 → 钩子」添加。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    } else {
                        ScrollableItems(nativeHooks) { hk ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(hk.name, fontFamily = Mono, fontSize = 12.sp, color = if (hk.enabled) G.ink else G.inkSubtle, fontWeight = FontWeight.Medium)
                                    if (hk.event.isNotBlank()) TagPill(hk.event, fg = G.codex, bg = G.codexTint)
                                }
                                if (hk.command.isNotBlank()) {
                                    Text(hk.command, fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    if (codexApps.isNotEmpty()) {
                        Hairline()
                        Text("已接入应用与连接器（${codexApps.size}）", style = MaterialTheme.typography.titleSmall, color = G.ink)
                        ScrollableItems(codexApps) { appItem ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(appItem.name, fontFamily = Mono, fontSize = 12.sp, color = if (appItem.isEnabled) G.ink else G.inkSubtle, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (appItem.description.isNotBlank()) {
                                        Text(appItem.description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                TagPill(
                                    if (appItem.isAccessible) "已连接" else if (appItem.isEnabled) "待授权" else "已停用",
                                    fg = if (appItem.isAccessible) G.success else G.inkMuted,
                                    bg = if (appItem.isAccessible) G.successTint else G.surfaceSubtle,
                                )
                            }
                        }
                    }
                }
            }

            if (expFeatures.isNotEmpty()) {
                SectionLabel("实验功能（${expFeatures.size}）")
                CrispCard {
                    Collapsible("查看实验功能", initiallyOpen = false) {
                        Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            expFeatures.forEachIndexed { idx, f ->
                                if (idx > 0) Hairline()
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(f.displayName, style = MaterialTheme.typography.titleSmall, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            if (f.stage.isNotBlank()) TagPill(f.stage, fg = G.inkMuted, bg = G.surfaceSubtle)
                                        }
                                        if (f.description.isNotBlank()) {
                                            Text(f.description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                    GaliaisSwitch(checked = f.enabled, onCheckedChange = { checked ->
                                        report("更新实验特性失败") {
                                            app.conversations.codex.setExperimentalFeature(f.name, checked)
                                            expFeatures = expFeatures.map { if (it.name == f.name) it.copy(enabled = checked) else it }
                                            app.conversations.notify("已${if (checked) "开启" else "关闭"} ${f.displayName}")
                                        }
                                    })
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (addMarketplaceDialog) {
        TextInputDialog(
            title = "添加 Codex 插件市场",
            initial = "",
            onDismiss = { addMarketplaceDialog = false },
        ) { raw ->
            val src = raw.trim()
            addMarketplaceDialog = false
            if (src.isNotEmpty()) {
                report("添加插件市场失败") {
                    val added = app.conversations.codex.addMarketplace(src)
                    nativePlugins = app.conversations.codex.listNativePlugins(settings.defaultCwd, forceRefetch = true)
                    app.conversations.notify("已添加插件市场：$added")
                }
            }
        }
    }
    inspectingPluginDetail?.let { detail ->
        GaliaisAlertDialog(
            title = detail.name,
            onDismissRequest = { inspectingPluginDetail = null },
            confirmText = "关闭",
            onConfirm = { inspectingPluginDetail = null },
            dismissText = null,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (detail.description.isNotBlank()) {
                    Text(detail.description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                }
                if (detail.skills.isNotEmpty()) {
                    Text("包含技能：${detail.skills.joinToString("、")}", style = MaterialTheme.typography.bodySmall, color = G.ink)
                }
                if (detail.mcpServers.isNotEmpty()) {
                    Text("包含 MCP：${detail.mcpServers.joinToString("、")}", style = MaterialTheme.typography.bodySmall, color = G.ink)
                }
                if (detail.hooks.isNotEmpty()) {
                    Text("包含 Hooks：${detail.hooks.joinToString("、")}", style = MaterialTheme.typography.bodySmall, color = G.ink)
                }
                if (detail.apps.isNotEmpty()) {
                    Text("关联应用：${detail.apps.joinToString("、")}", style = MaterialTheme.typography.bodySmall, color = G.ink)
                }
                if (detail.skills.isEmpty() && detail.mcpServers.isEmpty() && detail.hooks.isEmpty() && detail.apps.isEmpty()) {
                    Text("此插件未声明额外组件清单。", style = MaterialTheme.typography.bodySmall, color = G.inkSubtle)
                }
            }
        }
    }
}

/**
 * Host-side web search proxy settings, opened from the Agent management page.
 * Saved config applies to sessions created afterwards.
 */
@Composable
fun WebSearchProxySheet(app: GaliaisApplication, onDismiss: () -> Unit) {
    val settings by app.settings.state.collectAsState()
    val scope = rememberCoroutineScope()
    var webSearchKey by remember { mutableStateOf("") }
    var webSearchUrl by remember(settings.webSearchUrl) { mutableStateOf(settings.webSearchUrl) }

    fun save() = scope.launch {
        try {
            app.settings.setWebSearchUrl(webSearchUrl)
            if (webSearchKey.isNotBlank()) app.settings.setWebSearchApiKey(webSearchKey)
            webSearchKey = ""
            app.conversations.notify("已保存，新会话生效")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            app.conversations.notify("保存失败：${e.message}")
        }
    }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("网页搜索代搜", style = MaterialTheme.typography.titleLarge, color = G.ink)
                    Text("自定义服务商无法联网时由本机调用搜索 API", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                }
                SecondaryPillButton("关闭", onClick = onDismiss)
            }
            SettingsToggleRow(
                title = "由本机代搜",
                subtitle = "自定义服务商的上游无法联网时，由本机调用搜索 API，把找到的网页交给模型",
                checked = settings.webSearchEnabled,
                onCheckedChange = app.settings::setWebSearchEnabled,
            )
            AgentOptionChips(
                "搜索 API",
                listOf("none" to "关闭") + WEB_SEARCH_APIS,
                settings.webSearchApi,
            ) { app.settings.setWebSearchApi(it ?: "none") }
            GaliaisTextField(
                value = webSearchUrl,
                onValueChange = { webSearchUrl = it.trim() },
                label = { Text("完整 API 地址（自定义服务填写，官方留空）") },
                singleLine = true,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono),
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                if (settings.hasWebSearchKey) "已保存搜索 API Key" else "输入搜索 API Key（SearXNG 可留空）",
                style = MaterialTheme.typography.labelSmall,
                color = if (settings.hasWebSearchKey) G.success else G.inkMuted,
            )
            GaliaisTextField(
                value = webSearchKey,
                onValueChange = { webSearchKey = it.trim() },
                label = { Text("搜索 API Key") },
                singleLine = true,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryPillButton(
                    text = "保存代搜设置",
                    enabled = webSearchKey.isNotBlank() || webSearchUrl != settings.webSearchUrl,
                    onClick = { save() },
                )
                if (settings.hasWebSearchKey) {
                    SecondaryPillButton("删除密钥", danger = true, onClick = { app.settings.setWebSearchApiKey(null) })
                }
            }
            Text(
                "Tavily / Brave / Exa / Firecrawl / DeepSeek / 火山豆包等填写 Key；搜索记录不会进入对话上下文。",
                style = MaterialTheme.typography.bodySmall,
                color = G.inkSubtle,
            )
        }
    }
}

/** Claude Code 设置专属设置子页面。 */
@Composable
fun ClaudeSettingsScreen(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onOpenProviders: () -> Unit,
    onOpenExtensions: () -> Unit = {},
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val settings by app.settings.state.collectAsState()
    val authMap by app.conversations.hub.authStates.collectAsState()
    val authCompletedVersion by app.conversations.hub.authCompletedVersion.collectAsState()
    val claudeAuthState = authMap["claude"]
    val scope = rememberCoroutineScope()
    var claudeModels by remember { mutableStateOf<List<ModelOption>>(emptyList()) }
    var claudeMcpServers by remember { mutableStateOf<List<McpServerSummary>>(emptyList()) }
    var claudeAgents by remember { mutableStateOf<List<ClaudeAgentSummary>>(emptyList()) }
    var claudeAuthStatus by remember { mutableStateOf<CliAuthStatus?>(null) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var claudeKey by remember { mutableStateOf("") }
    var claudeOauthInput by remember { mutableStateOf("") }
    var claudeUrl by remember(settings.claudeBaseUrl) { mutableStateOf(settings.claudeBaseUrl ?: "") }
    var claudeModel by remember(settings.claudeModel) { mutableStateOf(settings.claudeModel ?: "") }
    var addingProject by remember { mutableStateOf(false) }

    fun report(action: String, block: suspend () -> Unit) = scope.launch {
        try { block() }
        catch (cancel: CancellationException) { throw cancel }
        catch (e: Exception) { app.conversations.notify("$action：${e.message}") }
    }

    LaunchedEffect(runtime.ready, refreshTick, authCompletedVersion, claudeAuthState?.done) {
        claudeAuthStatus = if (runtime.ready) {
            runCatching { app.conversations.hub.queryAuthStatus("claude") }.getOrNull()
        } else null
    }

    var claudeLoading by remember { mutableStateOf(false) }
    LaunchedEffect(runtime.ready, refreshTick, authCompletedVersion, settings.claudeProviderId, settings.provider(settings.claudeProviderId), claudeAuthState?.done, settings.hasClaudeKey, settings.hasClaudeOauthToken) {
        if (!runtime.ready) { claudeModels = emptyList(); claudeMcpServers = emptyList(); claudeAgents = emptyList(); return@LaunchedEffect }
        claudeLoading = true
        try {
            claudeModels = app.conversations.claude.models(null, forceRefresh = refreshTick > 0 || authCompletedVersion > 0 || claudeAuthState?.done == true)
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) { app.conversations.notify("读取 Claude Code 模型选项失败：${error.message}") }
        claudeMcpServers = try { app.conversations.claude.mcpServers(null) } catch (_: Exception) { claudeMcpServers }
        claudeAgents = try { app.conversations.claude.agents(null) } catch (_: Exception) { claudeAgents }
        claudeLoading = false
    }

    val claudeProvider = settings.provider(settings.claudeProviderId)
    val claudeModelOption = claudeModels.selectedModel(settings.claudeModel ?: claudeProvider?.models?.firstOrNull())
    var claudeAuthTab by rememberSaveable {
        mutableStateOf(
            when {
                settings.hasClaudeOauthToken -> "token"
                settings.hasClaudeKey -> "apikey"
                else -> "oauth"
            },
        )
    }

    SubPageScaffold(title = "Claude Code 设置", onBack = onBack, snackbar = snackbar, loading = claudeLoading) {
        CrispCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AgentAppIcon(engine = EngineKind.CLAUDE, size = 42.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Anthropic Claude Code", style = MaterialTheme.typography.titleMedium, color = G.ink, fontWeight = FontWeight.SemiBold)
                    Text("配置模型、权限和工具", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                }
            }
        }
        CrispCard { CliUpdateControls(app, "claude") }
        AgentConfigurationEntry(app, "claude")
        AgentMultiAccountPoolCard(app = app, agentId = "claude", refreshTrigger = refreshTick + authCompletedVersion, onAccountChanged = { refreshTick++ })
        ProviderModelEffortsCard(app, "claude")
        SectionLabel("模型与接入方式")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ProviderPickerRow("默认服务商", settings.claudeProviderId, "Anthropic", settings.allSelectableProviders()) { app.settings.setClaudeProvider(it) }
                Hairline()
                if (claudeProvider == null) {
                    val authLabel = when {
                        !runtime.ready -> "运行环境未就绪"
                        claudeAuthStatus?.loggedIn == true -> buildString {
                            append("Claude.ai 已登录")
                            claudeAuthStatus?.email?.takeIf { it.isNotBlank() && !it.equals("null", true) }?.let { append(" · $it") }
                            claudeAuthStatus?.subscriptionType?.takeIf { it.isNotBlank() && !it.equals("null", true) }?.let { append(" · $it") }
                        }
                        settings.hasClaudeOauthToken -> "已保存长效 OAuth Token"
                        settings.hasClaudeKey -> "已保存 Anthropic API Key"
                        else -> "未登录"
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            authLabel,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (claudeAuthStatus?.loggedIn == true || settings.hasClaudeOauthToken || settings.hasClaudeKey) G.success else G.inkMuted,
                            modifier = Modifier.weight(1f),
                        )
                        if (runtime.ready) {
                            CompactActionButton(text = "刷新", onClick = { refreshTick++ })
                        } else if (!runtime.busy && runtime.bound) {
                            TagPill("启动环境", fg = G.onAccent, bg = G.accent, onClick = app.runtime::start)
                        }
                    }
                    SegmentedPillBar(
                        options = listOf("oauth" to "OAuth 登录", "token" to "长效 Token", "apikey" to "API Key"),
                        selected = claudeAuthTab,
                        onSelect = { claudeAuthTab = it },
                    )
                    when (claudeAuthTab) {
                        "oauth" -> {
                            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                PrimaryPillButton(
                                    text = if (claudeAuthState?.running == true) "等待授权完成…" else "Claude.ai OAuth 登录",
                                    solid = true,
                                    enabled = runtime.ready && claudeAuthState?.running != true,
                                    onClick = { report("启动 Claude OAuth 失败") { app.conversations.hub.startCliAuth("claude", "oauth") } },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    SecondaryPillButton(
                                        text = "setup-token 登录",
                                        enabled = runtime.ready && claudeAuthState?.running != true,
                                        onClick = { report("启动 setup-token 失败") { app.conversations.hub.startCliAuth("claude", "setup-token") } },
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (runtime.ready && claudeAuthStatus?.loggedIn == true) {
                                        SecondaryPillButton(
                                            text = "退出登录",
                                            danger = true,
                                            onClick = {
                                                report("退出登录失败") {
                                                    app.conversations.hub.logoutAuth("claude")
                                                    refreshTick++
                                                    app.conversations.notify("已退出 Claude 账号")
                                                }
                                            },
                                            modifier = Modifier.weight(0.8f),
                                        )
                                    }
                                }
                            }
                            if (claudeAuthState?.shouldShowPanel == true) {
                                CliInteractiveAuthCard(
                                    app = app,
                                    agentId = "claude",
                                    authState = claudeAuthState,
                                    onCancel = { report("取消登录失败") { app.conversations.hub.cancelAuth("claude") } },
                                    onDismiss = { app.conversations.hub.dismissAuthState("claude") },
                                )
                            }
                        }
                        "token" -> {
                            Text(
                                if (settings.hasClaudeOauthToken) "已保存长效 OAuth Token" else "粘贴 claude setup-token 生成的 Token",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (settings.hasClaudeOauthToken) G.success else G.inkMuted,
                            )
                            GaliaisTextField(
                                value = claudeOauthInput,
                                onValueChange = { claudeOauthInput = it.trim() },
                                label = { Text("CLAUDE_CODE_OAUTH_TOKEN") },
                                singleLine = true,
                                shape = D.fieldShape,
                                colors = galiaisTextFieldColors(),
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                PrimaryPillButton(
                                    text = "保存 Token",
                                    enabled = claudeOauthInput.isNotBlank(),
                                    onClick = {
                                        report("保存 Token 失败") {
                                            app.settings.setClaudeOauthToken(claudeOauthInput)
                                            claudeOauthInput = ""
                                            app.conversations.notify("已加密保存 OAuth Token，新会话生效")
                                        }
                                    },
                                )
                                if (settings.hasClaudeOauthToken) {
                                    SecondaryPillButton("删除 Token", danger = true, onClick = { app.settings.setClaudeOauthToken(null) })
                                }
                            }
                        }
                        else -> {
                            Text(
                                if (settings.hasClaudeKey) "已保存 Anthropic API Key" else "输入 Anthropic API Key",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (settings.hasClaudeKey) G.success else G.inkMuted,
                            )
                            GaliaisTextField(
                                value = claudeKey,
                                onValueChange = { claudeKey = it.trim() },
                                label = { Text("Anthropic API Key") },
                                singleLine = true,
                                shape = D.fieldShape,
                                colors = galiaisTextFieldColors(),
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                PrimaryPillButton(
                                    text = "保存密钥",
                                    enabled = claudeKey.isNotBlank(),
                                    onClick = {
                                        report("保存失败") {
                                            app.settings.setClaudeApiKey(claudeKey)
                                            claudeKey = ""
                                            app.conversations.notify("已保存，新会话生效")
                                        }
                                    },
                                )
                                if (settings.hasClaudeKey) SecondaryPillButton("删除密钥", danger = true, onClick = { app.settings.setClaudeApiKey(null) })
                            }
                        }
                    }
                    Hairline()
                    ModelPickerRow("默认模型", settings.claudeModel, claudeModels.ifEmpty { claudeAliases }) {
                        app.settings.setClaudeModel(it)
                        claudeModel = it ?: ""
                    }
                    Collapsible(
                        title = if (claudeUrl.isNotBlank()) "自定义 API 地址与模型覆盖（已配置）" else "自定义 API 地址与模型覆盖（可选）",
                        initiallyOpen = claudeUrl.isNotBlank(),
                    ) {
                        Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            GaliaisTextField(
                                value = claudeUrl,
                                onValueChange = { claudeUrl = it.trim() },
                                label = { Text("API 地址（可选，HTTPS）") },
                                singleLine = true,
                                shape = D.fieldShape,
                                colors = galiaisTextFieldColors(),
                                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            GaliaisTextField(
                                value = claudeModel,
                                onValueChange = { claudeModel = it.trim() },
                                label = { Text("自定义模型（可选，如 sonnet / opus）") },
                                singleLine = true,
                                shape = D.fieldShape,
                                colors = galiaisTextFieldColors(),
                                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            SecondaryPillButton("保存地址与模型", onClick = {
                                report("保存失败") {
                                    app.settings.setClaudeBaseUrl(claudeUrl)
                                    app.settings.setClaudeModel(claudeModel.ifBlank { null })
                                    app.conversations.notify("已保存")
                                }
                            })
                        }
                    }
                    Text("凭据仅加密保存在本机。", style = MaterialTheme.typography.bodySmall, color = G.inkSubtle)
                } else {
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.claudeTint) {
                        Text(
                            "使用「${claudeProvider.name}」的模型和 API Key。",
                            style = MaterialTheme.typography.bodySmall,
                            color = G.claude,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                    val options = claudeModels.ifEmpty { claudeProvider.models.map { ModelOption(it, it) } }
                    ModelPickerRow("默认模型", settings.claudeModel ?: claudeProvider.models.firstOrNull(), options, allowDefault = false) { app.settings.setClaudeModel(it) }
                    if (options.isEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("该服务商尚未配置模型。", style = MaterialTheme.typography.bodySmall, color = G.danger, modifier = Modifier.weight(1f))
                            TagPill("管理服务商", fg = G.accent, bg = G.accentContainer, onClick = onOpenProviders)
                        }
                    }
                }
                val efforts = claudeModelOption?.reasoningEfforts().orEmpty()
                var showClaudeCustomEffort by remember { mutableStateOf(false) }
                if (efforts.isNotEmpty() || settings.claudeEffort != null) {
                    Hairline()
                    AgentOptionChips(
                        title = "默认推理强度",
                        options = listOf(null to "默认") + efforts.map { it to effortLabel(it) },
                        selected = settings.claudeEffort,
                        enabled = true,
                        onManageCustom = if (claudeProvider != null) ({ showClaudeCustomEffort = true }) else null,
                        onSelect = app.settings::setClaudeEffort,
                    )
                }
                if (showClaudeCustomEffort) {
                    CustomModelOptionDialog(
                        title = "自定义推理强度",
                        placeholder = "例如：deep、turbo、xhigh",
                        hint = "添加后全局可用，点击已添加标签可删除。",
                        customItems = settings.customReasoningEfforts,
                        onAdd = { raw ->
                            val added = app.settings.addCustomReasoningEffort(raw)
                            app.settings.setClaudeEffort(added)
                            app.conversations.notify("已添加默认推理强度：$added")
                        },
                        onDelete = { value ->
                            app.conversations.removeCustomReasoningEffort(value)
                            app.conversations.notify("已删除自定义推理强度：$value")
                        },
                        onDismiss = { showClaudeCustomEffort = false },
                    )
                }
                if (claudeModelOption?.supportsFastMode == true) {
                    AgentOptionChips("默认快速模式", listOf(null to "默认", "true" to "开启", "false" to "关闭"), settings.claudeFastMode?.toString()) {
                        app.settings.setClaudeFastMode(it?.toBooleanStrict())
                    }
                }
                AgentOptionChips("网页搜索", listOf(null to "默认", "disabled" to "关闭", "live" to "实时"),
                    settings.claudeWebSearch, app.settings::setClaudeWebSearch)
                Hairline()
                AgentOptionChips(
                    title = "思维链展示",
                    options = listOf("auto" to "默认", "summarized" to "详细", "highlights" to "要点", "omitted" to "隐藏"),
                    selected = settings.claudeThinkingDisplay,
                    onSelect = { if (it != null) app.settings.setClaudeThinkingDisplay(it) },
                )
                AgentOptionChips(
                    title = "Prompt 缓存窗口",
                    options = listOf(null to "默认", "5m" to "5 分钟", "1h" to "1 小时"),
                    selected = settings.claudePromptCacheTtl,
                    onSelect = app.settings::setClaudePromptCacheTtl,
                )
                SettingsToggleRow(
                    title = "预计算上下文压缩",
                    subtitle = "在后台提前准备压缩摘要以缩短等待耗时",
                    checked = settings.claudePrecomputeCompaction,
                    onCheckedChange = app.settings::setClaudePrecomputeCompaction,
                )
                SettingsToggleRow(
                    title = "Git 提交附加署名",
                    subtitle = "在提交信息中附带 Co-Authored-By",
                    checked = settings.claudeCommitAttribution,
                    onCheckedChange = { app.settings.setClaudeCommitAttribution(it) },
                )
                var fallbackDraft by remember(settings.claudeFallbackModel) { mutableStateOf(settings.claudeFallbackModel.orEmpty()) }
                var budgetDraft by remember(settings.claudeMaxBudgetUsd) { mutableStateOf(settings.claudeMaxBudgetUsd?.toString().orEmpty()) }
                Collapsible("容灾模型与预算上限", initiallyOpen = !settings.claudeFallbackModel.isNullOrBlank() || settings.claudeMaxBudgetUsd != null) {
                    Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        GaliaisTextField(
                            value = fallbackDraft,
                            onValueChange = { fallbackDraft = it.trim() },
                            label = { Text("回退模型 ID（选填，如 sonnet）") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        GaliaisTextField(
                            value = budgetDraft,
                            onValueChange = { budgetDraft = it.trim() },
                            label = { Text("单会话费用上限 USD（选填，如 5.0）") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        SecondaryPillButton("保存回退与预算", onClick = {
                            val parsedBudget = budgetDraft.toDoubleOrNull()?.takeIf { it > 0.0 }
                            app.settings.setClaudeFallbackModel(fallbackDraft.ifBlank { null })
                            app.settings.setClaudeMaxBudgetUsd(parsedBudget)
                            app.conversations.notify("已保存回退模型与预算设置")
                        })
                    }
                }
            }
        }

        SectionLabel("Artifacts 产物")
        CrispCard {
            SettingsToggleRow(
                title = "启用 Artifacts 产物",
                subtitle = "支持生成并预览网页、图表、组件与文档",
                checked = settings.artifactsModeEnabled,
                onCheckedChange = app.settings::setArtifactsModeEnabled,
            )
        }

        SectionLabel("默认权限模式")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                RadioChoiceRow("默认询问（高风险操作确认）", settings.claudePermissionMode == "default") { app.settings.setClaudePermissionMode("default") }
                RadioChoiceRow("自动允许编辑（放行文件修改）", settings.claudePermissionMode == "acceptEdits") { app.settings.setClaudePermissionMode("acceptEdits") }
                RadioChoiceRow("计划模式（先规划再执行）", settings.claudePermissionMode == "plan") { app.settings.setClaudePermissionMode("plan") }
                RadioChoiceRow("仅自动放行（未预授权则自动拒绝）", settings.claudePermissionMode == "dontAsk") { app.settings.setClaudePermissionMode("dontAsk") }
                if (claudeModelOption?.supportsAutoMode == true) {
                    RadioChoiceRow("AI 自动审校", settings.claudePermissionMode == "auto") { app.settings.setClaudePermissionMode("auto") }
                }
                RadioChoiceRow("完全访问（跳过确认，慎用）", settings.claudePermissionMode == "bypassPermissions") { app.settings.setClaudePermissionMode("bypassPermissions") }
                Text("新会话默认使用，对话中可随时切换。", style = MaterialTheme.typography.bodySmall, color = G.inkSubtle)
            }
        }

        if (runtime.ready) {
            SectionLabel("MCP 服务器与子代理")
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("MCP 服务器（${claudeMcpServers.size}）", style = MaterialTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
                        CompactActionButton(text = "刷新", tonal = true, onClick = { refreshTick++ })
                    }
                    if (claudeMcpServers.isEmpty()) {
                        Text("暂无活动 MCP 服务，打开会话后查看。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    } else {
                        claudeMcpServers.forEach { s ->
                            var mcpPermOverride by remember(s.name, refreshTick) {
                                mutableStateOf(app.conversations.claude.mcpPermissionOverride(s.name))
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(s.name, fontFamily = Mono, fontSize = 12.sp, color = G.ink, fontWeight = FontWeight.Medium)
                                        val detail = buildString {
                                            append(s.status)
                                            if (s.toolCount > 0) append(" · ${s.toolCount} 工具")
                                            s.scope?.let { append(" · $it") }
                                            s.error?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
                                        }
                                        Text(detail, style = MaterialTheme.typography.labelSmall, color = if (s.status == "failed") G.danger else G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                    if (s.status != "connected" && s.enabled) {
                                        CompactActionButton(text = "重连", tonal = true, onClick = {
                                            report("重连 MCP 失败") {
                                                app.conversations.claude.reconnectMcpServer(s.name)
                                                refreshTick++
                                                app.conversations.notify("已请求重连 ${s.name}")
                                            }
                                        })
                                    }
                                    GaliaisSwitch(checked = s.enabled, onCheckedChange = { checked ->
                                        report("切换 MCP 失败") {
                                            app.conversations.claude.toggleMcpServer(s.name, checked)
                                            refreshTick++
                                        }
                                    })
                                }
                                if (s.enabled) {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        listOf(null to "跟随会话权限", "default" to "逐次审批", "auto" to "AI 审校").forEach { (mode, label) ->
                                            val sel = mcpPermOverride == mode
                                            TagPill(
                                                text = label,
                                                fg = if (sel) G.onAccent else G.inkMuted,
                                                bg = if (sel) G.claude else G.surfaceSubtle,
                                                onClick = {
                                                    report("设置 MCP 权限覆写失败") {
                                                        val warn = app.conversations.claude.setMcpPermissionOverride(s.name, mode)
                                                        mcpPermOverride = mode
                                                        warn?.takeIf { it.isNotBlank() }?.let(app.conversations::notify)
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (claudeAgents.isNotEmpty()) {
                        Hairline()
                        Text("可用子代理（${claudeAgents.size}）", style = MaterialTheme.typography.titleSmall, color = G.ink)
                        claudeAgents.take(12).forEach { ag ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(ag.name, fontFamily = Mono, fontSize = 12.sp, color = G.ink, fontWeight = FontWeight.Medium)
                                    ag.model?.let { TagPill(it, fg = G.claude, bg = G.claudeTint) }
                                }
                                if (ag.description.isNotBlank()) Text(ag.description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
            ClaudeEcosystemSection(
                app = app,
                cwd = settings.defaultCwd,
                runtimeReady = runtime.ready,
                onOpenExtensions = onOpenExtensions,
            )
        }

        SectionLabel("已信任的项目目录")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("信任后可加载目录内的项目配置与钩子。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                if (settings.trustedProjects.isEmpty()) {
                    Text("暂无已信任的目录。", style = MaterialTheme.typography.bodySmall, color = G.inkSubtle)
                } else {
                    settings.trustedProjects.sorted().forEach { project ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(project, fontFamily = Mono, fontSize = 12.sp, color = G.ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            CompactActionButton(text = "移除", danger = true, onClick = { app.settings.untrust(project) })
                        }
                    }
                }
                Spacer(Modifier.height(2.dp))
                SecondaryPillButton("添加信任目录", onClick = { addingProject = true })
            }
        }
    }

    if (addingProject) {
        TextInputDialog("添加信任目录", settings.defaultCwd, onDismiss = { addingProject = false }) { raw ->
            val p = raw.trim().trimEnd('/').ifEmpty { "/" }
            if (p.startsWith("/")) { app.settings.trust(p); app.conversations.notify("已信任：$p") }
            else app.conversations.notify("目录必须以 / 开头")
            addingProject = false
        }
    }
}

@Composable
private fun RadioChoiceRow(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(D.shape(10.dp))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = 4.dp),
    ) {
        GaliaisRadio(selected)
        Text(label, style = MaterialTheme.typography.bodyMedium, color = G.ink, modifier = Modifier.padding(start = 8.dp))
    }
}

@Composable
private fun ProviderPickerRow(label: String, currentId: String?, officialLabel: String, providers: List<CustomProvider>, onSelect: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val currentName = providers.firstOrNull { it.id == currentId }?.let { "${it.name}（${it.displayTypeBadge()}）" } ?: officialLabel
    Box {
        Row(
            modifier = Modifier.fillMaxWidth().clip(D.shape(10.dp)).clickable { open = true }.padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                Text(currentName, style = MaterialTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(GaliaisIcons.ChevronDown, contentDescription = "选择", tint = G.inkMuted, modifier = Modifier.size(16.dp))
        }
        GaliaisDropdownMenu(expanded = open, onDismissRequest = { open = false }, matchAnchorWidth = true) {
            Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                GaliaisMenuRow(title = officialLabel, selected = currentId == null, onClick = { onSelect(null); open = false })
                providers.forEach { p ->
                    GaliaisMenuRow(
                        title = p.name,
                        subtitle = p.displayTypeBadge(),
                        selected = currentId == p.id,
                        onClick = { onSelect(p.id); open = false },
                    )
                }
            }
        }
    }
}

@Composable
private fun ModelPickerRow(label: String, current: String?, options: List<ModelOption>, allowDefault: Boolean = true, onSelect: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val currentText = options.firstOrNull { it.id == current }?.label ?: current ?: "引擎默认"
    Box {
        Row(
            modifier = Modifier.fillMaxWidth().clip(D.shape(10.dp)).clickable(enabled = options.isNotEmpty()) { open = true }.padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                Text(
                    currentText,
                    fontFamily = if (current != null) Mono else MaterialTheme.typography.bodyMedium.fontFamily,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (options.isNotEmpty()) G.ink else G.inkSubtle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(GaliaisIcons.ChevronDown, contentDescription = "选择", tint = if (options.isNotEmpty()) G.inkMuted else G.inkSubtle, modifier = Modifier.size(16.dp))
        }
        GaliaisDropdownMenu(expanded = open, onDismissRequest = { open = false }, matchAnchorWidth = true) {
            Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (allowDefault) GaliaisMenuRow(title = "引擎默认", selected = current == null, onClick = { onSelect(null); open = false })
                options.forEach { option ->
                    GaliaisMenuRow(
                        title = option.label + if (option.isDefault) "（默认）" else "",
                        selected = current == option.id,
                        onClick = { onSelect(option.id); open = false },
                    )
                }
            }
        }
    }
}

/** 通用 CLI 交互式 OAuth 授权助手卡片：授权成功后自动隐藏，仅在进行中或授权失败时展示。 */
@Composable
fun CliInteractiveAuthCard(
    app: GaliaisApplication,
    agentId: String,
    authState: AgentAuthState,
    onCancel: () -> Unit,
    onDismiss: () -> Unit = { app.conversations.hub.dismissAuthState(agentId) },
) {
    if (!authState.shouldShowPanel) return
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var inputDraft by remember(agentId) { mutableStateOf("") }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = D.shape(10.dp),
        color = if (authState.done && authState.ok != true) G.dangerTint else G.surfaceSubtle,
        border = BorderStroke(
            0.75.dp,
            when {
                authState.needsInput -> G.accent
                authState.done && authState.ok != true -> G.danger.copy(alpha = 0.4f)
                else -> G.border
            },
        ),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    when {
                        authState.running && authState.needsInput -> "请粘贴授权码"
                        authState.running -> "等待授权完成…"
                        else -> "授权未完成"
                    },
                    style = MaterialTheme.typography.titleSmall,
                    color = when {
                        authState.needsInput -> G.accent
                        authState.done && authState.ok != true -> G.danger
                        else -> G.ink
                    },
                    modifier = Modifier.weight(1f),
                )
                if (authState.running) {
                    TagPill("取消", fg = G.danger, bg = G.dangerTint, onClick = onCancel)
                } else {
                    CompactActionButton(text = "关闭", onClick = onDismiss)
                }
            }
            if (authState.running) {
                authState.deviceCode?.let { code ->
                    Surface(shape = D.shape(8.dp), color = G.surface) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SelectionContainer(Modifier.weight(1f)) {
                                Text(code, fontFamily = Mono, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = G.ink, letterSpacing = 1.2.sp)
                            }
                            CompactActionButton(text = "复制代码", tonal = true, onClick = {
                                scope.launch {
                                    clipboard.setClipEntry(ClipData.newPlainText("deviceCode", code).toClipEntry())
                                    app.conversations.notify("已复制设备码：$code")
                                }
                            })
                        }
                    }
                }
                authState.url?.let { loginUrl ->
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        PrimaryPillButton("打开授权链接", onClick = {
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(loginUrl))) }
                                .onFailure { app.conversations.notify("无法打开浏览器：${it.message}") }
                        })
                        SecondaryPillButton("复制链接", onClick = {
                            scope.launch {
                                clipboard.setClipEntry(ClipData.newPlainText("authUrl", loginUrl).toClipEntry())
                                app.conversations.notify("已复制授权链接")
                            }
                        })
                    }
                }
                GaliaisTextField(
                    value = inputDraft,
                    onValueChange = { inputDraft = it },
                    label = { Text(if (authState.needsInput) "粘贴授权码或回调链接" else "输入授权码 / 回调链接") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = "提交",
                        enabled = inputDraft.isNotBlank(),
                        onClick = {
                            val text = inputDraft.trim()
                            inputDraft = ""
                            scope.launch {
                                runCatching { app.conversations.hub.sendAuthInput(agentId, text) }
                                    .onFailure { app.conversations.notify("发送失败：${it.message}") }
                            }
                        },
                    )
                    SecondaryPillButton("发送回车", onClick = {
                        scope.launch {
                            runCatching { app.conversations.hub.sendAuthInput(agentId, "") }
                                .onFailure { app.conversations.notify("发送失败：${it.message}") }
                        }
                    })
                }
            }
            if (authState.lines.isNotEmpty()) {
                Surface(shape = D.shape(8.dp), color = G.codeBg, border = BorderStroke(D.borderWidth, G.codeBorder)) {
                    Text(
                        authState.lines.takeLast(14).joinToString("\n"),
                        fontFamily = Mono,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = G.codeInk,
                        modifier = Modifier.fillMaxWidth().padding(9.dp),
                    )
                }
            }
        }
    }
}
