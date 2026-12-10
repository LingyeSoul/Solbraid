package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ModelOption
import com.galiais.agent.engine.REASONING_EFFORT_VALUES
import com.galiais.agent.engine.RoleRouteConfig
import com.galiais.agent.engine.SettingsState
import com.galiais.agent.engine.reasoningEfforts
import com.galiais.agent.engine.roleDisplayName
import com.galiais.agent.engine.selectedModel
import kotlinx.coroutines.CancellationException

internal fun resolveSuperAgentEngineLabel(engineId: String, settings: SettingsState): String {
    settings.agentProfiles.firstOrNull { it.id == engineId }?.let { return it.name }
    AgentCatalog.find(engineId)?.let { return it.name }
    return EngineKind.of(engineId).label
}

internal fun formatSuperAgentPipelineSummary(settings: SettingsState, activeTickets: Int): String {
    if (activeTickets > 0) return "进行中 $activeTickets 个工单 · 最多并发 ${settings.maxParallelWorkers}"
    val orch = resolveSuperAgentEngineLabel(settings.roleRoutes[RoleRouteConfig.ROLE_ORCHESTRATOR]?.engineId ?: "codex", settings)
    val worker = resolveSuperAgentEngineLabel(settings.roleRoutes[RoleRouteConfig.ROLE_WORKER]?.engineId ?: "codex", settings)
    val reviewer = resolveSuperAgentEngineLabel(settings.roleRoutes[RoleRouteConfig.ROLE_REVIEWER]?.engineId ?: "codex", settings)
    return "总控 $orch · 工匠 $worker · 审查 $reviewer"
}

/** Super-Agent 编排设置子页面：查看流程、直达看板、配置并发槽位及按角色选择 Agent / 服务商 / 模型 / 推理强度。 */
@Composable
fun SuperAgentSettingsScreen(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onOpenConversation: (ConversationKey) -> Unit = {},
) {
    val settings by app.settings.state.collectAsState()
    val runtime by app.runtime.snapshot.collectAsState()
    val tickets by app.superAgent.tickets.collectAsState()
    val hubStatuses by app.conversations.hub.statuses.collectAsState()
    val cliStates by app.conversations.cliUpdates.states.collectAsState()
    var showBoard by remember { mutableStateOf(false) }

    val availableAgents = remember(hubStatuses, cliStates, settings.customAgents, settings.agentProfiles) {
        val base = AgentCatalog.all()
            .filter { agent ->
                agent.preinstalled || hubStatuses[agent.id]?.installed == true ||
                    cliStates[agent.baseEngineId ?: agent.id]?.installedVersion?.isNotBlank() == true
            }
            .map { it.id to it.name }
        val clones = settings.agentProfiles.map { it.id to it.name }
        (base + clones).distinctBy { it.first }
    }
    val activeCount = remember(tickets) { tickets.count { it.active } }

    SubPageScaffold(title = "Super-Agent 编排", onBack = onBack, snackbar = snackbar) {
        CrispCard(padding = PaddingValues(14.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("多工单并行闭环", style = MaterialTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                        Text(
                            "总控拆解目标 → 工匠在独立分支并行实现 → 审查员交叉验收 → 返工或一键合并",
                            style = MaterialTheme.typography.bodySmall,
                            color = G.inkMuted,
                        )
                    }
                    if (activeCount > 0) {
                        TagPill("$activeCount 进行中", fg = G.accent, bg = G.accentContainer)
                    }
                }
                PrimaryPillButton(
                    text = if (activeCount > 0) "打开编排看板 · $activeCount" else "打开编排看板",
                    enabled = runtime.ready,
                    onClick = { showBoard = true },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (!runtime.ready) {
                    Text("启动运行环境后即可使用智能拆解与并行工单。", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                }
            }
        }

        CrispCard(padding = PaddingValues(14.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("并行槽位上限", style = MaterialTheme.typography.titleSmall, color = G.ink)
                Text(
                    "同时运行的工单数量上限，超出部分自动排队。",
                    style = MaterialTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
                SegmentedPillBar(
                    options = listOf(1 to "1 槽 · 省电", 2 to "2 槽 · 推荐", 3 to "3 槽 · 高并发"),
                    selected = settings.maxParallelWorkers,
                    onSelect = { app.settings.setMaxParallelWorkers(it) },
                )
            }
        }

        SectionLabel("角色模型路由")
        listOf(
            Triple(RoleRouteConfig.ROLE_ORCHESTRATOR, "总控规划", "只读分析项目，将目标自动拆解为并行子工单"),
            Triple(RoleRouteConfig.ROLE_WORKER, "实现工匠", "在隔离分支中编码、运行验证与按意见返工"),
            Triple(RoleRouteConfig.ROLE_REVIEWER, "代码审查", "审阅工单 Diff，输出通过或返工建议"),
        ).forEach { (roleId, title, desc) ->
            RoleRouteConfigCard(
                app = app,
                roleId = roleId,
                title = title,
                desc = desc,
                settings = settings,
                runtimeReady = runtime.ready,
                availableAgents = availableAgents,
            )
        }
    }

    if (showBoard) {
        SuperAgentBoardSheet(
            app = app,
            defaultCwd = settings.defaultCwd,
            onOpenConversation = { key ->
                showBoard = false
                onOpenConversation(key)
            },
            onDismiss = { showBoard = false },
        )
    }
}

@Composable
private fun RoleRouteConfigCard(
    app: GaliaisApplication,
    roleId: String,
    title: String,
    desc: String,
    settings: SettingsState,
    runtimeReady: Boolean,
    availableAgents: List<Pair<String, String>>,
) {
    val route = settings.roleRoutes[roleId] ?: RoleRouteConfig(engineId = "codex")
    val engine = remember(route.engineId) { EngineKind.of(route.engineId) }
    val resolvedProviderId = remember(route.providerId, route.engineId, settings) {
        when (route.providerId) {
            null -> when {
                engine.isCodexFamily -> settings.codexProviderId
                engine.isClaudeFamily -> settings.claudeProviderId
                else -> settings.agentProviders[route.engineId]
            }
            "" -> null
            else -> route.providerId
        }
    }
    var modelDraft by remember(roleId, route.model) { mutableStateOf(route.model ?: "") }
    var refreshTick by remember { mutableIntStateOf(0) }
    var models by remember(route.engineId, resolvedProviderId, runtimeReady, refreshTick) { mutableStateOf<List<ModelOption>>(emptyList()) }
    var loadingModels by remember(route.engineId, resolvedProviderId, runtimeReady, refreshTick) { mutableStateOf(false) }

    LaunchedEffect(route.engineId, resolvedProviderId, runtimeReady, settings.providers, refreshTick) {
        if (!runtimeReady) {
            models = emptyList()
            loadingModels = false
            return@LaunchedEffect
        }
        loadingModels = true
        try {
            models = app.conversations.modelsForEngine(engine, resolvedProviderId)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            models = emptyList()
        } finally {
            loadingModels = false
        }
    }

    val selectedCapability = remember(models, route.model) { models.selectedModel(route.model) }
    val efforts = remember(selectedCapability, resolvedProviderId, settings.customReasoningEfforts) {
        selectedCapability?.reasoningEfforts()
            ?: if (!resolvedProviderId.isNullOrBlank()) {
                com.galiais.agent.engine.mergeReasoningEfforts(REASONING_EFFORT_VALUES, settings.customReasoningEfforts)
            } else {
                REASONING_EFFORT_VALUES
            }
    }
    val selectableProviders = remember(settings.providers, settings.routingGroups, route.engineId) {
        settings.allSelectableProviders().filter { it.enabled }
    }

    CrispCard(padding = PaddingValues(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = MaterialTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                    Text(desc, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                }
                TagPill(resolveSuperAgentEngineLabel(route.engineId, settings), fg = G.accent, bg = G.accentContainer)
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                availableAgents.forEach { (id, name) ->
                    SelectableChip(
                        text = name,
                        selected = route.engineId == id,
                        onClick = {
                            if (route.engineId != id) {
                                app.settings.setRoleRoute(roleId, route.copy(engineId = id, model = null, effort = null))
                            }
                        },
                    )
                }
            }

            if (selectableProviders.isNotEmpty() || route.providerId != null) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("服务商", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SelectableChip(
                            text = "跟随默认",
                            selected = route.providerId == null,
                            onClick = { app.settings.setRoleRoute(roleId, route.copy(providerId = null, model = null, effort = null)) },
                        )
                        SelectableChip(
                            text = "官方服务商",
                            selected = route.providerId == "",
                            onClick = { app.settings.setRoleRoute(roleId, route.copy(providerId = "", model = null, effort = null)) },
                        )
                        selectableProviders.forEach { p ->
                            SelectableChip(
                                text = p.name,
                                selected = route.providerId == p.id,
                                onClick = { app.settings.setRoleRoute(roleId, route.copy(providerId = p.id, model = null, effort = null)) },
                            )
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("模型", style = MaterialTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.weight(1f))
                    if (runtimeReady) {
                        CompactActionButton(text = if (loadingModels) "读取中…" else "刷新模型", enabled = !loadingModels, onClick = { refreshTick++ })
                    }
                }
                if (models.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SelectableChip(
                            text = "引擎默认",
                            selected = route.model.isNullOrBlank(),
                            onClick = {
                                modelDraft = ""
                                app.settings.setRoleRoute(roleId, route.copy(model = null, effort = null))
                            },
                        )
                        models.take(10).forEach { opt ->
                            SelectableChip(
                                text = opt.label,
                                selected = route.model == opt.id,
                                onClick = {
                                    modelDraft = opt.id
                                    app.settings.setRoleRoute(roleId, route.copy(model = opt.id, effort = null))
                                },
                            )
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GaliaisTextField(
                        value = modelDraft,
                        onValueChange = { modelDraft = it.trim() },
                        label = { Text("自定义模型 ID") },
                        placeholder = { Text("留空跟随引擎默认") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.weight(1f),
                    )
                    SecondaryPillButton("应用", onClick = {
                        app.settings.setRoleRoute(roleId, route.copy(model = modelDraft.ifBlank { null }, effort = null))
                        app.conversations.notify("已更新「${roleDisplayName(roleId)}」模型路由")
                    })
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("推理强度", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SelectableChip(
                        text = "自动",
                        selected = route.effort == null,
                        onClick = { app.settings.setRoleRoute(roleId, route.copy(effort = null)) },
                    )
                    efforts.forEach { eff ->
                        SelectableChip(
                            text = effortLabel(eff),
                            selected = route.effort == eff,
                            onClick = { app.settings.setRoleRoute(roleId, route.copy(effort = eff)) },
                        )
                    }
                }
            }
        }
    }
}
