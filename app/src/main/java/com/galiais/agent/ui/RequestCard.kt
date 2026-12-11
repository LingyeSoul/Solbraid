package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.engine.ArtifactKind
import com.galiais.agent.engine.ChatArtifact
import com.galiais.agent.engine.Decision
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ElicitationField
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.ui.ds.SolActionStrip
import com.galiais.agent.ui.ds.SolButton
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolSize
import com.galiais.agent.ui.ds.SolTone
import com.galiais.agent.engine.extractPlanTitle
import com.galiais.agent.engine.parseRecommendedLabel
import com.galiais.agent.engine.pretty
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.delay

/**
 * 审批与高风险操作卡片容器：完整响应 6 种 `D.approvalStyle`，无外框香蕉变形。
 */
@Composable
fun ApprovalCardContainer(
    modifier: Modifier = Modifier,
    badgeText: String = "需要确认",
    icon: ImageVector = GaliaisIcons.ShieldCheck,
    headerTrailing: @Composable (() -> Unit)? = null,
    compactMode: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val g = G
    val d = D
    val style = d.approvalStyle
    val shape = d.cardShape
    val pad = d.space(14.dp)
    val verticalPad = if (compactMode) d.space(8.dp) else pad

    val bg = if (style == "tonal_banner") g.warningTint else g.surface
    val borderColor = when (style) {
        "soft_halo" -> g.warning.copy(alpha = 0.55f)
        "badge_ring" -> g.warning.copy(alpha = 0.42f)
        "tonal_banner" -> g.warning.copy(alpha = 0.34f)
        "top_glow" -> g.warning.copy(alpha = 0.32f)
        "hazard_header" -> g.borderStrong
        else -> g.border
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = bg,
        border = BorderStroke(
            when (style) {
                "hazard_header", "soft_halo" -> 1.1.dp
                else -> 0.8.dp
            },
            borderColor,
        ),
        shadowElevation = 0.dp,
        tonalElevation = 0.dp,
    ) {
        val innerDrawMod = when (style) {
            "top_glow" -> Modifier.drawBehind {
                val inset = 16.dp.toPx().coerceAtMost(size.width * 0.18f)
                drawLine(
                    color = g.warning,
                    start = Offset(inset, 1.dp.toPx()),
                    end = Offset(size.width - inset, 1.dp.toPx()),
                    strokeWidth = 2.dp.toPx(),
                )
            }
            "accent_rail" -> Modifier.drawBehind {
                val railW = 3.dp.toPx()
                val insetX = 9.dp.toPx()
                val insetY = 12.dp.toPx()
                val railH = (size.height - insetY * 2f).coerceAtLeast(12.dp.toPx())
                drawRoundRect(
                    color = g.warning,
                    topLeft = Offset(insetX, insetY),
                    size = Size(railW, railH),
                    cornerRadius = CornerRadius(railW, railW),
                )
            }
            else -> Modifier
        }

        Column(Modifier.fillMaxWidth().then(innerDrawMod)) {
            if (style == "hazard_header") {
                Box(Modifier.fillMaxWidth().height(2.5.dp).background(g.warning))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(g.warningTint)
                        .padding(horizontal = 12.dp, vertical = if (compactMode) 4.dp else 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(GaliaisIcons.AlertTriangle, contentDescription = null, tint = g.warning, modifier = Modifier.size(13.5.dp))
                    Text(
                        "需确认执行",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = g.warning,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        badgeText,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = g.ink,
                        maxLines = 1,
                    )
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(0.75.dp)
                        .background(g.warning.copy(alpha = 0.25f)),
                )
            }
            val startPad = if (style == "accent_rail") pad + 9.dp else pad
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = startPad, end = pad, top = verticalPad, bottom = verticalPad),
                verticalArrangement = Arrangement.spacedBy(d.space(if (compactMode) 5.dp else 9.dp)),
            ) {
                if (style != "hazard_header") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(D.shape(7.dp))
                                .background(g.warningTint)
                                .border(1.dp, g.warning.copy(alpha = 0.30f), D.shape(7.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                icon,
                                contentDescription = null,
                                tint = g.warning,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                        Text(
                            badgeText,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = g.warning,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        headerTrailing?.invoke()
                    }
                } else if (headerTrailing != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Spacer(Modifier.weight(1f))
                        headerTrailing()
                    }
                }
                content()
            }
        }
    }
}

/**
 * 三个 Agent 共用的审批面板，位于输入框上方，内容过长时在剩余空间内滚动。
 * 多条审批并发时提供 `1 / N` 队列切换，确保任何时刻触手可及。
 */
@Composable
fun DockedApprovalPanel(
    requests: List<PendingRequest>,
    onDecision: (PendingRequest, Decision) -> Unit,
    onOpenArtifact: ((ChatArtifact) -> Unit)? = null,
    onConfigureDelegation: ((PendingRequest.Delegation) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (requests.isEmpty()) return
    val haptics = rememberSolbraidHaptics()
    var activeRequestId by remember { mutableStateOf<Any?>(null) }
    val safeIndex = requests.indexOfFirst { it.requestId == activeRequestId }.takeIf { it >= 0 } ?: 0
    val active = requests[safeIndex]
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = 480.dp)
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        val isCompactHeight = maxHeight < 270.dp
        val availableBodyHeight = (maxHeight - if (isCompactHeight) 140.dp else 172.dp).coerceIn(72.dp, 320.dp)
        key(active.conversation, active.requestId) {
            RequestCard(
                request = active,
                maxBodyHeight = availableBodyHeight,
                compactMode = isCompactHeight,
                queuePosition = if (requests.size > 1) "${safeIndex + 1}/${requests.size}" else null,
                onPrevQueue = if (requests.size > 1) ({
                    haptics.segmentTick()
                    val prev = (safeIndex - 1 + requests.size) % requests.size
                    activeRequestId = requests[prev].requestId
                }) else null,
                onNextQueue = if (requests.size > 1) ({
                    haptics.segmentTick()
                    val next = (safeIndex + 1) % requests.size
                    activeRequestId = requests[next].requestId
                }) else null,
                onOpenArtifact = onOpenArtifact,
                onConfigureDelegation = onConfigureDelegation,
                onDecision = { dec ->
                    if (dec is Decision.Deny) haptics.reject() else haptics.confirm()
                    onDecision(active, dec)
                },
            )
        }
    }
}

internal fun compactApprovalPath(directory: String): String {
    if (directory.isBlank()) return ""
    val path = directory.trim().trimEnd('/').ifEmpty { "/" }
    val segments = path.split('/').filter { it.isNotEmpty() }
    return if (segments.size <= 2) path else "…/${segments.takeLast(2).joinToString("/")}"
}

/** 审批与提问卡片：完整适配 Codex 6 级决策、Claude Code 建议规则/计划退出/多选提问、Elicitation Schema 表单与 ACP 外部 Agent。 */
@Composable
fun RequestCard(
    request: PendingRequest,
    queuePosition: String? = null,
    onPrevQueue: (() -> Unit)? = null,
    onNextQueue: (() -> Unit)? = null,
    onOpenArtifact: ((ChatArtifact) -> Unit)? = null,
    maxBodyHeight: Dp? = null,
    compactMode: Boolean = false,
    onConfigureDelegation: ((PendingRequest.Delegation) -> Unit)? = null,
    onDecision: (Decision) -> Unit,
) {
    var denying by remember(request.requestId) { mutableStateOf(false) }
    var reason by remember(request.requestId) { mutableStateOf("") }

    val badge = when (request) {
        is PendingRequest.UserInput -> if (request.isClaudeAskUserQuestion) "需要你选择" else "需要回答"
        is PendingRequest.ToolApproval -> if (request.isExitPlanMode) "方案确认" else "需要确认"
        is PendingRequest.PermissionGrant -> "权限申请"
        else -> "需要确认"
    }
    val headerIcon = when (request) {
        is PendingRequest.CommandApproval -> GaliaisIcons.Terminal
        is PendingRequest.FileApproval -> GaliaisIcons.FilePen
        is PendingRequest.ToolApproval -> when {
            request.isExitPlanMode -> GaliaisIcons.ListCheck
            request.changes.isNotEmpty() -> GaliaisIcons.FilePen
            else -> describeToolCall(request.toolName, request.input.toString()).icon()
        }
        is PendingRequest.PermissionGrant -> GaliaisIcons.ShieldCheck
        is PendingRequest.UserInput -> GaliaisIcons.Comments
        is PendingRequest.Delegation -> GaliaisIcons.Bot
        is PendingRequest.Elicitation -> GaliaisIcons.Plug
    }

    ApprovalCardContainer(
        badgeText = badge,
        icon = headerIcon,
        compactMode = compactMode,
        headerTrailing = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (queuePosition != null && onPrevQueue != null && onNextQueue != null) {
                    TagPill("‹", modifier = Modifier.semantics { contentDescription = "上一条待审批"; role = Role.Button },
                        fg = G.inkMuted, bg = G.surfaceSubtle, border = G.border, onClick = onPrevQueue)
                    TagPill(queuePosition, modifier = Modifier.semantics {
                        contentDescription = "第 ${queuePosition.substringBefore('/').trim()} 条，共 ${queuePosition.substringAfter('/').trim()} 条待审批"
                    }, fg = G.inkMuted, bg = G.surfaceSubtle, border = G.border)
                    TagPill("›", modifier = Modifier.semantics { contentDescription = "下一条待审批"; role = Role.Button },
                        fg = G.inkMuted, bg = G.surfaceSubtle, border = G.border, onClick = onNextQueue)
                }
                EngineLabel(request.engine)
            }
        },
    ) {
        Text(request.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink,
            maxLines = if (compactMode) 1 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis)
        val hasSchemaForm = request is PendingRequest.Elicitation && request.schemaFields.isNotEmpty()
        val bodyMaxHeight = maxBodyHeight ?: if (request is PendingRequest.UserInput || hasSchemaForm || (request is PendingRequest.ToolApproval && request.isExitPlanMode)) 360.dp else 260.dp
        Column(
            Modifier.fillMaxWidth().heightIn(max = bodyMaxHeight).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(if (compactMode) 4.dp else 8.dp),
        ) {
            when (request) {
                is PendingRequest.CommandApproval -> {
                    // CodeBlock already bounds long commands through LazyCodeContent.
                    CodeBlock(request.command, "sh")
                    request.cwd?.takeIf { it.isNotBlank() }?.let { directory ->
                        var pathExpanded by rememberSaveable(request.requestId.toString(), directory) { mutableStateOf(false) }
                        if (compactMode) {
                            Row(
                                modifier = Modifier.fillMaxWidth().clip(D.chipShape).background(G.surfaceSubtle)
                                    .clickable(role = Role.Button, onClickLabel = if (pathExpanded) "收起工作目录" else "展开完整工作目录") {
                                        pathExpanded = !pathExpanded
                                    }
                                    .semantics {
                                        contentDescription = "工作目录：$directory"
                                        stateDescription = if (pathExpanded) "已展开" else "已折叠"
                                    }
                                    .padding(horizontal = 9.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text("工作目录", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                                Text(compactApprovalPath(directory), fontFamily = Mono, fontSize = 11.sp, color = G.ink,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                AnimatedChevron(expanded = pathExpanded, tint = G.inkSubtle, size = 12.dp)
                            }
                        } else {
                            Text("工作目录", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                        }
                        if (!compactMode || pathExpanded) {
                            SelectionContainer { Text(directory, fontFamily = Mono, style = MaterialTheme.typography.bodySmall, color = G.ink) }
                        }
                    }
                    if (!request.networkHost.isNullOrBlank()) {
                        val endpoint = listOfNotNull(request.networkProtocol?.uppercase(), request.networkHost).joinToString(" · ")
                        SelectionContainer { Text("网络访问 · $endpoint", style = MaterialTheme.typography.bodySmall, color = G.ink) }
                    }
                    request.reason?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = G.inkMuted) }
                }
                is PendingRequest.FileApproval -> {
                    request.grantRoot?.takeIf { it.isNotBlank() }?.let {
                        Text("目录授权：$it", fontFamily = Mono, fontSize = 12.sp, color = G.inkMuted)
                    }
                    request.reason?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = G.inkMuted) }
                    if (request.changes.isEmpty()) Text("引擎未提供文件改动预览", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    InlineDiffList(request.changes, inlineCompact = false)
                }
                is PendingRequest.ToolApproval -> {
                    if (!request.mcpServerName.isNullOrBlank() || !request.matchedAskRule.isNullOrBlank()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            request.mcpServerName?.takeIf { it.isNotBlank() }?.let { srv ->
                                val src = request.mcpServerSource?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                                TagPill("MCP · $srv$src", fg = G.accent, bg = G.accentContainer)
                            }
                            request.matchedAskRule?.takeIf { it.isNotBlank() }?.let { rule ->
                                TagPill("命中规则：$rule", fg = G.warning, bg = G.warningTint)
                            }
                        }
                    }
                    request.description?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = G.ink) }
                    request.blockedPath?.takeIf { it.isNotBlank() }?.let {
                        Text("涉及路径：$it", fontFamily = Mono, fontSize = 12.sp, color = G.warning)
                    }
                    request.reason?.takeIf { it.isNotBlank() && it != request.description }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    }
                    if (request.isExitPlanMode) {
                        request.planFilePath?.takeIf { it.isNotBlank() }?.let { path ->
                            Text("方案文件：${path.replaceFirst("/home/agent", "~")}", fontFamily = Mono, fontSize = 11.sp, color = G.inkSubtle)
                        }
                        if (!request.planMarkdown.isNullOrBlank()) {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = D.shape(10.dp),
                                color = G.surfaceSubtle,
                                border = BorderStroke(D.borderWidth, G.border),
                            ) {
                                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Markdown(request.planMarkdown, compact = true, onOpenArtifact = onOpenArtifact)
                                    if (onOpenArtifact != null) {
                                        val planArt = remember(request.requestId, request.planMarkdown, request.planFilePath) {
                                            ChatArtifact(
                                                id = "exit-plan-${request.requestId}",
                                                identifier = request.planFilePath?.substringAfterLast('/')?.let { "plan-$it" } ?: "plan-${request.requestId}",
                                                title = extractPlanTitle(request.planMarkdown, request.planFilePath),
                                                kind = ArtifactKind.MARKDOWN,
                                                language = "markdown",
                                                content = request.planMarkdown,
                                            )
                                        }
                                        CompactActionButton(text = "全屏查看方案", tonal = true, onClick = { onOpenArtifact(planArt) })
                                    }
                                }
                            }
                        }
                        request.allowedPrompts.forEach { prompt ->
                            Text("预授权 · $prompt", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                        }
                    } else {
                        if (request.changes.isNotEmpty()) InlineDiffList(request.changes, inlineCompact = false)
                        else if (request.toolName == "Bash") CodeBlock(request.input.optString("command"), "bash")
                        else if (request.input.length() > 0) CodeBlock(request.input.pretty(), "json")
                    }
                }
                is PendingRequest.PermissionGrant -> {
                    request.reason?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = G.inkMuted) }
                    CodeBlock(request.permissions.toString(2), "json")
                }
                is PendingRequest.Elicitation -> {
                    if (request.schemaFields.isNotEmpty()) {
                        ElicitationSchemaForm(request, onDecision)
                        return@ApprovalCardContainer
                    }
                    val uriHandler = LocalUriHandler.current
                    Text(request.message.ifBlank { request.raw.pretty(1000) }, style = MaterialTheme.typography.bodyMedium, color = G.ink)
                    request.url?.takeIf { it.isNotBlank() }?.let { u ->
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(D.shape(10.dp))
                                .clickable { runCatching { uriHandler.openUri(u) } },
                            shape = D.shape(10.dp),
                            color = G.accentContainer.copy(alpha = if (G.dark) 0.28f else 0.55f),
                            border = BorderStroke(D.borderWidth, G.accent.copy(alpha = 0.45f)),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 11.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(GaliaisIcons.Globe, contentDescription = null, tint = G.accent, modifier = Modifier.size(16.dp))
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("点击在浏览器中打开外部链接", style = MaterialTheme.typography.labelMedium, color = G.accent, fontWeight = FontWeight.SemiBold)
                                    Text(u, fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                TagPill("打开", fg = G.onAccent, bg = G.accent)
                            }
                        }
                    }
                }
                is PendingRequest.Delegation -> {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        TagPill(request.target.label, fg = agentAccent(request.target), bg = agentTint(request.target))
                        if (request.inheritsParent) TagPill("继承父会话", fg = G.accent, bg = G.accentContainer)
                        request.providerId?.let { id ->
                            TagPill(if (id.isEmpty()) "官方服务商" else "服务商：$id", fg = G.inkMuted, bg = G.surfaceSubtle)
                        }
                        if (!request.resumeSessionId.isNullOrBlank()) {
                            TagPill("续跑子代理", fg = G.accent, bg = G.accentContainer)
                        }
                        request.model?.takeIf { it.isNotBlank() }?.let { model ->
                            TagPill(model, fg = G.inkMuted, bg = G.surfaceSubtle, border = G.border)
                        }
                        request.effort?.takeIf { it.isNotBlank() }?.let { effort ->
                            TagPill(effortLabel(effort), fg = G.inkMuted, bg = G.surfaceSubtle, border = G.border)
                        }
                    }
                    Text("工作目录：${request.cwd ?: "默认工作区"}", fontFamily = Mono, fontSize = 12.sp, color = G.inkMuted)
                    request.description?.takeIf { it.isNotBlank() }?.let { desc ->
                        Text(desc, style = MaterialTheme.typography.titleSmall, color = G.ink)
                    }
                    Markdown(request.task)
                    Text(
                        "由 ${request.target.label} 在独立子会话中执行（不限制总时长），结果回传给 ${request.engine.label}。" +
                            if (request.target.isClaudeFamily) "允许即信任该工作目录，项目配置和钩子可能执行命令。" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                }
                is PendingRequest.UserInput -> { QuestionForm(request, onDecision); return@ApprovalCardContainer }
            }
        }
        if (request is PendingRequest.UserInput || hasSchemaForm) return@ApprovalCardContainer

        if (denying) {
            GaliaisTextField(
                value = reason,
                onValueChange = { reason = it.take(500) },
                label = { Text("告诉 Agent 原因或改用其他做法（选填）") },
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryPillButton(
                    text = "拒绝并让其继续",
                    onClick = { onDecision(Decision.Deny(reason.ifBlank { "用户拒绝" }, interrupt = false)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryPillButton(
                        text = "拒绝并中断本轮",
                        onClick = { onDecision(Decision.Deny(reason.ifBlank { "用户中断" }, interrupt = true)) },
                        danger = true,
                        modifier = Modifier.weight(1f),
                    )
                    SecondaryPillButton(
                        text = "返回",
                        onClick = { denying = false },
                        modifier = Modifier.weight(0.65f),
                    )
                }
            }
        } else {
            DecisionButtonsRow(request = request, onDecision = onDecision, onOpenDeny = { denying = true }, onConfigureDelegation = onConfigureDelegation)
        }
    }
}

internal data class ApprovalScopeOption(val label: String, val detail: String, val decision: Decision)

internal fun approvalScopeOptions(request: PendingRequest): List<ApprovalScopeOption> = buildList {
    when (request) {
        is PendingRequest.CommandApproval -> {
            if (request.allowSessionGrant) {
                add(ApprovalScopeOption("本会话允许", "仅在当前会话内允许同类操作。", Decision.AllowForSession))
            }
            if (request.proposedExecPolicy.isNotEmpty()) {
                val prefix = JSONArray(request.proposedExecPolicy).toString()
                add(ApprovalScopeOption("保存命令规则", "以后允许匹配以下参数前缀的命令。\n$prefix",
                    Decision.AllowWithRule(execPolicy = request.proposedExecPolicy)))
            }
            if (request.allowNetworkAmendment && !request.networkHost.isNullOrBlank()) {
                add(ApprovalScopeOption("保存网络允许规则", "以后允许访问此主机。\n${request.networkHost}",
                    Decision.AllowWithRule(networkHost = request.networkHost, networkAction = "allow")))
            }
            if (!request.networkDenyHost.isNullOrBlank()) {
                add(ApprovalScopeOption("保存网络拒绝规则", "以后拦截访问此主机。\n${request.networkDenyHost}",
                    Decision.AllowWithRule(networkHost = request.networkDenyHost, networkAction = "deny")))
            }
        }
        is PendingRequest.FileApproval -> add(ApprovalScopeOption("本会话允许",
            listOfNotNull("仅在当前会话内允许同类文件操作。", request.grantRoot).joinToString("\n"), Decision.AllowForSession))
        is PendingRequest.PermissionGrant -> {
            add(ApprovalScopeOption("本会话允许",
                "以下权限持续到当前会话结束。\n${request.permissions.toString(2)}", Decision.AllowForSession))
            if (request.supportsStrictAutoReview) {
                add(ApprovalScopeOption("允许并严格自动审校",
                    "允许本轮权限并启用严格自动审校。", Decision.AllowStrictAutoReview))
            }
        }
        is PendingRequest.ToolApproval -> {
            if (!request.engine.isCodexFamily && !request.engine.isClaudeFamily && request.permissionOptions.isNotEmpty()) {
                request.permissionOptions.filter { it.kind == "allow_always" }.forEach { option ->
                    add(ApprovalScopeOption(option.name, "持续授权 · ${request.toolName}\n${option.name}",
                        Decision.Answers(mapOf("optionId" to listOf(option.id)))))
                }
            } else if (!request.suppressAlwaysAllowRule && !request.claudeSuggestionsJson.isNullOrBlank()) {
                val rules = JSONArray(request.claudeSuggestionsJson)
                if (rules.length() > 0) add(ApprovalScopeOption(
                    if (request.isExitPlanMode) "批准并自动编辑" else "应用权限规则",
                    "Claude Code 将应用以下权限变更。\n${rules.toString(2)}",
                    Decision.AllowWithRule(claudePermissionsJson = request.claudeSuggestionsJson),
                ))
            }
        }
        else -> Unit
    }
}

internal const val HIGH_RISK_APPROVAL_DWELL_MS = 500L

/** 对齐 Antigravity ParkedOpStore 500ms 防误点驻留：识别高风险命令/文件/提权审批，防止弹窗突现误触放行。 */
internal fun isHighRiskApprovalRequest(request: PendingRequest): Boolean = when (request) {
    is PendingRequest.CommandApproval -> true
    is PendingRequest.PermissionGrant -> true
    is PendingRequest.FileApproval -> true
    is PendingRequest.ToolApproval -> !request.isExitPlanMode && (
        request.defaultToNo ||
            request.toolName.equals("Bash", ignoreCase = true) ||
            request.toolName.equals("run_command", ignoreCase = true) ||
            request.toolName.contains("shell", ignoreCase = true) ||
            request.toolName.contains("delete", ignoreCase = true) ||
            request.toolName.startsWith("solbraid_pc_", ignoreCase = true) ||
            request.toolName.startsWith("solbraid_mobile_", ignoreCase = true) ||
            request.toolName.equals("solbraid_self_build", ignoreCase = true)
        )
    else -> false
}

@Composable
private fun DecisionButtonsRow(
    request: PendingRequest,
    onDecision: (Decision) -> Unit,
    onOpenDeny: () -> Unit,
    onConfigureDelegation: ((PendingRequest.Delegation) -> Unit)?,
) {
    val scopes = remember(request) { approvalScopeOptions(request) }
    var reviewing by remember(request) { mutableStateOf(false) }
    var selected by remember(request) { mutableIntStateOf(-1) }
    val needsDwell = remember(request.requestId) { isHighRiskApprovalRequest(request) }
    var dwellReady by remember(request.requestId) { mutableStateOf(!needsDwell) }
    LaunchedEffect(request.requestId, needsDwell) {
        if (needsDwell) {
            dwellReady = false
            delay(HIGH_RISK_APPROVAL_DWELL_MS)
            dwellReady = true
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        when (request) {
            is PendingRequest.CommandApproval, is PendingRequest.FileApproval -> {
                PrimaryPillButton(if (dwellReady) "允许本次" else "确认中…", enabled = dwellReady, onClick = { onDecision(Decision.Allow) })
                SecondaryPillButton("拒绝", onClick = onOpenDeny, danger = true)
            }
            is PendingRequest.PermissionGrant -> {
                PrimaryPillButton(if (dwellReady) "仅本轮允许" else "确认中…", enabled = dwellReady, onClick = { onDecision(Decision.Allow) })
                SecondaryPillButton("拒绝", onClick = onOpenDeny, danger = true)
            }
            is PendingRequest.ToolApproval -> {
                if (!request.engine.isCodexFamily && !request.engine.isClaudeFamily && request.permissionOptions.isNotEmpty()) {
                    request.permissionOptions.filter { it.kind == "allow_once" }.forEachIndexed { idx, option ->
                        val select = { onDecision(Decision.Answers(mapOf("optionId" to listOf(option.id)))) }
                        val lbl = if (dwellReady) option.name else "确认中…"
                        if (idx == 0) PrimaryPillButton(lbl, enabled = dwellReady, onClick = select)
                        else SecondaryPillButton(lbl, enabled = dwellReady, onClick = select)
                    }
                    SecondaryPillButton("拒绝", onClick = onOpenDeny, danger = true)
                } else {
                    val allowLabel = if (request.isExitPlanMode) "批准方案" else if (dwellReady) "允许本次" else "确认中…"
                    if (request.defaultToNo) {
                        SecondaryPillButton(allowLabel, enabled = dwellReady, onClick = { onDecision(Decision.Allow) })
                    } else {
                        PrimaryPillButton(allowLabel, enabled = dwellReady, onClick = { onDecision(Decision.Allow) })
                    }
                    SecondaryPillButton(if (request.isExitPlanMode) "继续修改" else "拒绝", onClick = onOpenDeny, danger = true)
                }
            }
            is PendingRequest.Elicitation -> {
                val uriHandler = LocalUriHandler.current
                val extUrl = request.url?.takeIf { it.isNotBlank() }
                if (extUrl != null) {
                    PrimaryPillButton("打开链接", onClick = { runCatching { uriHandler.openUri(extUrl) } })
                    SecondaryPillButton("我已完成", onClick = { onDecision(Decision.Allow) })
                } else {
                    PrimaryPillButton("接受", onClick = { onDecision(Decision.Allow) })
                }
                SecondaryPillButton("拒绝", onClick = onOpenDeny, danger = true)
            }
            is PendingRequest.Delegation -> {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = "允许委派",
                        solid = true,
                        onClick = { onDecision(Decision.Allow) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    SolActionStrip(spacing = 7.dp) {
                        SolButton(
                            text = "本会话允许",
                            onClick = { onDecision(Decision.AllowForSession) },
                            variant = SolButtonVariant.Tonal,
                            tone = SolTone.Neutral,
                            size = SolSize.Sm,
                        )
                        if (onConfigureDelegation != null) {
                            SolButton(
                                text = "调整模型",
                                onClick = { onConfigureDelegation(request) },
                                variant = SolButtonVariant.Tonal,
                                tone = SolTone.Accent,
                                size = SolSize.Sm,
                            )
                        }
                        SolButton(
                            text = "拒绝",
                            onClick = onOpenDeny,
                            variant = SolButtonVariant.Tonal,
                            tone = SolTone.Danger,
                            size = SolSize.Sm,
                        )
                    }
                }
            }
            is PendingRequest.UserInput -> Unit
        }
        if (scopes.isNotEmpty()) SecondaryPillButton("更多授权", onClick = {
            selected = if (scopes.size == 1) 0 else -1
            reviewing = true
        })
    }
    if (reviewing) {
        val choice = scopes.getOrNull(selected)
        GaliaisAlertDialog(title = "授权范围", confirmText = "确认授权", confirmEnabled = choice != null,
            onDismissRequest = { reviewing = false }, onConfirm = {
                if (choice != null) {
                    reviewing = false
                    onDecision(choice.decision)
                }
            }) {
            scopes.forEachIndexed { index, option ->
                Row(Modifier.fillMaxWidth().selectable(selected == index, role = Role.RadioButton, onClick = { selected = index })
                    .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GaliaisRadio(selected = selected == index)
                    Text(option.label, style = MaterialTheme.typography.bodyMedium, color = G.ink)
                }
                if (selected == index) SelectionContainer {
                    Text(option.detail, style = MaterialTheme.typography.bodySmall, color = G.ink)
                }
            }
        }
    }
}

private val questionSelectionsSaver = Saver<SnapshotStateMap<String, List<String>>, String>(
    save = { values -> JSONObject().apply { values.forEach { (key, value) -> put(key, JSONArray(value)) } }.toString() },
    restore = { raw -> mutableStateMapOf<String, List<String>>().apply {
        val obj = JSONObject(raw)
        obj.keys().forEach { key -> val values = obj.getJSONArray(key); put(key, (0 until values.length()).map { values.getString(it) }) }
    } },
)
private val questionTextSaver = Saver<SnapshotStateMap<String, String>, String>(
    save = { JSONObject(it.toMap()).toString() },
    restore = { raw -> mutableStateMapOf<String, String>().apply { val obj = JSONObject(raw); obj.keys().forEach { put(it, obj.getString(it)) } } },
)

@Composable
internal fun QuestionForm(request: PendingRequest.UserInput, onDecision: (Decision) -> Unit, enabled: Boolean = true) {
    val selectedMulti = rememberSaveable(request.requestId.toString(), request.questions, saver = questionSelectionsSaver) { mutableStateMapOf<String, List<String>>() }
    val customText = rememberSaveable(request.requestId.toString(), request.questions, saver = questionTextSaver) { mutableStateMapOf<String, String>() }
    var activeStep by rememberSaveable(request.requestId.toString(), request.questions) { mutableIntStateOf(0) }
    val multiStep = request.questions.size > 1
    val safeStep = activeStep.coerceIn(0, (request.questions.size - 1).coerceAtLeast(0))

    fun resolvedAnswers(): Map<String, List<String>> = buildMap {
        request.questions.forEach { q ->
            val vals = buildList {
                addAll(selectedMulti[q.id].orEmpty())
                customText[q.id]?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            }.distinct()
            if (vals.isNotEmpty()) put(q.id, vals)
        }
    }

    val current = resolvedAnswers()

    if (multiStep) {
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            request.questions.forEachIndexed { idx, q ->
                val answered = !current[q.id].isNullOrEmpty()
                val active = idx == safeStep
                val title = q.header.takeIf { it.isNotBlank() }?.take(12) ?: "问题 ${idx + 1}"
                TagPill(
                    text = if (answered) "✓ $title" else "${idx + 1}. $title",
                    fg = when {
                        active -> G.onAccent
                        answered -> G.success
                        else -> G.inkMuted
                    },
                    bg = when {
                        active -> G.accent
                        answered -> G.successTint
                        else -> G.surfaceSubtle
                    },
                    border = if (active) null else G.border,
                    onClick = { activeStep = idx },
                )
            }
        }
    }

    val displayed = if (multiStep) listOf(request.questions[safeStep]) else request.questions
    displayed.forEach { question ->
        val picked = selectedMulti[question.id].orEmpty()
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (question.header.isNotBlank()) {
                    TagPill(question.header, fg = G.accent, bg = G.accentContainer)
                }
                if (question.multiSelect) {
                    val countLabel = if (picked.isNotEmpty()) "可多选 · 已选 ${picked.size} 项" else "可多选"
                    TagPill(
                        countLabel,
                        fg = if (picked.isNotEmpty()) G.accent else G.inkMuted,
                        bg = if (picked.isNotEmpty()) G.accentContainer else G.surfaceSubtle,
                        border = if (picked.isNotEmpty()) null else G.border,
                    )
                }
            }
            Text(question.text, style = MaterialTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
            if (question.options.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    question.options.forEachIndexed { idx, option ->
                        val isPicked = option in picked
                        val desc = question.optionDescriptions.getOrNull(idx)?.takeIf { it.isNotBlank() }
                        val preview = question.optionPreviews.getOrNull(idx)?.takeIf { it.isNotBlank() }
                        val (displayLabel, isRecommended) = parseRecommendedLabel(option)
                        val rowShape = D.shape(10.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(rowShape)
                                .background(if (isPicked) G.accentContainer.copy(alpha = 0.55f) else G.surfaceSubtle)
                                .border(1.dp, if (isPicked) G.accent else G.border, rowShape)
                                .semantics { selected = isPicked }
                                .clickable(enabled = enabled, role = if (question.multiSelect) Role.Checkbox else Role.RadioButton) {
                                    selectedMulti[question.id] = if (question.multiSelect) {
                                        if (isPicked) picked - option else picked + option
                                    } else {
                                        listOf(option)
                                    }
                                    if (!question.multiSelect) customText[question.id] = ""
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(Modifier.padding(top = 2.dp)) {
                                if (question.multiSelect) GaliaisCheckbox(isPicked) else GaliaisRadio(isPicked)
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        displayLabel,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (isPicked) G.accent else G.ink,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (isRecommended) {
                                        TagPill("推荐", fg = G.accent, bg = G.accentContainer)
                                    }
                                }
                                if (desc != null) Text(desc, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                                if (preview != null) {
                                    Surface(
                                        shape = D.shape(7.dp),
                                        color = G.codeBg,
                                        border = BorderStroke(0.5.dp, G.codeBorder),
                                        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                                    ) {
                                        Text(
                                            preview.take(400),
                                            fontFamily = Mono,
                                            fontSize = 11.sp,
                                            color = G.codeInk,
                                            modifier = Modifier.padding(7.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (question.options.isEmpty() || question.allowOther) {
                GaliaisTextField(
                    value = customText[question.id] ?: "",
                    enabled = enabled,
                    onValueChange = { v ->
                        customText[question.id] = v
                        if (!question.multiSelect && v.isNotBlank()) selectedMulti[question.id] = emptyList()
                    },
                    label = { Text(if (question.options.isEmpty()) "输入回答" else "自定义输入（选填）") },
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                    visualTransformation = if (question.secret) PasswordVisualTransformation() else VisualTransformation.None,
                )
            }
        }
    }

    val allAnswered = request.questions.all { !current[it.id].isNullOrEmpty() }
    val answeredMap = current.filterValues { it.isNotEmpty() }
    val skippedIds = request.questions.map { it.id }.filter { current[it].isNullOrEmpty() }.toSet()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (multiStep && safeStep > 0) {
            SecondaryPillButton("上一题", enabled = enabled, onClick = { activeStep = safeStep - 1 })
        }
        if (multiStep && safeStep < request.questions.lastIndex) {
            val curAnswered = !current[request.questions[safeStep].id].isNullOrEmpty()
            if (allAnswered) {
                PrimaryPillButton("提交全部（${request.questions.size}）", enabled = enabled, onClick = { onDecision(Decision.Answers(current)) })
                SecondaryPillButton("下一题", enabled = enabled, onClick = { activeStep = safeStep + 1 })
            } else {
                PrimaryPillButton("下一题", enabled = enabled && (curAnswered || request.allowPartialSkip), onClick = { activeStep = safeStep + 1 })
            }
        } else {
            PrimaryPillButton(
                text = if (!enabled) "正在提交…" else if (multiStep) "提交全部（${request.questions.size}）" else "提交",
                enabled = enabled && allAnswered,
                onClick = { onDecision(Decision.Answers(current)) },
            )
        }
        if (request.allowPartialSkip && !allAnswered && answeredMap.isNotEmpty()) {
            SecondaryPillButton(
                text = "提交已答（${answeredMap.size}/${request.questions.size}）",
                enabled = enabled,
                onClick = { onDecision(Decision.SkipQuestions(values = answeredMap, skippedQuestions = skippedIds)) },
            )
        }
        SecondaryPillButton("跳过", enabled = enabled, onClick = {
            when {
                request.allowPartialSkip -> onDecision(Decision.SkipQuestions(values = emptyMap(), skippedQuestions = request.questions.map { it.id }.toSet()))
                request.isClaudeAskUserQuestion -> onDecision(Decision.Deny("用户跳过选择", interrupt = false))
                else -> onDecision(Decision.Answers(emptyMap()))
            }
        })
    }
}

/** 原生 MCP / Claude / Codex / ACP Elicitation JSON Schema 动态表单（复用通用 JsonSchemaForm）。 */
@Composable
private fun ElicitationSchemaForm(request: PendingRequest.Elicitation, onDecision: (Decision) -> Unit) {
    if (request.message.isNotBlank()) {
        Text(request.message, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
    }
    JsonSchemaForm(
        formKey = request.requestId,
        fields = request.schemaFields,
        initialValues = null,
        submitLabel = "提交",
        cancelLabel = "拒绝",
        cancelDanger = true,
        allowEnumWriteIn = true,
        onSubmit = { obj -> onDecision(Decision.FormSubmit(obj)) },
        onCancel = { onDecision(Decision.Deny("用户拒绝提供输入", interrupt = false)) },
    )
}

/** 通用声明式 JSON Schema 原生表单引擎：同时驱动 Elicitation 交互提问与 Host 插件设置界面。 */
@Composable
fun JsonSchemaForm(
    formKey: Any,
    fields: List<ElicitationField>,
    initialValues: JSONObject? = null,
    submitLabel: String = "保存",
    cancelLabel: String = "取消",
    cancelDanger: Boolean = false,
    allowEnumWriteIn: Boolean = false,
    onSubmit: (JSONObject) -> Unit,
    onCancel: () -> Unit,
) {
    val textValues = remember(formKey) {
        mutableStateMapOf<String, String>().apply {
            fields.forEach { f ->
                if (f.type != "boolean" && f.type != "multi_enum") {
                    val init = if (f.type == "string_array") {
                        val arr = initialValues?.optJSONArray(f.name)
                        if (arr != null) {
                            buildList { for (i in 0 until arr.length()) add(arr.optString(i)) }.filter { it.isNotBlank() }.joinToString("\n")
                        } else if (f.defaultMultiValues.isNotEmpty()) {
                            f.defaultMultiValues.joinToString("\n")
                        } else {
                            f.defaultValue
                        }
                    } else {
                        initialValues?.opt(f.name)?.takeUnless { it == JSONObject.NULL }?.toString()
                            ?: f.defaultValue
                    }
                    if (!init.isNullOrBlank()) put(f.name, init)
                }
            }
        }
    }
    val boolValues = remember(formKey) {
        mutableStateMapOf<String, Boolean>().apply {
            fields.forEach { f ->
                if (f.type == "boolean") {
                    val hasInit = initialValues?.has(f.name) == true && !initialValues.isNull(f.name)
                    put(f.name, if (hasInit) initialValues.optBoolean(f.name) else f.defaultValue.equals("true", ignoreCase = true))
                }
            }
        }
    }
    val multiValues = remember(formKey) {
        mutableStateMapOf<String, List<String>>().apply {
            fields.forEach { f ->
                if (f.type == "multi_enum") {
                    val arr = initialValues?.optJSONArray(f.name)
                    val list = if (arr != null) {
                        buildList { for (i in 0 until arr.length()) add(arr.optString(i)) }.filter { it.isNotEmpty() }
                    } else f.defaultMultiValues
                    if (list.isNotEmpty()) put(f.name, list)
                }
            }
        }
    }
    val customEnumInputs = remember(formKey) { mutableStateMapOf<String, String>() }
    val customEnumActive = remember(formKey) { mutableStateMapOf<String, Boolean>() }

    fields.forEach { field ->
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            when (field.type) {
                "boolean" -> {
                    val checked = boolValues[field.name] == true
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(D.shape(10.dp))
                            .background(G.surfaceSubtle)
                            .border(0.75.dp, G.border, D.shape(10.dp))
                            .clickable { boolValues[field.name] = !checked }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(field.title, style = MaterialTheme.typography.labelLarge, color = G.ink)
                            if (field.description.isNotBlank()) {
                                Text(field.description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                            }
                        }
                        GaliaisSwitch(checked = checked, onCheckedChange = { boolValues[field.name] = it })
                    }
                }
                "multi_enum" -> {
                    val pickedList = multiValues[field.name].orEmpty()
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            field.title + if (field.required) " *" else "",
                            style = MaterialTheme.typography.labelMedium,
                            color = G.ink,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        TagPill(
                            text = if (pickedList.isNotEmpty()) "可多选 · 已选 ${pickedList.size} 项" else "可多选",
                            fg = if (pickedList.isNotEmpty()) G.accent else G.inkMuted,
                            bg = if (pickedList.isNotEmpty()) G.accentContainer else G.surfaceSubtle,
                            border = if (pickedList.isNotEmpty()) null else G.border,
                        )
                    }
                    if (field.description.isNotBlank()) {
                        Text(field.description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        field.enumValues.forEachIndexed { idx, value ->
                            val rawLabel = field.enumNames.getOrNull(idx)?.takeIf { it.isNotBlank() } ?: value
                            val (displayLabel, isRecommended) = parseRecommendedLabel(rawLabel)
                            val optDesc = field.enumDescriptions.getOrNull(idx)?.takeIf { it.isNotBlank() }
                            val picked = value in pickedList
                            val rowShape = D.shape(10.dp)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(rowShape)
                                    .background(if (picked) G.accentContainer.copy(alpha = 0.55f) else G.surfaceSubtle)
                                    .border(1.dp, if (picked) G.accent else G.border, rowShape)
                                    .clickable {
                                        multiValues[field.name] = if (picked) pickedList - value else pickedList + value
                                    }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(Modifier.padding(top = 2.dp)) { GaliaisCheckbox(picked) }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(
                                            displayLabel,
                                            style = MaterialTheme.typography.labelLarge,
                                            color = if (picked) G.accent else G.ink,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        if (isRecommended) {
                                            TagPill("推荐", fg = G.accent, bg = G.accentContainer)
                                        }
                                    }
                                    if (optDesc != null) {
                                        Text(optDesc, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                                    }
                                }
                            }
                        }
                        if (allowEnumWriteIn) {
                            val otherActive = customEnumActive[field.name] == true
                            val otherText = customEnumInputs[field.name].orEmpty()
                            val rowShape = D.shape(10.dp)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(rowShape)
                                    .background(if (otherActive) G.accentContainer.copy(alpha = 0.55f) else G.surfaceSubtle)
                                    .border(1.dp, if (otherActive) G.accent else G.border, rowShape)
                                    .clickable { customEnumActive[field.name] = !otherActive }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                GaliaisCheckbox(otherActive)
                                Text("其他自定义输入", style = MaterialTheme.typography.labelLarge, color = if (otherActive) G.accent else G.ink)
                            }
                            if (otherActive) {
                                GaliaisTextField(
                                    value = otherText,
                                    onValueChange = { customEnumInputs[field.name] = it },
                                    placeholder = { Text("输入自定义选项…") },
                                    shape = D.fieldShape,
                                    colors = galiaisTextFieldColors(),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
                "enum" -> {
                    Text(
                        field.title + if (field.required) " *" else "",
                        style = MaterialTheme.typography.labelMedium,
                        color = G.ink,
                        fontWeight = FontWeight.Medium,
                    )
                    if (field.description.isNotBlank()) {
                        Text(field.description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    }
                    val selected = textValues[field.name]
                    val useRadioRows = field.enumDescriptions.any { it.isNotBlank() } ||
                        field.enumNames.any { parseRecommendedLabel(it).second || it.length > 14 } ||
                        field.enumValues.any { parseRecommendedLabel(it).second || it.length > 14 }
                    if (useRadioRows) {
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            field.enumValues.forEachIndexed { idx, value ->
                                val rawLabel = field.enumNames.getOrNull(idx)?.takeIf { it.isNotBlank() } ?: value
                                val (displayLabel, isRecommended) = parseRecommendedLabel(rawLabel)
                                val optDesc = field.enumDescriptions.getOrNull(idx)?.takeIf { it.isNotBlank() }
                                val picked = selected == value && customEnumActive[field.name] != true
                                val rowShape = D.shape(10.dp)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(rowShape)
                                        .background(if (picked) G.accentContainer.copy(alpha = 0.55f) else G.surfaceSubtle)
                                        .border(1.dp, if (picked) G.accent else G.border, rowShape)
                                        .clickable {
                                            customEnumActive[field.name] = false
                                            textValues[field.name] = value
                                        }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Box(Modifier.padding(top = 2.dp)) { GaliaisRadio(picked) }
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(
                                                displayLabel,
                                                style = MaterialTheme.typography.labelLarge,
                                                color = if (picked) G.accent else G.ink,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            if (isRecommended) {
                                                TagPill("推荐", fg = G.accent, bg = G.accentContainer)
                                            }
                                        }
                                        if (optDesc != null) {
                                            Text(optDesc, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                                        }
                                    }
                                }
                            }
                        }
                        if (allowEnumWriteIn) {
                            val otherActive = customEnumActive[field.name] == true
                            val otherText = customEnumInputs[field.name].orEmpty()
                            val rowShape = D.shape(10.dp)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(rowShape)
                                    .background(if (otherActive) G.accentContainer.copy(alpha = 0.55f) else G.surfaceSubtle)
                                    .border(1.dp, if (otherActive) G.accent else G.border, rowShape)
                                    .clickable {
                                        customEnumActive[field.name] = true
                                        textValues[field.name] = otherText
                                    }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                GaliaisRadio(otherActive)
                                Text("其他自定义输入", style = MaterialTheme.typography.labelLarge, color = if (otherActive) G.accent else G.ink)
                            }
                            if (otherActive) {
                                GaliaisTextField(
                                    value = otherText,
                                    onValueChange = { v ->
                                        customEnumInputs[field.name] = v
                                        textValues[field.name] = v
                                    },
                                    placeholder = { Text("输入自定义回答…") },
                                    shape = D.fieldShape,
                                    colors = galiaisTextFieldColors(),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    } else {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            field.enumValues.forEachIndexed { idx, value ->
                                val rawLabel = field.enumNames.getOrNull(idx)?.takeIf { it.isNotBlank() } ?: value
                                val (displayLabel, _) = parseRecommendedLabel(rawLabel)
                                val picked = selected == value && customEnumActive[field.name] != true
                                SelectableChip(
                                    text = displayLabel,
                                    selected = picked,
                                    onClick = {
                                        customEnumActive[field.name] = false
                                        textValues[field.name] = value
                                    },
                                )
                            }
                            if (allowEnumWriteIn) {
                                val otherActive = customEnumActive[field.name] == true
                                SelectableChip(
                                    text = "其他",
                                    selected = otherActive,
                                    onClick = {
                                        customEnumActive[field.name] = true
                                        textValues[field.name] = customEnumInputs[field.name].orEmpty()
                                    },
                                )
                            }
                        }
                        if (allowEnumWriteIn && customEnumActive[field.name] == true) {
                            GaliaisTextField(
                                value = customEnumInputs[field.name].orEmpty(),
                                onValueChange = { v ->
                                    customEnumInputs[field.name] = v
                                    textValues[field.name] = v
                                },
                                placeholder = { Text("输入自定义回答…") },
                                shape = D.fieldShape,
                                colors = galiaisTextFieldColors(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
                "string_array" -> {
                    val rawStr = textValues[field.name] ?: field.defaultMultiValues.joinToString("\n")
                    var reorderMode by remember(formKey, field.name) {
                        mutableStateOf(field.format.equals("reorder", ignoreCase = true) || field.format.equals("list", ignoreCase = true))
                    }
                    var newItemDraft by remember(formKey, field.name) { mutableStateOf("") }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(field.title + if (field.required) " *" else "", style = MaterialTheme.typography.labelMedium, color = G.ink, modifier = Modifier.weight(1f))
                        CompactActionButton(if (reorderMode) "文本模式" else "排序模式", onClick = { reorderMode = !reorderMode })
                    }
                    if (reorderMode) {
                        val itemsList = rawStr.split('\n', ',', '，').map { it.trim() }.filter { it.isNotEmpty() }
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            itemsList.forEachIndexed { idx, entry ->
                                Row(
                                    Modifier.fillMaxWidth().clip(D.shape(8.dp)).background(G.surfaceSubtle).padding(horizontal = 9.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text("${idx + 1}.", fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted)
                                    Text(entry, style = MaterialTheme.typography.bodySmall, color = G.ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (idx > 0) {
                                        CompactActionButton("↑", onClick = {
                                            val m = itemsList.toMutableList()
                                            val tmp = m[idx - 1]; m[idx - 1] = m[idx]; m[idx] = tmp
                                            textValues[field.name] = m.joinToString("\n")
                                        })
                                    }
                                    if (idx < itemsList.lastIndex) {
                                        CompactActionButton("↓", onClick = {
                                            val m = itemsList.toMutableList()
                                            val tmp = m[idx + 1]; m[idx + 1] = m[idx]; m[idx] = tmp
                                            textValues[field.name] = m.joinToString("\n")
                                        })
                                    }
                                    CompactActionButton("×", onClick = {
                                        textValues[field.name] = itemsList.filterIndexed { i, _ -> i != idx }.joinToString("\n")
                                    })
                                }
                            }
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                GaliaisTextField(
                                    value = newItemDraft,
                                    onValueChange = { newItemDraft = it },
                                    placeholder = { Text("添加新项…") },
                                    singleLine = true,
                                    shape = D.fieldShape,
                                    colors = galiaisTextFieldColors(),
                                    modifier = Modifier.weight(1f),
                                )
                                SecondaryPillButton("添加", enabled = newItemDraft.isNotBlank(), onClick = {
                                    textValues[field.name] = (itemsList + newItemDraft.trim()).joinToString("\n")
                                    newItemDraft = ""
                                })
                            }
                        }
                    } else {
                        GaliaisTextField(
                            value = rawStr,
                            onValueChange = { textValues[field.name] = it },
                            label = { Text(field.title + if (field.required) " *（每行或逗号分隔）" else "（每行或逗号分隔）") },
                            supportingText = if (field.description.isNotBlank()) ({ Text(field.description) }) else null,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                else -> {
                    val isNumeric = field.type == "number" || field.type == "integer"
                    val fmt = field.format?.lowercase().orEmpty()
                    val isSlider = isNumeric && ((field.minimum != null && field.maximum != null) || fmt == "slider" || fmt == "range")
                    val isColor = fmt == "color"
                    val isDateLike = fmt in setOf("date", "date-time", "time")
                    val isPathLike = fmt in setOf("file", "file_path", "path", "directory", "dir_path")
                    val isSecret = fmt == "password" ||
                        field.name.contains("secret", ignoreCase = true) ||
                        field.name.contains("token", ignoreCase = true) ||
                        field.name.contains("password", ignoreCase = true)
                    if (isSlider) {
                        val minV = (field.minimum ?: 0.0).toFloat()
                        val maxV = (field.maximum ?: 100.0).toFloat().coerceAtLeast(minV + 0.01f)
                        val stepV = (field.step ?: if (field.type == "integer") 1.0 else 0.0).toFloat()
                        val curV = textValues[field.name]?.toFloatOrNull()?.coerceIn(minV, maxV) ?: ((minV + maxV) / 2f)
                        val stepsCount = if (stepV > 0f && (maxV - minV) / stepV <= 100f) (((maxV - minV) / stepV).toInt() - 1).coerceAtLeast(0) else 0
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(field.title + if (field.required) " *" else "", style = MaterialTheme.typography.labelMedium, color = G.ink, modifier = Modifier.weight(1f))
                            TagPill(
                                if (field.type == "integer") curV.toInt().toString() else formatChartCompactValue(curV.toDouble()),
                                fg = G.accent,
                                bg = G.accentContainer,
                            )
                        }
                        if (field.description.isNotBlank()) {
                            Text(field.description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                        }
                        GaliaisSlider(
                            value = curV,
                            onValueChange = { v ->
                                val snapped = if (stepV > 0f) (((v - minV) / stepV).toInt() * stepV + minV).coerceIn(minV, maxV) else v
                                textValues[field.name] = if (field.type == "integer") snapped.toInt().toString() else String.format(java.util.Locale.ROOT, "%.2f", snapped).trimEnd('0').trimEnd('.')
                            },
                            valueRange = minV..maxV,
                            steps = stepsCount,
                        )
                    } else {
                        if (isColor) {
                            val swatches = listOf("#2563EB", "#10B981", "#F59E0B", "#EF4444", "#8B5CF6", "#EC4899", "#06B6D4", "#111827")
                            val curHex = textValues[field.name].orEmpty()
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                swatches.forEach { hex ->
                                    val c = parseSduiHexColor(hex) ?: G.accent
                                    val sel = curHex.equals(hex, ignoreCase = true)
                                    Box(
                                        Modifier
                                            .size(26.dp)
                                            .clip(CircleShape)
                                            .background(c)
                                            .border(if (sel) 2.5.dp else 1.dp, if (sel) G.ink else G.border, CircleShape)
                                            .clickable { textValues[field.name] = hex },
                                    )
                                }
                            }
                        } else if (isDateLike) {
                            val now = System.currentTimeMillis()
                            val pattern = when (fmt) {
                                "time" -> "HH:mm"
                                "date-time" -> "yyyy-MM-dd'T'HH:mm"
                                else -> "yyyy-MM-dd"
                            }
                            val df = java.text.SimpleDateFormat(pattern, java.util.Locale.ROOT)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf("今天/现在" to 0L, "明天" to 86_400_000L, "7天后" to 7 * 86_400_000L).forEach { (lbl, delta) ->
                                    val formatted = df.format(java.util.Date(now + delta))
                                    SelectableChip(text = lbl, selected = textValues[field.name] == formatted, onClick = { textValues[field.name] = formatted })
                                }
                            }
                        } else if (isPathLike) {
                            val cwdHint = LocalImageDirectory.current
                            if (cwdHint.isNotBlank()) {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    SelectableChip(text = "填入工作目录", selected = textValues[field.name] == cwdHint, onClick = { textValues[field.name] = cwdHint })
                                }
                            }
                        }
                        GaliaisTextField(
                            value = textValues[field.name] ?: "",
                            onValueChange = { textValues[field.name] = it },
                            label = { Text(field.title + if (field.required) " *" else "") },
                            supportingText = if (field.description.isNotBlank()) ({ Text(field.description) }) else null,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = when {
                                    field.type == "integer" -> KeyboardType.Number
                                    field.type == "number" -> KeyboardType.Decimal
                                    fmt == "email" -> KeyboardType.Email
                                    fmt == "uri" -> KeyboardType.Uri
                                    isSecret -> KeyboardType.Password
                                    else -> KeyboardType.Text
                                },
                            ),
                            visualTransformation = if (isSecret) PasswordVisualTransformation() else VisualTransformation.None,
                            singleLine = isNumeric || isSecret,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }

    val valid = fields.all { field ->
        when (field.type) {
            "boolean" -> true
            "multi_enum" -> {
                val base = multiValues[field.name].orEmpty()
                val extra = if (allowEnumWriteIn && customEnumActive[field.name] == true) customEnumInputs[field.name]?.trim().orEmpty() else ""
                !field.required || base.isNotEmpty() || extra.isNotEmpty()
            }
            "string_array" -> !field.required || textValues[field.name].orEmpty().split('\n', ',', '，').any { it.isNotBlank() }
            "integer" -> {
                val raw = textValues[field.name]?.trim().orEmpty()
                if (raw.isEmpty()) !field.required else raw.toLongOrNull() != null
            }
            "number" -> {
                val raw = textValues[field.name]?.trim().orEmpty()
                if (raw.isEmpty()) !field.required else raw.toDoubleOrNull()?.isFinite() == true
            }
            else -> !field.required || !textValues[field.name].isNullOrBlank()
        }
    }

    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PrimaryPillButton(
            text = submitLabel,
            enabled = valid,
            onClick = {
                val obj = JSONObject()
                fields.forEach { field ->
                    when (field.type) {
                        "boolean" -> obj.put(field.name, boolValues[field.name] == true)
                        "multi_enum" -> {
                            val list = multiValues[field.name].orEmpty().toMutableList()
                            if (allowEnumWriteIn && customEnumActive[field.name] == true) {
                                customEnumInputs[field.name]?.trim()?.takeIf { it.isNotEmpty() && it !in list }?.let(list::add)
                            }
                            obj.put(field.name, JSONArray(list))
                        }
                        "string_array" -> {
                            val list = textValues[field.name].orEmpty().split('\n', ',', '，').map { it.trim() }.filter { it.isNotEmpty() }
                            if (list.isNotEmpty() || field.required) obj.put(field.name, JSONArray(list))
                        }
                        "integer" -> textValues[field.name]?.trim()?.toLongOrNull()?.let { obj.put(field.name, it) }
                        "number" -> textValues[field.name]?.trim()?.toDoubleOrNull()?.let { obj.put(field.name, it) }
                        else -> textValues[field.name]?.trim()?.takeIf { it.isNotEmpty() }?.let { obj.put(field.name, it) }
                    }
                }
                onSubmit(obj)
            },
        )
        SecondaryPillButton(cancelLabel, danger = cancelDanger, onClick = onCancel)
    }
}
