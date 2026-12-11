package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.engine.AppSettings
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.SettingsState
import com.galiais.agent.engine.WORKSPACE_UI_MODE_PILLS
import com.galiais.agent.engine.WORKSPACE_UI_MODE_SWITCHER

internal data class WorkspaceScopeOption(val id: String, val label: String, val subtitle: String = "")

internal fun buildWorkspaceScopeOptions(settings: SettingsState): List<WorkspaceScopeOption> = buildList {
    add(WorkspaceScopeOption("all", "全部", "展示默认基础层、全部克隆分身与 Linux 环境"))
    add(WorkspaceScopeOption("base", "默认", "仅展示受保护的默认三 Agent"))
    val groups = settings.agentProfiles.map { it.groupName.trim() }.filter { it.isNotEmpty() }.distinct()
    groups.forEach { grp ->
        val count = settings.agentProfiles.count { it.groupName.trim() == grp }
        add(WorkspaceScopeOption("group:$grp", grp, "包含 $count 个克隆分身"))
    }
    settings.agentProfiles.forEach { prof ->
        add(WorkspaceScopeOption("profile:${prof.id}", prof.name, "独立克隆分身"))
    }
    if (settings.linuxEnvs.size > 1) {
        settings.linuxEnvs.forEach { env ->
            add(WorkspaceScopeOption("linux:${env.id}", env.name, env.distroLabel))
        }
    }
}

internal fun filterSummariesByWorkspaceScope(
    summaries: List<ConversationSummary>,
    scopeId: String,
    settings: SettingsState,
    appSettings: AppSettings,
): List<ConversationSummary> {
    if (scopeId.isBlank() || scopeId == "all") return summaries
    return when {
        scopeId == "base" -> summaries.filter { !AgentCatalog.isClonedProfile(it.key.engine.id) }
        scopeId.startsWith("group:") -> {
            val grp = scopeId.removePrefix("group:")
            val memberIds = settings.agentProfiles.filter { it.groupName.trim() == grp }.mapTo(HashSet()) { it.id }
            summaries.filter { it.key.engine.id in memberIds }
        }
        scopeId.startsWith("profile:") -> {
            val pid = scopeId.removePrefix("profile:")
            summaries.filter { it.key.engine.id == pid }
        }
        scopeId.startsWith("linux:") -> {
            val envId = scopeId.removePrefix("linux:")
            summaries.filter { appSettings.conversationLinuxEnvId(it.key.route) == envId }
        }
        else -> summaries
    }
}

/**
 * 双套主界面多环境 / 克隆切换控件（用户可在设置自由切换，也可点击右侧图标瞬时切换样式）：
 * - 模式 1（pills，默认）：会话顶部水平筛选胶囊 + 一键专注锁定；
 * - 模式 2（switcher）：顶部全局环境上下文切换器（下拉单选，强视觉隔离非当前环境的会话）。
 */
@Composable
internal fun WorkspaceScopeSelectorBar(
    settings: SettingsState,
    appSettings: AppSettings,
    modifier: Modifier = Modifier,
) {
    val hasMultiContext = settings.agentProfiles.isNotEmpty() || settings.linuxEnvs.size > 1
    if (!hasMultiContext) return

    val options = remember(settings.agentProfiles, settings.linuxEnvs) { buildWorkspaceScopeOptions(settings) }
    val activeScope = settings.activeWorkspaceScope.takeIf { id -> options.any { it.id == id } } ?: "all"
    val activeOpt = options.firstOrNull { it.id == activeScope } ?: options.first()

    if (settings.workspaceUiMode == WORKSPACE_UI_MODE_SWITCHER) {
        var menuOpen by remember { mutableStateOf(false) }
        Row(
            modifier = modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.weight(1f)) {
                Surface(
                    onClick = { menuOpen = true },
                    shape = D.shape(10.dp),
                    color = if (activeScope != "all") G.accentContainer.copy(alpha = 0.45f) else G.surfaceSubtle,
                    border = BorderStroke(D.borderWidth, if (activeScope != "all") G.accent else G.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(GaliaisIcons.Layers, contentDescription = null, tint = G.accent, modifier = Modifier.size(16.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                "当前环境：${activeOpt.label}",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = G.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (activeOpt.subtitle.isNotBlank()) {
                                Text(activeOpt.subtitle, style = MaterialTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        Icon(GaliaisIcons.ChevronDown, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(16.dp))
                    }
                }
                GaliaisDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }, matchAnchorWidth = true) {
                    Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        options.forEach { opt ->
                            GaliaisMenuRow(
                                title = opt.label,
                                subtitle = opt.subtitle.takeIf { it.isNotBlank() },
                                selected = opt.id == activeScope,
                                icon = GaliaisIcons.Layers,
                                onClick = {
                                    menuOpen = false
                                    appSettings.setActiveWorkspaceScope(opt.id)
                                },
                            )
                        }
                    }
                }
            }
            IconButton(
                onClick = { appSettings.setWorkspaceUiMode(WORKSPACE_UI_MODE_PILLS) },
                modifier = Modifier.size(34.dp),
            ) {
                Icon(GaliaisIcons.Filter, contentDescription = "切到筛选胶囊模式", tint = G.inkMuted, modifier = Modifier.size(17.dp))
            }
        }
    } else {
        Row(
            modifier = modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LazyRow(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(start = 14.dp, end = 6.dp, top = 2.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(options, key = { it.id }) { opt ->
                    SelectableChip(
                        text = opt.label,
                        selected = activeScope == opt.id,
                        onClick = { appSettings.setActiveWorkspaceScope(opt.id) },
                    )
                }
            }
            IconButton(
                onClick = { appSettings.setWorkspaceUiMode(WORKSPACE_UI_MODE_SWITCHER) },
                modifier = Modifier.padding(end = 6.dp).size(32.dp),
            ) {
                Icon(GaliaisIcons.Layers, contentDescription = "切到顶部全局环境切换器模式", tint = G.inkMuted, modifier = Modifier.size(16.dp))
            }
        }
    }
}
