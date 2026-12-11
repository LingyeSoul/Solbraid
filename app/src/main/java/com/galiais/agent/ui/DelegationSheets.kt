package com.galiais.agent.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ds.SolActionStrip
import com.galiais.agent.ui.ds.SolBadge
import com.galiais.agent.ui.ds.SolButton
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolSingleLineText
import com.galiais.agent.ui.ds.SolSize
import com.galiais.agent.ui.ds.SolTone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** 仅在子会话（需返回父会话）或当前会话存在运行中子代理时显示顶部上下文条，普通空闲对话不常驻占屏。 */
internal fun shouldShowDelegationNavigationBar(parent: ConversationKey?, activeRunsCount: Int): Boolean =
    parent != null || activeRunsCount > 0

/** 全局默认、会话覆盖和单次审批共用同一编辑器；保存不修改已运行的子代理。 */
@Composable
internal fun DelegationConfigSheet(
    app: GaliaisApplication,
    title: String,
    initial: DelegationOverride,
    parent: ConversationState? = null,
    request: PendingRequest.Delegation? = null,
    snapshot: DelegationApprovalSnapshot? = null,
    onDismiss: () -> Unit,
    onSave: (DelegationOverride, Boolean) -> Unit,
) {
    val settings by app.settings.state.collectAsState()
    val runtime by app.runtime.snapshot.collectAsState()
    val plugins by app.extensions.hostPlugins.collectAsState()
    val hubStatuses by app.conversations.hub.statuses.collectAsState()
    val pending by app.conversations.requests.collectAsState()
    val available = remember(plugins, runtime, hubStatuses) { app.conversations.delegation.availableEngines() }
    var agentId by rememberSaveable(request?.engine?.id, request?.requestId, parent?.summary?.key?.route) { mutableStateOf(initial.agentId) }
    var providerId by rememberSaveable(request?.engine?.id, request?.requestId, parent?.summary?.key?.route) { mutableStateOf(initial.providerId) }
    var model by rememberSaveable(request?.engine?.id, request?.requestId, parent?.summary?.key?.route) { mutableStateOf(initial.model.orEmpty()) }
    var effort by rememberSaveable(request?.engine?.id, request?.requestId, parent?.summary?.key?.route) { mutableStateOf(initial.effort) }
    var serviceTier by rememberSaveable(request?.engine?.id, request?.requestId, parent?.summary?.key?.route) { mutableStateOf(initial.serviceTier) }
    var saveForSession by rememberSaveable(request?.engine?.id, request?.requestId, parent?.summary?.key?.route) { mutableStateOf(false) }
    val resuming = request?.resumeSessionId != null
    val from = parent?.summary?.key?.engine ?: request?.engine ?: EngineKind.CODEX
    val cwd = request?.cwd ?: parent?.summary?.cwd ?: settings.defaultCwd
    val draft = DelegationOverride(agentId, providerId, model.takeIf { it.isNotBlank() }, effort, serviceTier)
        .normalized(settings.customReasoningEfforts, settings.customServiceTiers)
    val preview = snapshot?.edited(draft) ?: resolveDelegationLaunchConfig(
        from, parent, settings, cwd,
        explicitTarget = agentId?.let(EngineKind::of), explicitProviderId = providerId,
        explicitModel = draft.model, explicitEffort = effort, explicitServiceTier = serviceTier, applyUserDefaults = false,
    )
    val target = preview.target
    val hasTargetContext = parent != null || agentId != null
    var refresh by remember { mutableIntStateOf(0) }
    var models by remember(target, preview.providerId, runtime.ready, refresh) { mutableStateOf<List<ModelOption>>(emptyList()) }
    var loading by remember(target, preview.providerId, runtime.ready, refresh) { mutableStateOf(true) }
    var catalogError by remember(target, preview.providerId, runtime.ready, refresh) { mutableStateOf<String?>(null) }
    LaunchedEffect(hasTargetContext, target, preview.providerId, runtime.ready, settings.providers, refresh) {
        catalogError = null
        models = emptyList()
        loading = hasTargetContext
        if (!hasTargetContext) return@LaunchedEffect
        try {
            models = app.conversations.modelsForEngine(target, preview.providerId)
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) { catalogError = error.message ?: "模型列表读取失败" }
        finally { loading = false }
    }
    val capability = models.selectedModel(preview.model)
    val isCustomTargetProvider = !preview.providerId.isNullOrEmpty()
    val efforts = if (isCustomTargetProvider) {
        capability?.reasoningEfforts() ?: mergeReasoningEfforts(REASONING_EFFORT_VALUES, settings.customReasoningEfforts)
    } else {
        capability?.reasoningEfforts() ?: REASONING_EFFORT_VALUES
    }
    val serviceTiers = if (target.isCodexFamily) {
        if (isCustomTargetProvider) {
            capability?.serviceTiers ?: mergeServiceTiers(emptyList(), settings.customServiceTiers, includeBuiltinDefaults = true)
        } else {
            mergeServiceTiers(capability?.serviceTiers.orEmpty(), emptyList(), includeBuiltinDefaults = true)
        }
    } else emptyList()
    val providerError = if (hasTargetContext) validateDelegationProvider(settings, target, preview.providerId) else null
    val effortError = if (!loading && preview.effort != null && capability != null && preview.effort !in efforts)
        "实际推理强度 ${preview.effort} 不受所选模型支持，请重新选择" else null
    val tierError = if (!loading && target.isCodexFamily && preview.serviceTier != null && capability != null && serviceTiers.none { it.id == preview.serviceTier })
        "实际速度档位 ${preview.serviceTier} 不受所选模型支持，请重新选择" else null
    val modelError = if (model.trim().length > 120) "模型 ID 不能超过 120 个字符" else null
    val unavailable = hasTargetContext && available.none { it == target }
    val stillPending = request == null || pending.any { it.engine == request.engine && it.requestId == request.requestId }
    LaunchedEffect(stillPending) { if (!stillPending) onDismiss() }
    GaliaisSheetScaffold(
        title = title, onDismiss = onDismiss,
        footer = {
            PrimaryPillButton(if (request == null) "保存配置" else "按此配置允许", onClick = { onSave(draft, saveForSession) },
                enabled = stillPending && !unavailable && providerError == null && effortError == null && tierError == null && modelError == null,
                modifier = Modifier.fillMaxWidth())
        },
    ) {
            Text(
                if (resuming) "续跑保留子会话上下文，仅可调整模型、推理强度与速度档位。"
                else "留空项继承父会话或目标默认配置，仅对新委派生效。",
                style = MaterialTheme.typography.bodySmall, color = G.inkMuted,
            )
            SectionLabel("Agent")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (!resuming) SelectableChip("继承父会话", agentId == null, onClick = {
                    agentId = null; providerId = null; model = ""; effort = null; serviceTier = null
                }, role = Role.RadioButton)
                available.forEach { engine ->
                    SelectableChip(engine.label, agentId == engine.id, onClick = {
                        if (agentId != engine.id) { agentId = engine.id; providerId = null; model = ""; effort = null; serviceTier = null }
                    }, enabled = !resuming || engine == request.target, role = Role.RadioButton)
                }
            }
            if (unavailable) Text("所选 Agent 不可用：$agentId，请重新选择。", color = G.danger, style = MaterialTheme.typography.bodySmall)
            SectionLabel("服务商")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val choices = listOf(null to "继承 / 目标默认", "" to "官方服务商") + settings.allSelectableProviders()
                    .filter { it.enabled && (!hasTargetContext || it.supportsDelegationAgent(target.id)) }.map { it.id to it.name }
                choices.forEach { (id, label) ->
                    SelectableChip(label, providerId == id, onClick = {
                        if (providerId != id) { providerId = id; model = ""; effort = null; serviceTier = null }
                    }, enabled = !resuming || id == request.providerId, role = Role.RadioButton)
                }
            }
            SectionLabel("模型")
            GaliaisTextField(
                value = model, onValueChange = { model = it; effort = null; serviceTier = null },
                isError = modelError != null,
                label = { Text("模型 ID（留空继承 / 目标默认）") }, singleLine = true,
                shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth(),
            )
            if (hasTargetContext) {
                if (loading) Text("正在读取模型…", color = G.inkMuted, style = MaterialTheme.typography.bodySmall)
                else if (models.isEmpty()) {
                    Text(catalogError ?: "暂无模型列表，可手动输入模型 ID。", color = G.inkMuted, style = MaterialTheme.typography.bodySmall)
                    SecondaryPillButton("刷新模型", onClick = { refresh++ })
                }
                val matches = models.filter { model.isBlank() || it.id.contains(model, true) || it.label.contains(model, true) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    matches.take(12).forEach { option ->
                        SelectableChip(option.label, model == option.id, onClick = { model = option.id; effort = null; serviceTier = null }, role = Role.RadioButton)
                    }
                }
                if (matches.size > 12) Text("输入模型名称筛选其余 ${matches.size - 12} 项。", color = G.inkMuted, style = MaterialTheme.typography.bodySmall)
            } else Text("选择 Agent 后可读取模型，留空则继承父会话。", color = G.inkMuted, style = MaterialTheme.typography.bodySmall)
            SectionLabel("推理强度")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SelectableChip("继承 / 自动", effort == null, onClick = { effort = null }, role = Role.RadioButton)
                efforts.forEach { value ->
                    SelectableChip(effortLabel(value), effort == value, onClick = { effort = value }, role = Role.RadioButton)
                }
            }
            if (target.isCodexFamily && serviceTiers.isNotEmpty()) {
                SectionLabel("速度档位")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SelectableChip("继承 / 默认", serviceTier == null, onClick = { serviceTier = null }, role = Role.RadioButton)
                    serviceTiers.forEach { tier ->
                        SelectableChip(serviceTierLabel(tier.id, tier.name), serviceTier == tier.id, onClick = { serviceTier = tier.id }, role = Role.RadioButton)
                    }
                }
            }
            if (hasTargetContext) {
                val route = listOfNotNull(
                    preview.target.label,
                    preview.providerId?.let { if (it.isEmpty()) "官方服务商" else settings.provider(it)?.name ?: "服务商不可用" },
                    preview.model ?: "引擎默认模型",
                    preview.effort?.let(::effortLabel) ?: "模型默认强度",
                    preview.serviceTier?.let(::serviceTierDisplayName),
                ).joinToString(" · ")
                Text("实际执行：$route", style = MaterialTheme.typography.bodySmall, color = G.ink)
            } else Text(formatDelegationRouteSummary(draft, settings), style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
            listOfNotNull(providerError, effortError, tierError, modelError).forEach { Text(it, color = G.danger, style = MaterialTheme.typography.bodySmall) }
            if (request != null) {
                Text("工作目录：$cwd", style = MaterialTheme.typography.bodySmall, color = G.ink)
                if (target == EngineKind.CLAUDE) Text(
                    "允许即信任此工作目录，项目配置与钩子可能执行命令。",
                    style = MaterialTheme.typography.bodySmall, color = G.warning,
                )
                if (!resuming) SettingsToggleRow("记为本会话配置", "仅记住路由，不自动批准后续请求", saveForSession, { saveForSession = it })
            }
            if (!resuming) SecondaryPillButton("全部继承父会话", onClick = { agentId = null; providerId = null; model = ""; effort = null })
    }
}

@Composable
fun DelegationApprovalSheet(app: GaliaisApplication, request: PendingRequest.Delegation, onDismiss: () -> Unit) {
    val snapshot = app.conversations.delegation.approvalSnapshot(request)
    if (snapshot == null) {
        LaunchedEffect(request) { onDismiss() }
        return
    }
    DelegationConfigSheet(
        app, "调整子代理并批准", DelegationOverride(request.target.id, request.providerId, request.model, request.effort, request.serviceTier),
        parent = snapshot.parent, request = request, snapshot = snapshot, onDismiss = onDismiss,
    ) { override, save ->
        app.conversations.resolve(request, Decision.AllowDelegation(
            target = override.agentId?.let(EngineKind::of),
            providerId = override.providerId, model = override.model, effort = override.effort,
            serviceTier = override.serviceTier,
            saveAsSessionOverride = save,
        ))
        onDismiss()
    }
}

/** 仅在子会话返回父会话或存在运行中子代理时显示的轻量上下文导航条；进入子会话不重启正在执行的轮次。 */
@Composable
fun DelegationNavigationBar(
    parent: ConversationKey?,
    runs: List<ActiveDelegationInfo>,
    summary: String,
    onOpenParent: (ConversationKey) -> Unit,
    onManage: () -> Unit,
    parentKind: ConversationParentKind? = null,
) {
    val awaiting = parent == null && runs.any { it.awaitingApproval }
    val stripBg = when {
        awaiting -> G.warningTint
        D.material -> MaterialTheme.colorScheme.surfaceContainerLow
        else -> G.surfaceSubtle
    }
    Column(Modifier.fillMaxWidth()) {
        Surface(color = stripBg, modifier = Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 38.dp)
                    .clickable(role = Role.Button) { if (parent != null) onOpenParent(parent) else onManage() }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (parent == null) {
                    if (awaiting) {
                        Icon(GaliaisIcons.AlertTriangle, contentDescription = null, tint = G.warning, modifier = Modifier.size(13.5.dp))
                    } else if (runs.isNotEmpty()) {
                        PulsingDot(G.accent, size = 6.dp)
                    }
                }
                Text(
                    text = when {
                        parent != null && parentKind == ConversationParentKind.FORK -> "← 返回原会话"
                        parent != null -> "← 返回父会话"
                        else -> "子代理${if (runs.isNotEmpty()) " · ${runs.size} 运行中" else ""}"
                    },
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (awaiting) G.warning else G.accent,
                )
                val trailingText = when {
                    parent != null -> parent.engine.label
                    awaiting -> "有子代理等待确认 →"
                    else -> summary
                }
                if (trailingText.isNotBlank()) {
                    Text(
                        text = trailingText,
                        modifier = Modifier.widthIn(max = 180.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.End,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (awaiting) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (awaiting) G.warning else G.inkMuted,
                    )
                }
            }
        }
        Hairline()
    }
}

@Composable
fun DelegationsSheet(
    app: GaliaisApplication,
    parentKey: ConversationKey,
    onOpenConversation: (ConversationKey) -> Unit,
    onOpenNative: () -> Unit,
    onDismiss: () -> Unit,
) {
    val settings by app.settings.state.collectAsState()
    val all by app.conversations.conversations.collectAsState()
    val active by app.conversations.delegation.activeDelegations.collectAsState()
    val overrides by app.conversations.delegation.sessionOverrides.collectAsState()
    val parent = all[parentKey]
    val runs = active.filter { it.parent == parentKey }
    val children = all.values.filter {
        it.summary.parent == parentKey &&
            it.summary.parentKind != ConversationParentKind.FORK &&
            runs.none { run -> run.child == it.summary.key }
    }
        .sortedByDescending { it.summary.updatedAt }
    var edit by remember(parentKey) { mutableStateOf(false) }
    val now by rememberSharedSecondClockMs(active = runs.isNotEmpty())
    if (edit) {
        DelegationConfigSheet(app, "本会话子代理配置", overrides[parentKey] ?: settings.delegationDefaults(), parent,
            onDismiss = { edit = false }, onSave = { override, _ ->
                app.conversations.delegation.setSessionOverride(parentKey, override); edit = false
            })
        return
    }
    GaliaisSheet(onDismissRequest = onDismiss) {
        LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding(), contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item(key = "header", contentType = "header") {
                Text("子代理", style = MaterialTheme.typography.titleLarge, color = G.ink)
                Text("当前会话自动委派的子代理，可进入查看进度或处理审批；如需用户主导拆解并隔离并行，请使用 Super-Agent 编排。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
            }
            if (parent?.summary?.parent == null) item(key = "route-config", contentType = "route-card") {
                CrispCard {
                    Text(if (overrides.containsKey(parentKey)) "本会话配置" else "跟随全局默认", style = MaterialTheme.typography.titleSmall, color = G.ink)
                    Text(formatDelegationRouteSummary(overrides[parentKey], settings, parentKey.engine, parent?.model), style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryPillButton("选择 Agent / 模型", onClick = { edit = true }, modifier = Modifier.weight(1f))
                        if (overrides.containsKey(parentKey)) {
                            SecondaryPillButton("跟随全局默认", onClick = { app.conversations.delegation.setSessionOverride(parentKey, null) }, modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
            if (!settings.delegationEnabled) item(key = "disabled-warn", contentType = "notice") { Text("委派已关闭，可在「工作区与会话」设置中启用。", color = G.warning, style = MaterialTheme.typography.bodySmall) }
            if (runs.isNotEmpty()) item(key = "sec-runs", contentType = "section") { SectionLabel("运行中 · ${runs.size}") }
            items(runs, key = { "run-${it.itemId}" }, contentType = { "run-card" }) { run ->
                CrispCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        SolSingleLineText(
                            text = run.description ?: run.task.take(100),
                            style = MaterialTheme.typography.titleSmall,
                            color = G.ink,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        SolBadge(
                            text = if (run.awaitingApproval) "待审批" else formatDelegationDuration(now - run.startedAtMs),
                            tone = if (run.awaitingApproval) SolTone.Warning else SolTone.Accent,
                            tabularNumbers = true,
                        )
                    }
                    SolSingleLineText(
                        text = listOfNotNull(run.target.label, run.model, run.effort).joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = G.inkMuted,
                    )
                    Text(run.liveActivity ?: "正在处理任务", style = MaterialTheme.typography.bodySmall, color = if (run.awaitingApproval) G.warning else G.ink)
                    SolSingleLineText(
                        text = "工具 ${run.toolCount} · 文件 ${run.fileEditCount}",
                        style = MaterialTheme.typography.labelSmall,
                        color = G.inkMuted,
                        tabularNumbers = true,
                    )
                    SolActionStrip(spacing = 8.dp) {
                        SolButton(
                            text = if (run.awaitingApproval) "进入并处理审批" else if (run.child == null) "正在创建…" else "进入子会话",
                            enabled = run.child != null,
                            onClick = { run.child?.let { onDismiss(); onOpenConversation(it) } },
                            variant = SolButtonVariant.Solid,
                            tone = if (run.awaitingApproval) SolTone.Warning else SolTone.Accent,
                            size = SolSize.Sm,
                        )
                        SolButton(
                            text = "取消",
                            onClick = { app.conversations.cancelDelegation(parentKey, run.itemId) },
                            variant = SolButtonVariant.Tonal,
                            tone = SolTone.Danger,
                            size = SolSize.Sm,
                        )
                    }
                }
            }
            if (children.isNotEmpty()) item(key = "sec-children", contentType = "section") { SectionLabel("子会话记录 · ${children.size}") }
            items(children, key = { "child-${it.summary.key.route}" }, contentType = { "child-card" }) { child ->
                CrispCard(onClick = { onDismiss(); onOpenConversation(child.summary.key) }) {
                    Text(child.summary.title, style = MaterialTheme.typography.titleSmall, color = G.ink)
                    Text(listOfNotNull(child.summary.key.engine.label, child.model, if (child.running) "运行中" else "查看记录 →").joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                }
            }
            if (runs.isEmpty() && children.isEmpty()) item(key = "empty", contentType = "empty") {
                EmptyStateView(
                    icon = GaliaisIcons.Sparkles,
                    title = "暂无委派记录",
                    description = "委派任务后将在此实时显示子代理进度与历史记录。",
                    compact = true,
                )
            }
            item(key = "claude-native", contentType = "footer") { SecondaryPillButton("原生子代理记录", onClick = { onDismiss(); onOpenNative() }, modifier = Modifier.fillMaxWidth()) }
            item(key = "close-btn", contentType = "footer") { SecondaryPillButton("关闭", onClick = onDismiss, modifier = Modifier.fillMaxWidth()) }
        }
    }
}
