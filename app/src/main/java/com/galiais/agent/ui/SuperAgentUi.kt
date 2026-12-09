package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.engine.PlannedSubtask
import com.galiais.agent.engine.RoleRouteConfig
import com.galiais.agent.engine.TicketStage
import com.galiais.agent.engine.WorkTicket
import com.galiais.agent.engine.WorkspaceFiles
import com.galiais.agent.engine.WorkspaceGitProbe
import com.galiais.agent.engine.reviewStatusLabel
import com.galiais.agent.engine.roleDisplayName
import com.galiais.agent.engine.splitMultiFileDiff
import kotlinx.coroutines.launch

/**
 * 首页「需要你处理」注意力收件箱（遵循 dsh-superagent 000-philosophy.md）：
 * 无待办、无活跃工单时占 0 像素；有待审批 / 待验收 / 阻塞项时按优先级置顶展示。
 */
@Composable
fun AttentionInboxStrip(
    app: GaliaisApplication,
    requests: List<PendingRequest>,
    tickets: List<WorkTicket>,
    onOpenConversation: (ConversationKey) -> Unit,
    onOpenBoard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val busyTickets by app.superAgent.busyTickets.collectAsState()
    val runtime by app.runtime.snapshot.collectAsState()
    val attentionTickets = remember(tickets) { tickets.filter { it.stage.needsAttention } }
    val workingTickets = remember(tickets) { tickets.filter { it.stage == TicketStage.WORKING || it.stage == TicketStage.QUEUED } }
    val standaloneReqs = remember(requests, tickets) {
        val ticketConvKeys = tickets.mapNotNull { it.childConversation }.toSet()
        requests.filter { it.conversation != null && it.conversation !in ticketConvKeys }
    }
    if (standaloneReqs.isEmpty() && attentionTickets.isEmpty() && workingTickets.isEmpty()) return

    var diffTicket by remember { mutableStateOf<WorkTicket?>(null) }

    CrispCard(
        modifier = modifier,
        padding = PaddingValues(0.dp),
        borderColor = if (standaloneReqs.isNotEmpty() || attentionTickets.isNotEmpty()) G.warning.copy(alpha = 0.42f) else G.border,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpenBoard)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                GaliaisIcons.ShieldCheck,
                contentDescription = null,
                tint = if (standaloneReqs.isNotEmpty() || attentionTickets.isNotEmpty()) G.warning else G.accent,
                modifier = Modifier.size(16.dp),
            )
            Text(
                if (standaloneReqs.isNotEmpty() || attentionTickets.isNotEmpty())
                    "需要你处理 (${standaloneReqs.size + attentionTickets.size})"
                else "后台工单运行中 (${workingTickets.size})",
                style = MaterialTheme.typography.titleSmall,
                color = G.ink,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Text("工单看板 →", style = MaterialTheme.typography.labelSmall, color = G.accent, fontWeight = FontWeight.Medium)
        }

        if (standaloneReqs.isNotEmpty() || attentionTickets.isNotEmpty()) {
            Hairline()
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                standaloneReqs.take(2).forEach { req ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { req.conversation?.let(onOpenConversation) }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TagPill("待审批", fg = G.warning, bg = G.warningTint)
                        val desc = when (req) {
                            is PendingRequest.CommandApproval -> req.command
                            is PendingRequest.FileApproval -> "文件修改 (${req.changes.size})"
                            is PendingRequest.ToolApproval -> req.toolName
                            is PendingRequest.UserInput -> req.questions.firstOrNull()?.text ?: "需要回答问题"
                            is PendingRequest.Delegation -> "委派 → ${req.target.label}"
                            is PendingRequest.Elicitation -> req.message
                            is PendingRequest.PermissionGrant -> req.reason ?: "请求额外权限"
                        }
                        Text(desc, style = MaterialTheme.typography.bodySmall, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Icon(GaliaisIcons.ChevronRight, contentDescription = null, tint = G.inkSubtle, modifier = Modifier.size(15.dp))
                    }
                }
                attentionTickets.take(3).forEach { ticket ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { ticket.childConversation?.let(onOpenConversation) ?: onOpenBoard() }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val (badgeFg, badgeBg) = ticketStageColors(ticket.stage)
                        TagPill(ticket.stage.label, fg = badgeFg, bg = badgeBg)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(ticket.title, style = MaterialTheme.typography.bodySmall, color = G.ink, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (ticket.stage == TicketStage.AWAITING_REVIEW && (ticket.addedLines > 0 || ticket.removedLines > 0)) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("${ticket.filesChanged.size} 文件", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                                    Text("+${ticket.addedLines}", fontFamily = Mono, fontSize = 11.sp, color = G.success)
                                    Text("-${ticket.removedLines}", fontFamily = Mono, fontSize = 11.sp, color = G.danger)
                                }
                            }
                            if (!ticket.error.isNullOrBlank()) {
                                Text(ticket.error, style = MaterialTheme.typography.labelSmall, color = G.danger, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            ticket.diffWarning?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = G.warning) }
                        }
                        if (ticket.stage == TicketStage.AWAITING_REVIEW) {
                            val reviewLabel = reviewStatusLabel(ticket.reviewStatus)
                            if (reviewLabel.isNotEmpty()) {
                                val (rFg, rBg) = reviewStatusColors(ticket.reviewStatus)
                                TagPill(reviewLabel, fg = rFg, bg = rBg)
                            }
                            if (ticket.diffText.isNotBlank()) {
                                CompactActionButton(text = "Diff", onClick = { diffTicket = ticket })
                            }
                            val reviewBusy = ticket.reviewStatus == WorkTicket.REVIEW_RUNNING
                            TagPill(
                                if (ticket.id in busyTickets || reviewBusy) "处理中…" else "合并",
                                fg = G.success,
                                bg = G.successTint,
                                onClick = if (runtime.ready && ticket.id !in busyTickets && !reviewBusy) ({
                                    scope.launch { app.superAgent.mergeTicket(ticket.id) }
                                }) else null,
                            )
                        }
                    }
                }
            }
        }

        if (workingTickets.isNotEmpty() && (standaloneReqs.isNotEmpty() || attentionTickets.isNotEmpty())) {
            Hairline()
            Row(
                modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenBoard).padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PulsingDot(G.accent, size = 6.dp)
                Text(
                    "另有 ${workingTickets.size} 个工单在后台静默执行中",
                    style = MaterialTheme.typography.labelSmall,
                    color = G.inkMuted,
                )
            }
        }
    }

    diffTicket?.let { t ->
        val parsed by rememberBackgroundValue(emptyList<com.galiais.agent.engine.FileDiff>(), t.diffText) { splitMultiFileDiff(t.diffText) }
        DiffOverviewSheet(
            turnDiff = if (parsed.isEmpty()) t.diffText else null,
            edits = parsed,
            cwd = t.worktreePath,
            onDismiss = { diffTicket = null },
        )
    }
}

@Composable
private fun ticketStageColors(stage: TicketStage) = when (stage) {
    TicketStage.AWAITING_ANSWER -> G.warning to G.warningTint
    TicketStage.AWAITING_REVIEW -> G.success to G.successTint
    TicketStage.BLOCKED_FAILED -> G.danger to G.dangerTint
    TicketStage.WORKING -> G.accent to G.accentContainer
    TicketStage.MERGED -> G.success to G.successTint
    else -> G.inkMuted to G.surfaceSubtle
}

private data class ProjectTrustAction(val cwd: String, val execute: () -> Unit)

/** Mobile Super-Agent 工单编排抽屉：智能拆解、手动批量派发、并行隔离看板、交叉审查与返工合并闭环。 */
@Composable
fun SuperAgentBoardSheet(
    app: GaliaisApplication,
    defaultCwd: String,
    onOpenConversation: (ConversationKey) -> Unit,
    onDismiss: () -> Unit,
    initialGoal: String = "",
    onOpenSettings: (() -> Unit)? = null,
) {
    val settings by app.settings.state.collectAsState()
    val runtime by app.runtime.snapshot.collectAsState()
    val tickets by app.superAgent.tickets.collectAsState()
    val busyTickets by app.superAgent.busyTickets.collectAsState()
    val planning by app.superAgent.planning.collectAsState()
    val conversations by app.conversations.conversations.collectAsState()
    val scope = rememberCoroutineScope()
    val workspaceFiles = remember { WorkspaceFiles(app.runtime, app.envSsh) }

    var tab by rememberSaveable {
        mutableStateOf(
            when {
                initialGoal.isNotBlank() || planning.running || planning.plan != null -> "plan"
                tickets.any { it.active } -> "board"
                else -> "plan"
            },
        )
    }
    var targetCwd by remember(defaultCwd) { mutableStateOf(defaultCwd) }
    var isolateWorktree by remember { mutableStateOf(true) }
    var autoReview by remember { mutableStateOf(false) }
    var gitProbe by remember { mutableStateOf<WorkspaceGitProbe?>(null) }
    var probingGit by remember { mutableStateOf(false) }
    var probeSeq by remember { mutableIntStateOf(0) }
    var showGitWorkbench by remember { mutableStateOf(false) }

    var goalDraft by rememberSaveable(initialGoal) { mutableStateOf(initialGoal.ifBlank { planning.goal }) }
    val plannedDrafts = remember { mutableStateListOf<PlannedSubtask>() }
    val draftList = remember { mutableStateListOf(DraftTicketSpec()) }

    var diffTicket by remember { mutableStateOf<WorkTicket?>(null) }
    var trustAction by remember { mutableStateOf<ProjectTrustAction?>(null) }
    var confirmDiscardTicket by remember { mutableStateOf<WorkTicket?>(null) }
    var confirmMergeTicket by remember { mutableStateOf<WorkTicket?>(null) }
    var mergeSquash by remember { mutableStateOf(true) }
    var reviseTarget by remember { mutableStateOf<Pair<WorkTicket, String>?>(null) }
    var reviseInput by remember { mutableStateOf("") }
    var clearingFinished by remember { mutableStateOf(false) }

    LaunchedEffect(planning.plan) {
        plannedDrafts.clear()
        planning.plan?.tasks?.let { plannedDrafts.addAll(it) }
    }
    LaunchedEffect(targetCwd, runtime.ready, probeSeq) {
        if (!runtime.ready || targetCwd.isBlank()) {
            gitProbe = null
            probingGit = false
            return@LaunchedEffect
        }
        probingGit = true
        val res = app.superAgent.probeWorkspace(targetCwd)
        gitProbe = res
        probingGit = false
    }

    fun executeWithTrust(cwd: String, usesClaude: Boolean, action: () -> Unit) {
        if (usesClaude && cwd !in app.settings.state.value.trustedProjects) {
            trustAction = ProjectTrustAction(cwd, action)
        } else {
            action()
        }
    }

    fun routeUsesClaude(roleId: String): Boolean {
        val engId = settings.roleRoutes[roleId]?.engineId ?: "codex"
        return EngineKind.of(engId).isClaudeFamily
    }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Super-Agent 编排", style = MaterialTheme.typography.titleLarge, color = G.ink)
                    Text(
                        formatSuperAgentPipelineSummary(settings, activeTickets = 0) + " · 最大并发 ${settings.maxParallelWorkers}",
                        style = MaterialTheme.typography.labelSmall,
                        color = G.inkMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (onOpenSettings != null) {
                    CompactActionButton(text = "路由设置", onClick = { onDismiss(); onOpenSettings() })
                }
                SecondaryPillButton("关闭", onClick = onDismiss)
            }

            SegmentedPillBar(
                options = listOf(
                    "board" to "看板 (${tickets.size})",
                    "plan" to "智能拆解",
                    "dispatch" to "手动派发",
                ),
                selected = tab,
                onSelect = { tab = it },
                compact = true,
            )

            if (tab == "plan" || tab == "dispatch") {
                WorkspaceDispatchControls(
                    settings = settings,
                    targetCwd = targetCwd,
                    onSelectCwd = { targetCwd = it },
                    gitProbe = gitProbe,
                    probingGit = probingGit,
                    isolateWorktree = isolateWorktree,
                    onToggleIsolate = { isolateWorktree = it },
                    autoReview = autoReview,
                    onToggleAutoReview = { autoReview = it },
                    onOpenGitWorkbench = { showGitWorkbench = true },
                )
            }

            if (tab == "plan") {
                SuperAgentPlanTabContent(
                    settings = settings,
                    runtimeReady = runtime.ready,
                    targetCwd = targetCwd,
                    goalDraft = goalDraft,
                    onGoalChange = { goalDraft = it },
                    planning = planning,
                    editableTasks = plannedDrafts,
                    onUpdateTask = { idx, next -> if (idx in plannedDrafts.indices) plannedDrafts[idx] = next },
                    onStartPlan = {
                        val cwd = targetCwd.trim()
                        executeWithTrust(cwd, routeUsesClaude(RoleRouteConfig.ROLE_ORCHESTRATOR)) {
                            app.superAgent.planGoal(goalDraft, cwd)
                        }
                    },
                    onCancelPlan = { app.superAgent.cancelPlanning() },
                    onClearPlan = {
                        app.superAgent.clearPlan()
                        plannedDrafts.clear()
                    },
                    onSelectPlanCwd = { planCwd -> targetCwd = planCwd },
                    onOpenConversation = { conv -> onDismiss(); onOpenConversation(conv) },
                    onDispatchPlanned = {
                        val cwd = planning.plan?.repoCwd?.takeIf { it.isNotBlank() } ?: targetCwd.trim()
                        val effectiveIsolate = isolateWorktree && gitProbe?.isolationDefinitelyUnsupported != true
                        val selected = plannedDrafts.toList()
                        val usesClaude = selected.any { it.enabled && it.task.isNotBlank() && routeUsesClaude(it.role) } ||
                            (autoReview && routeUsesClaude(RoleRouteConfig.ROLE_REVIEWER))
                        executeWithTrust(cwd, usesClaude) {
                            runCatching {
                                app.superAgent.dispatchPlannedBatch(
                                    repoCwd = targetCwd.trim(),
                                    tasks = selected,
                                    isolatedWorktree = effectiveIsolate,
                                    autoReview = autoReview,
                                )
                            }.onSuccess {
                                goalDraft = ""
                                tab = "board"
                            }.onFailure { err ->
                                app.conversations.notify(err.message ?: "派发子工单失败")
                            }
                        }
                    },
                )
            } else if (tab == "dispatch") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("快捷模板", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                    SelectableChip(
                        text = "双工匠并行",
                        selected = false,
                        onClick = {
                            draftList.clear()
                            draftList.add(DraftTicketSpec(title = "核心实现", role = RoleRouteConfig.ROLE_WORKER))
                            draftList.add(DraftTicketSpec(title = "测试与边界校验", role = RoleRouteConfig.ROLE_WORKER))
                        },
                    )
                    SelectableChip(
                        text = "实现 + 审查",
                        selected = false,
                        onClick = {
                            draftList.clear()
                            draftList.add(DraftTicketSpec(title = "功能实现", role = RoleRouteConfig.ROLE_WORKER))
                            autoReview = true
                        },
                    )
                    SelectableChip(
                        text = "A/B 对比",
                        selected = false,
                        onClick = {
                            draftList.clear()
                            draftList.add(DraftTicketSpec(title = "方案 A", role = RoleRouteConfig.ROLE_WORKER))
                            draftList.add(DraftTicketSpec(title = "方案 B", role = RoleRouteConfig.ROLE_WORKER))
                        },
                    )
                }

                draftList.forEachIndexed { idx, spec ->
                    CrispCard(padding = PaddingValues(12.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("工单 #${idx + 1}", style = MaterialTheme.typography.labelMedium, color = G.inkMuted, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                if (draftList.size > 1) {
                                    CompactActionButton(text = "移除", danger = true, onClick = { draftList.removeAt(idx) })
                                }
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(
                                    RoleRouteConfig.ROLE_WORKER to "实现工匠",
                                    RoleRouteConfig.ROLE_REVIEWER to "代码审查",
                                    RoleRouteConfig.ROLE_ORCHESTRATOR to "总控规划",
                                ).forEach { (roleId, label) ->
                                    val engId = settings.roleRoutes[roleId]?.engineId ?: "codex"
                                    SelectableChip(
                                        text = "$label · ${resolveSuperAgentEngineLabel(engId, settings)}",
                                        selected = spec.role == roleId,
                                        onClick = { draftList[idx] = spec.copy(role = roleId) },
                                    )
                                }
                            }
                            GaliaisTextField(
                                value = spec.title,
                                onValueChange = { draftList[idx] = spec.copy(title = it) },
                                label = { Text("工单标题") },
                                placeholder = { Text("可选，留空自动提取首行") },
                                singleLine = true,
                                shape = D.fieldShape,
                                colors = galiaisTextFieldColors(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            GaliaisTextField(
                                value = spec.task,
                                onValueChange = { draftList[idx] = spec.copy(task = it) },
                                label = { Text("任务目标与验收要求") },
                                minLines = 2,
                                maxLines = 5,
                                shape = D.fieldShape,
                                colors = galiaisTextFieldColors(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }

                if (draftList.size < 4) {
                    SecondaryPillButton(
                        text = "+ 再加一个并行工单",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { draftList.add(DraftTicketSpec()) },
                    )
                }
                PrimaryPillButton(
                    text = "派发执行 (${draftList.count { it.task.isNotBlank() }})",
                    modifier = Modifier.fillMaxWidth(),
                    enabled = runtime.ready && targetCwd.isNotBlank() && draftList.any { it.task.isNotBlank() },
                    onClick = {
                        val cwd = targetCwd.trim()
                        val specs = draftList.filter { it.task.isNotBlank() }.map { Triple(it.title, it.task, it.role) }
                        val isolated = isolateWorktree && gitProbe?.isolationDefinitelyUnsupported != true
                        val usesClaude = specs.any { routeUsesClaude(it.third) } || (autoReview && routeUsesClaude(RoleRouteConfig.ROLE_REVIEWER))
                        executeWithTrust(cwd, usesClaude) {
                            app.superAgent.dispatchBatch(repoCwd = cwd, specs = specs, isolatedWorktree = isolated, autoReview = autoReview)
                            draftList.clear()
                            draftList.add(DraftTicketSpec())
                            tab = "board"
                        }
                    },
                )
            } else {
                val activeCount = tickets.count { it.active }
                val finishedCount = tickets.size - activeCount
                if (tickets.isEmpty()) {
                    EmptyStateView(
                        icon = GaliaisIcons.GitBranch,
                        title = "暂无编排工单",
                        description = "在「智能拆解」中输入完整需求由总控自动拆分，或在「手动派发」中并行创建多工单。",
                        actionLabel = "开始智能拆解",
                        onAction = { tab = "plan" },
                        compact = true,
                    )
                } else {
                    var boardVizMode by rememberSaveable { mutableStateOf("cards") }
                    var selectedDagId by remember { mutableStateOf<String?>(null) }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "进行中 $activeCount · 已完结 $finishedCount",
                            style = MaterialTheme.typography.labelSmall,
                            color = G.inkMuted,
                            modifier = Modifier.weight(1f),
                        )
                        SegmentedPillBar(
                            options = listOf("cards" to "卡片", "dag" to "拓扑与泳道"),
                            selected = boardVizMode,
                            onSelect = { boardVizMode = it },
                            fillWidth = false,
                            compact = true,
                        )
                        if (finishedCount > 0) {
                            CompactActionButton(
                                text = if (clearingFinished) "清理中…" else "清理已完结",
                                enabled = runtime.ready && !clearingFinished,
                                onClick = {
                                    clearingFinished = true
                                    scope.launch {
                                        app.superAgent.clearFinishedTickets()
                                        clearingFinished = false
                                    }
                                },
                            )
                        }
                    }
                    if (boardVizMode == "dag") {
                        val dagNodes = remember(tickets, settings) {
                            tickets.map { t ->
                                val st = when (t.stage) {
                                    TicketStage.MERGED -> "done"
                                    TicketStage.AWAITING_REVIEW -> if (t.reviewStatus == WorkTicket.REVIEW_CHANGES_REQUESTED) "review" else "done"
                                    TicketStage.WORKING, TicketStage.AWAITING_ANSWER -> "running"
                                    TicketStage.BLOCKED_FAILED, TicketStage.DISCARDED -> "failed"
                                    TicketStage.QUEUED -> "pending"
                                }
                                NativeDagNode(
                                    id = t.id,
                                    title = t.title.ifBlank { t.id },
                                    subtitle = "${roleDisplayName(t.role)} · ${resolveSuperAgentEngineLabel(t.engineId, settings)}",
                                    status = st,
                                    badge = if (t.addedLines > 0 || t.removedLines > 0) "+${t.addedLines}/-${t.removedLines}" else "",
                                )
                            }
                        }
                        val dagEdges = remember(tickets) {
                            tickets.mapNotNull { t ->
                                val dep = t.dependsOnTicketId?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                                NativeDagEdge(fromId = dep, toId = t.id)
                            }
                        }
                        val swimItems = remember(tickets) {
                            val now = System.currentTimeMillis()
                            tickets.map { t ->
                                val endTs = if (t.stage == TicketStage.WORKING || t.stage == TicketStage.AWAITING_ANSWER) maxOf(now, t.updatedAt + 1000L) else maxOf(t.updatedAt, t.createdAt + 1000L)
                                NativeSwimlaneItem(
                                    id = t.id,
                                    lane = "${roleDisplayName(t.role)} (${resolveSuperAgentEngineLabel(t.engineId, settings)})",
                                    label = t.title.ifBlank { t.id },
                                    startMs = t.createdAt,
                                    endMs = endTs,
                                    status = when (t.stage) {
                                        TicketStage.MERGED, TicketStage.AWAITING_REVIEW -> "done"
                                        TicketStage.BLOCKED_FAILED, TicketStage.DISCARDED -> "failed"
                                        TicketStage.WORKING, TicketStage.AWAITING_ANSWER -> "running"
                                        TicketStage.QUEUED -> "pending"
                                    },
                                )
                            }
                        }
                        CrispCard(padding = PaddingValues(12.dp)) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("任务依赖 DAG（点击节点查看详情）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                                NativeDagGraphView(
                                    nodes = dagNodes,
                                    edges = dagEdges,
                                    selectedNodeId = selectedDagId,
                                    onNodeClick = { n -> selectedDagId = if (selectedDagId == n.id) null else n.id },
                                )
                                tickets.firstOrNull { it.id == selectedDagId }?.let { sel ->
                                    Hairline()
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Column(Modifier.weight(1f)) {
                                            Text(sel.title, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(sel.summary.ifBlank { sel.task }, style = MaterialTheme.typography.labelSmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        }
                                        sel.childConversation?.let { conv ->
                                            CompactActionButton("进入会话", tonal = true, onClick = { onDismiss(); onOpenConversation(conv) })
                                        }
                                        if (sel.diffText.isNotBlank()) {
                                            CompactActionButton("查看 Diff", onClick = { diffTicket = sel })
                                        }
                                    }
                                }
                            }
                        }
                        CrispCard(padding = PaddingValues(12.dp)) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("并行执行泳道时间轴", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                                NativeSwimlaneTimeline(
                                    items = swimItems,
                                    onItemClick = { item ->
                                        tickets.firstOrNull { it.id == item.id }?.childConversation?.let { conv ->
                                            onDismiss()
                                            onOpenConversation(conv)
                                        }
                                    },
                                )
                            }
                        }
                    } else {
                    ScrollableItems(tickets, maxHeight = 540.dp, gap = 12.dp) { t ->
                        SuperAgentTicketCard(
                            ticket = t,
                            allTickets = tickets,
                            settings = settings,
                            childState = t.childConversation?.let { conversations[it] },
                            busy = t.id in busyTickets,
                            runtimeReady = runtime.ready,
                            onOpenConversation = { conv ->
                                onDismiss()
                                onOpenConversation(conv)
                            },
                            onInspectDiff = {
                                scope.launch {
                                    val refreshed = app.superAgent.refreshTicketDiff(t.id) ?: t
                                    diffTicket = refreshed
                                }
                            },
                            onTriggerReview = {
                                executeWithTrust(t.repoCwd, routeUsesClaude(RoleRouteConfig.ROLE_REVIEWER)) {
                                    scope.launch { app.superAgent.reviewTicket(t.id) }
                                }
                            },
                            onRequestRevise = { initialFeedback ->
                                reviseInput = initialFeedback
                                reviseTarget = t to initialFeedback
                            },
                            onRequestMerge = {
                                mergeSquash = true
                                confirmMergeTicket = t
                            },
                            onCancel = { scope.launch { app.superAgent.cancelTicket(t.id) } },
                            onRetry = {
                                executeWithTrust(t.repoCwd, EngineKind.of(t.engineId).isClaudeFamily) {
                                    app.superAgent.retryTicket(t.id)
                                }
                            },
                            onDiscard = { confirmDiscardTicket = t },
                            onRemove = { scope.launch { app.superAgent.removeTicket(t.id) } },
                        )
                    }
                    }
                }
            }
        }
    }

    if (showGitWorkbench) {
        GitOverviewSheet(
            files = workspaceFiles,
            cwd = targetCwd,
            onNotify = app.conversations::notify,
            onDismiss = {
                showGitWorkbench = false
                probeSeq++
            },
        )
    }

    diffTicket?.let { t ->
        val parsed by rememberBackgroundValue(emptyList<com.galiais.agent.engine.FileDiff>(), t.diffText) { splitMultiFileDiff(t.diffText) }
        DiffOverviewSheet(
            turnDiff = if (parsed.isEmpty()) t.diffText else null,
            edits = parsed,
            cwd = t.worktreePath,
            onDismiss = { diffTicket = null },
        )
    }

    reviseTarget?.let { (t, _) ->
        GaliaisAlertDialog(
            title = if (t.stage == TicketStage.AWAITING_REVIEW) "要求工单返工" else "追加指令并重试",
            onDismissRequest = { reviseTarget = null },
            confirmText = "派发返工",
            confirmEnabled = runtime.ready && reviseInput.isNotBlank(),
            dismissText = "取消",
            onConfirm = {
                val feedback = reviseInput.trim()
                reviseTarget = null
                executeWithTrust(t.repoCwd, EngineKind.of(t.engineId).isClaudeFamily) {
                    app.superAgent.reviseTicket(t.id, feedback)
                }
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "将在原隔离目录与原会话中继续修改「${t.title}」，保留已有上下文。",
                    style = MaterialTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
                GaliaisTextField(
                    value = reviseInput,
                    onValueChange = { reviseInput = it },
                    label = { Text("修改意见或补充要求") },
                    minLines = 3,
                    maxLines = 7,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    confirmMergeTicket?.let { t ->
        GaliaisAlertDialog(
            title = if (t.isolated) "合并工单改动？" else "标记工单完成？",
            onDismissRequest = { confirmMergeTicket = null },
            confirmText = if (t.isolated) "确认合并" else "确认完成",
            confirmEnabled = runtime.ready,
            dismissText = "取消",
            onConfirm = {
                val useSquash = mergeSquash
                confirmMergeTicket = null
                scope.launch { app.superAgent.mergeTicket(t.id, squash = useSquash) }
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    if (t.isolated) {
                        "将把工单「${t.title}」的改动合并回主工作区（${t.filesChanged.size} 文件，+${t.addedLines}/-${t.removedLines}）。"
                    } else {
                        "工单「${t.title}」已在当前目录直接修改完成，确认后将归档为已完成状态。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
                if (t.reviewStatus == WorkTicket.REVIEW_CHANGES_REQUESTED) {
                    Text(
                        "提示：代码审查建议返工，建议先处理审查意见后再合并。",
                        style = MaterialTheme.typography.bodySmall,
                        color = G.warning,
                    )
                }
                if (t.isolated) {
                    SegmentedPillBar(
                        options = listOf(true to "压缩单提交", false to "保留提交历史"),
                        selected = mergeSquash,
                        onSelect = { mergeSquash = it },
                        compact = true,
                    )
                }
            }
        }
    }
    confirmDiscardTicket?.let { t ->
        GaliaisConfirmDialog(
            title = "丢弃工单与隔离改动？",
            message = "将永久删除工单「${t.title}」的隔离分支及所有未合并代码改动，无法撤销。",
            confirmText = "确认丢弃",
            danger = true,
            onConfirm = {
                confirmDiscardTicket = null
                scope.launch { app.superAgent.discardTicket(t.id) }
            },
            onDismiss = { confirmDiscardTicket = null },
        )
    }
    trustAction?.let { pending ->
        GaliaisConfirmDialog(
            title = "信任此项目？",
            message = "Claude 将加载此项目及其工单隔离目录中的配置和钩子。请确认项目来源可信。\n\n${pending.cwd}",
            confirmText = "信任并执行",
            confirmEnabled = runtime.ready,
            onConfirm = {
                app.settings.trust(pending.cwd)
                trustAction = null
                pending.execute()
            },
            onDismiss = { trustAction = null },
        )
    }
}
