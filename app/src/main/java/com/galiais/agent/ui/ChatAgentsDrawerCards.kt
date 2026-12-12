package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.engine.*

@Composable
internal fun PendingDelegationDrawerCard(
    request: PendingRequest.Delegation,
    onConfigure: () -> Unit,
) {
    val accent = agentAccent(request.target)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = D.shape(12.dp),
        color = G.warningTint.copy(alpha = if (G.dark) 0.45f else 0.72f),
        border = BorderStroke(D.borderWidth, G.warning.copy(alpha = 0.45f)),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                AgentAppIcon(engine = request.target, size = 18.dp)
                Text(
                    request.description?.takeIf { it.isNotBlank() } ?: "待审批委派 · ${request.target.label}",
                    style = MaterialTheme.typography.titleSmall,
                    color = G.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TagPill("待审批", fg = G.warning, bg = G.surface)
            }
            Text(
                request.task.trim(),
                style = MaterialTheme.typography.bodySmall,
                color = G.inkMuted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryPillButton("配置并审批", onClick = onConfigure)
            }
        }
    }
}

@Composable
internal fun RunningDelegationDrawerCard(
    run: ActiveDelegationInfo,
    nowMs: Long,
    isCurrent: Boolean,
    parentTitle: String? = null,
    onOpenChild: (ConversationKey) -> Unit,
    onCancel: () -> Unit,
) {
    val accent = agentAccent(run.target)
    val tint = agentTint(run.target)
    val borderCol = when {
        run.awaitingApproval -> G.warning.copy(alpha = 0.6f)
        isCurrent -> accent.copy(alpha = 0.65f)
        else -> G.border
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = D.shape(12.dp),
        color = G.surface,
        border = BorderStroke(1.dp, borderCol),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                if (run.awaitingApproval) {
                    Icon(GaliaisIcons.AlertTriangle, contentDescription = null, tint = G.warning, modifier = Modifier.size(14.dp))
                } else {
                    PulsingDot(accent, size = 7.dp)
                }
                AgentAppIcon(engine = run.target, size = 18.dp)
                Text(
                    run.description?.takeIf { it.isNotBlank() } ?: run.task.take(64),
                    style = MaterialTheme.typography.titleSmall,
                    color = G.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    formatDelegationDuration((nowMs - run.startedAtMs).coerceAtLeast(0L)),
                    fontFamily = Mono,
                    fontSize = 11.sp,
                    color = G.inkMuted,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TagPill(run.target.label, fg = accent, bg = tint)
                if (isCurrent) TagPill("当前查看", fg = G.accent, bg = G.accentContainer)
                if (run.awaitingApproval) TagPill("待审批", fg = G.warning, bg = G.warningTint)
                run.model?.takeIf { it.isNotBlank() }?.let { TagPill(it, fg = G.inkMuted, bg = G.surfaceSubtle, border = G.border) }
                run.effort?.takeIf { it.isNotBlank() }?.let { TagPill(effortLabel(it), fg = G.inkMuted, bg = G.surfaceSubtle, border = G.border) }
            }
            if (!parentTitle.isNullOrBlank()) {
                Text("来自：$parentTitle", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            val statusLine = when {
                run.awaitingApproval -> "子代理正在等待审批确认"
                !run.liveActivity.isNullOrBlank() -> "↳ ${run.liveActivity}"
                else -> "↳ 正在执行任务…"
            }
            Text(
                statusLine,
                style = MaterialTheme.typography.bodySmall,
                color = if (run.awaitingApproval) G.warning else G.inkMuted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (run.toolCount > 0 || run.fileEditCount > 0) {
                Text(
                    "工具 ${run.toolCount} 次 · 文件 ${run.fileEditCount} 个",
                    fontFamily = Mono,
                    fontSize = 11.sp,
                    color = G.inkSubtle,
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val childKey = run.child
                if (!isCurrent) {
                    PrimaryPillButton(
                        text = when {
                            childKey == null -> "正在创建…"
                            run.awaitingApproval -> "处理审批 →"
                            else -> "实时查看 →"
                        },
                        enabled = childKey != null,
                        onClick = { childKey?.let(onOpenChild) },
                        modifier = Modifier.weight(1f),
                    )
                }
                SecondaryPillButton("取消", danger = true, onClick = onCancel)
            }
        }
    }
}

@Composable
internal fun NativeSubagentDrawerCard(
    entry: NativeSubagentEntry,
    canOpenClaudeInspector: Boolean,
    onInspectClaude: (com.galiais.agent.engine.SubagentInspectTarget?) -> Unit,
) {
    var expanded by remember(entry.id) { mutableStateOf(false) }
    val running = entry.status == ItemStatus.RUNNING
    val accent = when (entry.source) {
        NativeSubagentSource.CLAUDE -> G.claude
        NativeSubagentSource.CODEX -> G.codex
        NativeSubagentSource.ANTIGRAVITY -> G.accent
        NativeSubagentSource.OMP -> G.warning
        NativeSubagentSource.OPENCODE -> G.codex
        NativeSubagentSource.GENERIC -> G.inkMuted
    }
    val tint = when (entry.source) {
        NativeSubagentSource.CLAUDE -> G.claudeTint
        NativeSubagentSource.CODEX -> G.codexTint
        NativeSubagentSource.ANTIGRAVITY -> G.accentContainer
        NativeSubagentSource.OMP -> G.warningTint
        NativeSubagentSource.OPENCODE -> G.codexTint
        NativeSubagentSource.GENERIC -> G.surfaceSubtle
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = D.shape(12.dp),
        color = G.surface,
        border = BorderStroke(1.dp, if (running) accent.copy(alpha = 0.5f) else G.border),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(interactionSource = null, indication = null, role = Role.Button) { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                if (running) PulsingDot(accent, size = 7.dp) else StatusMark(entry.status)
                Text(
                    entry.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = G.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                AnimatedChevron(expanded = expanded, tint = G.inkSubtle, size = 13.dp)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                TagPill(entry.source.label, fg = accent, bg = tint)
                entry.role?.let { TagPill(it, fg = G.inkMuted, bg = G.surfaceSubtle, border = G.border) }
                if (running) TagPill("运行中", fg = G.warning, bg = G.warningTint)
            }
            if (entry.summary.isNotBlank()) {
                Text(
                    entry.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = G.inkMuted,
                    maxLines = if (expanded) 8 else 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            AnimatedExpandable(expanded = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    entry.result?.takeIf { it.isNotBlank() }?.let { res ->
                        Text(
                            res.trim().take(600),
                            fontFamily = Mono,
                            fontSize = 11.sp,
                            color = G.inkMuted,
                            maxLines = 8,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(D.shape(8.dp))
                                .background(G.surfaceSubtle)
                                .padding(8.dp),
                        )
                    }
                }
            }
            if (canOpenClaudeInspector) {
                SecondaryPillButton("查看子代理日志", onClick = { onInspectClaude(entry.inspectTarget) })
            }
        }
    }
}

@Composable
internal fun ChildSessionDrawerRow(
    child: ConversationState,
    isCurrent: Boolean,
    onOpen: () -> Unit,
) {
    val accent = agentAccent(child.summary.key.engine)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(D.shape(11.dp))
            .clickable(enabled = !isCurrent, role = Role.Button, onClick = onOpen),
        shape = D.shape(11.dp),
        color = G.surface,
        border = BorderStroke(if (isCurrent) 1.dp else 0.75.dp, if (isCurrent) accent.copy(alpha = 0.6f) else G.border),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 11.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (child.running) PulsingDot(accent, size = 7.dp)
            AgentAppIcon(engine = child.summary.key.engine, size = 18.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    child.summary.title.ifBlank { "子会话" },
                    style = MaterialTheme.typography.titleSmall,
                    color = G.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val meta = listOfNotNull(
                    child.summary.key.engine.label,
                    child.model,
                    when {
                        isCurrent -> "当前查看"
                        child.running -> child.focusText?.take(28) ?: "运行中"
                        else -> "已结束"
                    },
                ).joinToString(" · ")
                Text(meta, style = MaterialTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (!isCurrent) {
                Icon(GaliaisIcons.ChevronRight, contentDescription = null, tint = G.inkSubtle, modifier = Modifier.size(14.dp))
            }
        }
    }
}
