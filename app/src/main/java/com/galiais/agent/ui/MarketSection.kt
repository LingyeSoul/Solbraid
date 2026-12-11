package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import com.galiais.agent.engine.AgentPluginEntry
import com.galiais.agent.engine.MarketMcpListing
import com.galiais.agent.engine.MarketPluginListing
import com.galiais.agent.engine.MarketSkillListing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun marketAgentLabel(agent: String): String = when (agent) {
    "pi" -> "Pi"
    "omp" -> "OMP"
    else -> "Claude Code"
}

private sealed interface MarketInstallTarget {
    data class Skill(val listing: MarketSkillListing) : MarketInstallTarget
    data class Mcp(val listing: MarketMcpListing) : MarketInstallTarget
}

/**
 * Online marketplace for portable skills, MCP servers and native agent
 * plugins. Search is delegated to the runtime so Android never guesses an
 * agent's on-disk layout, and installation reuses the same managed registry
 * the rest of the resource library projects to every agent.
 */
@Composable
fun MarketSection(
    app: GaliaisApplication,
    runtimeReady: Boolean,
    projects: List<String>,
    defaultCwd: String,
    onBusy: (String?) -> Unit,
) {
    val registry by app.extensions.registry.collectAsState()
    val scope = rememberCoroutineScope()
    var kind by rememberSaveable { mutableStateOf("skill") } // "skill" | "mcp" | "agent"
    var agent by rememberSaveable { mutableStateOf("pi") } // "pi" | "omp" | "claude"
    var query by rememberSaveable { mutableStateOf("") }
    var refreshTick by remember { mutableStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var warning by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var skills by remember { mutableStateOf<List<MarketSkillListing>>(emptyList()) }
    var mcps by remember { mutableStateOf<List<MarketMcpListing>>(emptyList()) }
    var plugins by remember { mutableStateOf<List<MarketPluginListing>>(emptyList()) }
    var installedPlugins by remember { mutableStateOf<List<AgentPluginEntry>>(emptyList()) }
    var installedAgent by remember { mutableStateOf("") }
    var pendingInstall by remember { mutableStateOf<MarketInstallTarget?>(null) }
    var pendingUninstall by remember { mutableStateOf<Pair<String, AgentPluginEntry>?>(null) }
    var visibleCount by remember { mutableStateOf(40) }
    var mcpCursor by remember { mutableStateOf("") }
    var pluginCursor by remember { mutableStateOf("") }
    var loadingMore by remember { mutableStateOf(false) }

    fun reload() {
        refreshTick++
    }

    fun loadMoreMcp() {
        val cursor = mcpCursor
        val requestedQuery = query
        if (cursor.isBlank() || loadingMore) return
        scope.launch {
            loadingMore = true
            try {
                val result = app.extensions.searchMarketMcp(requestedQuery, 100, cursor)
                if (query != requestedQuery) return@launch
                val known = mcps.map { it.id }.toSet()
                mcps = mcps + result.items.filterNot { it.id in known }
                mcpCursor = result.nextCursor
                visibleCount += 40
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                error = e.message ?: "加载更多 MCP 失败"
            } finally {
                loadingMore = false
            }
        }
    }

    fun loadMorePlugins() {
        val cursor = pluginCursor
        val requestedQuery = query
        val requestedAgent = agent
        if (cursor.isBlank() || loadingMore) return
        scope.launch {
            loadingMore = true
            try {
                val result = app.extensions.searchMarketPlugins(requestedAgent, requestedQuery, 250, cursor)
                if (query != requestedQuery || agent != requestedAgent) return@launch
                val known = plugins.map { it.id }.toSet()
                plugins = plugins + result.items.filterNot { it.id in known }
                pluginCursor = result.nextCursor
                visibleCount += 40
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                error = e.message ?: "加载更多插件失败"
            } finally {
                loadingMore = false
            }
        }
    }

    fun installSkill(listing: MarketSkillListing, targets: List<String>, scopeValue: String) {
        scope.launch {
            busy = true
            onBusy("正在安装市场技能：${listing.name}…")
            try {
                app.extensions.installMarketSkill(listing, targets, scopeValue)
                app.conversations.notify("已安装技能：${listing.name}")
                reload()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                app.conversations.notify("安装技能失败：${e.message ?: "请稍后重试"}")
            } finally {
                busy = false
                onBusy(null)
            }
        }
    }

    fun installMcp(listing: MarketMcpListing, targets: List<String>, scopeValue: String) {
        busy = true
        try {
            app.extensions.installMarketMcp(listing, targets, scopeValue)
            app.conversations.notify(
                if (listing.requiredEnvKeys.isEmpty()) "已安装 MCP：${listing.name}"
                else "已安装 MCP：${listing.name}，请在 MCP 编辑器中填写 ${listing.requiredEnvKeys.joinToString("、")}",
            )
            reload()
        } catch (e: Exception) {
            app.conversations.notify("安装 MCP 失败：${e.message ?: "请稍后重试"}")
        } finally {
            busy = false
        }
    }

    fun installPlugin(listing: MarketPluginListing) {
        scope.launch {
            busy = true
            onBusy("正在安装 ${marketAgentLabel(listing.agent)} 插件：${listing.name}…")
            try {
                installedPlugins = app.extensions.installAgentPlugin(listing)
                installedAgent = listing.agent
                app.conversations.notify("已安装插件：${listing.name}")
                reload()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                app.conversations.notify("安装插件失败：${e.message ?: "请稍后重试"}")
            } finally {
                busy = false
                onBusy(null)
            }
        }
    }

    fun uninstallPlugin(targetAgent: String, entry: AgentPluginEntry) {
        scope.launch {
            busy = true
            onBusy("正在卸载插件：${entry.name}…")
            try {
                installedPlugins = app.extensions.uninstallAgentPlugin(targetAgent, entry.id)
                installedAgent = targetAgent
                app.conversations.notify("已卸载插件：${entry.name}")
                reload()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                app.conversations.notify("卸载插件失败：${e.message ?: "请稍后重试"}")
            } finally {
                busy = false
                onBusy(null)
            }
        }
    }

    LaunchedEffect(runtimeReady, kind, agent, query, refreshTick) {
        if (!runtimeReady) return@LaunchedEffect
        delay(350)
        loading = true
        error = ""
        warning = ""
        visibleCount = 40
        mcpCursor = ""
        pluginCursor = ""
        if (kind == "skill") mcps = emptyList()
        if (kind == "mcp") skills = emptyList()
        if (kind == "agent") {
            skills = emptyList()
            mcps = emptyList()
        }
        try {
            when (kind) {
                "skill" -> {
                    val result = app.extensions.searchMarketSkills(query, 1200)
                    skills = result.items
                    warning = result.warning
                }
                "mcp" -> {
                    val result = app.extensions.searchMarketMcp(query, 100, "")
                    mcps = result.items
                    mcpCursor = result.nextCursor
                    warning = result.warning
                }
                else -> {
                    val result = app.extensions.searchMarketPlugins(agent, query, 250, "")
                    plugins = result.items
                    pluginCursor = result.nextCursor
                    warning = result.warning
                    try {
                        installedPlugins = app.extensions.listAgentPlugins(agent)
                        installedAgent = agent
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (e: Exception) {
                        installedPlugins = emptyList()
                        installedAgent = agent
                        warning = listOf(warning, "读取已安装插件失败：${e.message}").filter { it.isNotBlank() }.joinToString("；")
                    }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            error = e.message ?: "市场加载失败"
        } finally {
            loading = false
        }
    }

    if (!runtimeReady) {
        CrispCard(background = G.surfaceSubtle, padding = PaddingValues(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "在线市场需要本地运行环境，请先启动环境后重试。",
                    style = MaterialTheme.typography.bodySmall,
                    color = G.inkMuted,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        return
    }

    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(GaliaisIcons.Plug, contentDescription = null, tint = G.accent, modifier = Modifier.size(18.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("在线市场", style = MaterialTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                    Text(
                        "技能来自 skills.sh 榜单与 GitHub SKILL.md，MCP 来自官方 Registry，插件通过各 Agent 自己的安装器写入原生配置。",
                        style = MaterialTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                }
                CompactActionButton(text = if (loading) "加载中…" else "刷新", tonal = true, enabled = !loading, onClick = { reload() })
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SelectableChip("技能", selected = kind == "skill", onClick = { kind = "skill" })
                SelectableChip("MCP", selected = kind == "mcp", onClick = { kind = "mcp" })
                SelectableChip("Agent 插件", selected = kind == "agent", onClick = { kind = "agent" })
            }
            if (kind == "agent") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("pi" to "Pi (npm)", "omp" to "OMP", "claude" to "Claude Code").forEach { (id, label) ->
                        SelectableChip(label, selected = agent == id, onClick = { agent = id })
                    }
                }
            }
            SearchBar(value = query, onValueChange = { query = it }, placeholder = "搜索市场（留空浏览全部）")
        }
    }

    if (loading) GaliaisProgressBar(thin = true)
    if (warning.isNotBlank()) {
        Text(warning, style = MaterialTheme.typography.bodySmall, color = G.warning, fontFamily = Mono, fontSize = 11.sp)
    }
    val visibleInstalled = if (installedAgent == agent) installedPlugins else emptyList()
    val shownSkills = skills.take(visibleCount)
    val shownMcps = mcps.take(visibleCount)
    val shownPlugins = plugins.take(visibleCount)

    if (error.isNotBlank()) {
        CrispCard(background = G.dangerTint, padding = PaddingValues(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(error, style = MaterialTheme.typography.bodySmall, color = G.danger)
                CompactActionButton(text = "重试", danger = true, onClick = { reload() })
            }
        }
    }

    when (kind) {
        "skill" -> {
            SectionHeader("技能市场") {
                Text("${skills.size} 个结果", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
            }
            if (!loading && skills.isEmpty() && error.isBlank()) {
                EmptyStateView(
                    icon = GaliaisIcons.BookOpen,
                    title = "没有匹配的技能",
                    description = "尝试搜索 pdf、review、debug 或清空关键词浏览 skills.sh 榜单。",
                    compact = true,
                )
            }
            if (skills.isNotEmpty()) {
                CrispCard(padding = PaddingValues(0.dp)) {
                    shownSkills.forEachIndexed { index, listing ->
                        val installed = registry.skills.any { it.id == listing.skillId }
                        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(listing.name, style = MaterialTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                        TagPill(listing.source, fg = G.inkMuted, bg = G.surfaceSubtle)
                                    }
                                    if (listing.description.isNotBlank()) {
                                        Text(listing.description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                    Text("${listing.repo}/${listing.path}".trimEnd('/'), fontFamily = Mono, fontSize = 11.sp, color = G.inkSubtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (installed) {
                                    TagPill("已安装", fg = G.success, bg = G.successTint)
                                } else {
                                    CompactActionButton(text = "安装", primary = true, enabled = !busy, onClick = { pendingInstall = MarketInstallTarget.Skill(listing) })
                                }
                            }
                        }
                        if (index < shownSkills.lastIndex) Hairline()
                    }
                }
                if (skills.size > visibleCount) {
                    CompactActionButton(
                        text = "加载更多（还有 ${skills.size - visibleCount} 个）",
                        tonal = true,
                        enabled = !loading,
                        onClick = { visibleCount += 40 },
                    )
                }
            }
        }

        "mcp" -> {
            SectionHeader("MCP 在线市场") {
                Text("${mcps.size} 个结果", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
            }
            if (!loading && mcps.isEmpty() && error.isBlank()) {
                EmptyStateView(
                    icon = GaliaisIcons.Server,
                    title = "没有匹配的 MCP 服务",
                    description = "搜索 browser、github、database 或清空关键词浏览官方 Registry。",
                    compact = true,
                )
            }
            if (mcps.isNotEmpty()) {
                CrispCard(padding = PaddingValues(0.dp)) {
                    shownMcps.forEachIndexed { index, listing ->
                        val installed = registry.mcpServers.any { it.id == listing.serverId }
                        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(listing.name, style = MaterialTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                        TagPill(listing.transport.uppercase(), fg = G.inkMuted, bg = G.surfaceSubtle)
                                        if (listing.version.isNotBlank()) TagPill("v${listing.version}", fg = G.inkMuted, bg = G.surfaceSubtle)
                                    }
                                    if (listing.description.isNotBlank()) {
                                        Text(listing.description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                    val endpoint = if (listing.transport == "http") listing.url.orEmpty()
                                    else listOfNotNull(listing.command, listing.args.joinToString(" ").takeIf { it.isNotBlank() }).joinToString(" ")
                                    Text(endpoint, fontFamily = Mono, fontSize = 11.sp, color = G.inkSubtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (installed) {
                                    TagPill("已安装", fg = G.success, bg = G.successTint)
                                } else {
                                    CompactActionButton(text = "安装", primary = true, enabled = !busy, onClick = { pendingInstall = MarketInstallTarget.Mcp(listing) })
                                }
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (listing.packageName.isNotBlank()) TagPill(listing.packageName, fg = G.inkMuted, bg = G.surfaceSubtle)
                                listing.requiredEnvKeys.forEach { key -> TagPill("需要 $key", fg = G.warning, bg = G.warningTint) }
                                listing.secretEnvKeys.forEach { key -> TagPill("密钥 $key", fg = G.accent, bg = G.accentContainer) }
                            }
                        }
                        if (index < shownMcps.lastIndex) Hairline()
                    }
                }
                if (visibleCount < mcps.size || mcpCursor.isNotBlank()) {
                    val remaining = mcps.size - visibleCount
                    CompactActionButton(
                        text = when {
                            remaining > 0 -> "加载更多（还有 $remaining 个）"
                            loadingMore -> "正在从 Registry 加载…"
                            else -> "从 Registry 加载更多"
                        },
                        tonal = true,
                        enabled = !loading && !loadingMore,
                        onClick = {
                            if (visibleCount < mcps.size) visibleCount += 40 else loadMoreMcp()
                        },
                    )
                }
            }
        }

        else -> {
            SectionHeader("${marketAgentLabel(agent)} 插件市场") {
                Text("${plugins.size} 个结果", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
            }
            Text(
                "插件通过 ${marketAgentLabel(agent)} 自己的安装器写入原生注册表；运行中的会话可能需要重新启动。",
                style = MaterialTheme.typography.bodySmall,
                color = G.inkSubtle,
            )
            if (!loading && plugins.isEmpty() && error.isBlank()) {
                EmptyStateView(
                    icon = GaliaisIcons.Layers,
                    title = "没有匹配的插件",
                    description = if (agent == "pi") "Pi 插件来自 npm 的 pi-package 关键词。" else "搜索技能、MCP、review 或浏览插件目录。",
                    compact = true,
                )
            }
            if (plugins.isNotEmpty()) {
                CrispCard(padding = PaddingValues(0.dp)) {
                    shownPlugins.forEachIndexed { index, listing ->
                        val installed = listing.installed || visibleInstalled.any { it.id == listing.id || it.name == listing.name }
                        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(listing.name, style = MaterialTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                        if (listing.version.isNotBlank()) TagPill("v${listing.version}", fg = G.inkMuted, bg = G.surfaceSubtle)
                                    }
                                    if (listing.description.isNotBlank()) {
                                        Text(listing.description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        if (listing.marketplace.isNotBlank()) TagPill(listing.marketplace, fg = G.inkMuted, bg = G.surfaceSubtle)
                                        if (listing.author.isNotBlank()) TagPill(listing.author, fg = G.inkMuted, bg = G.surfaceSubtle)
                                        if (listing.category.isNotBlank()) TagPill(listing.category, fg = G.accent, bg = G.accentContainer)
                                    }
                                }
                                if (installed) {
                                    TagPill("已安装", fg = G.success, bg = G.successTint)
                                } else {
                                    CompactActionButton(text = "安装", primary = true, enabled = !busy, onClick = { installPlugin(listing) })
                                }
                            }
                        }
                        if (index < shownPlugins.lastIndex) Hairline()
                    }
                }
                if (visibleCount < plugins.size || pluginCursor.isNotBlank()) {
                    val remaining = plugins.size - visibleCount
                    CompactActionButton(
                        text = when {
                            remaining > 0 -> "加载更多（还有 $remaining 个）"
                            loadingMore -> "正在加载插件…"
                            else -> "加载更多插件"
                        },
                        tonal = true,
                        enabled = !loading && !loadingMore,
                        onClick = {
                            if (visibleCount < plugins.size) visibleCount += 40 else loadMorePlugins()
                        },
                    )
                }
            }

            SectionHeader("已安装的 ${marketAgentLabel(agent)} 插件") {
                Text("${visibleInstalled.size} 个", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
            }
            if (visibleInstalled.isEmpty()) {
                CrispCard {
                    Text("尚未安装原生插件。安装后会写入该 Agent 自己的插件注册表。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                }
            } else {
                CrispCard(padding = PaddingValues(0.dp)) {
                    visibleInstalled.forEachIndexed { index, entry ->
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(entry.name, style = MaterialTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (entry.version.isNotBlank()) TagPill("v${entry.version}", fg = G.inkMuted, bg = G.surfaceSubtle)
                                    if (!entry.enabled) TagPill("已停用", fg = G.inkMuted, bg = G.surfaceSubtle)
                                }
                                if (entry.description.isNotBlank()) {
                                    Text(entry.description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            CompactActionButton(text = "卸载", danger = true, enabled = !busy, onClick = { pendingUninstall = agent to entry })
                        }
                        if (index < visibleInstalled.lastIndex) Hairline()
                    }
                }
            }
        }
    }

    val installTarget = pendingInstall
    if (installTarget != null) {
        val title = when (installTarget) {
            is MarketInstallTarget.Skill -> "安装技能 · ${installTarget.listing.name}"
            is MarketInstallTarget.Mcp -> "安装 MCP · ${installTarget.listing.name}"
        }
        MarketInstallDialog(
            title = title,
            subtitle = when (installTarget) {
                is MarketInstallTarget.Skill -> "技能会写入资源库并软链到所选 Agent 的技能目录。"
                is MarketInstallTarget.Mcp -> "MCP 会加入统一托管并投影到所选 Agent，密钥稍后可在 MCP 编辑器中填写。"
            },
            projects = projects,
            defaultCwd = defaultCwd,
            onDismiss = { pendingInstall = null },
            onConfirm = { targets, scopeValue ->
                pendingInstall = null
                when (installTarget) {
                    is MarketInstallTarget.Skill -> installSkill(installTarget.listing, targets, scopeValue)
                    is MarketInstallTarget.Mcp -> installMcp(installTarget.listing, targets, scopeValue)
                }
            },
        )
    }

    val uninstallTarget = pendingUninstall
    if (uninstallTarget != null) {
        val (targetAgent, entry) = uninstallTarget
        GaliaisAlertDialog(
            title = "卸载插件？",
            onDismissRequest = { pendingUninstall = null },
            confirmText = "卸载",
            danger = true,
            onConfirm = {
                pendingUninstall = null
                uninstallPlugin(targetAgent, entry)
            },
        ) {
            Text(
                "将从 ${marketAgentLabel(targetAgent)} 的原生插件注册表中移除「${entry.name}」。",
                style = MaterialTheme.typography.bodyMedium,
                color = G.inkMuted,
            )
        }
    }
}

@Composable
private fun MarketInstallDialog(
    title: String,
    subtitle: String,
    projects: List<String>,
    defaultCwd: String,
    onDismiss: () -> Unit,
    onConfirm: (List<String>, String) -> Unit,
) {
    var targetAll by remember { mutableStateOf(true) }
    var selectedTargets by remember { mutableStateOf(setOf("pi")) }
    var scopeValue by remember { mutableStateOf("global") }
    GaliaisAlertDialog(
        title = title,
        onDismissRequest = onDismiss,
        confirmText = "安装",
        confirmEnabled = targetAll || selectedTargets.isNotEmpty(),
        onConfirm = { onConfirm(if (targetAll) listOf("all") else selectedTargets.toList(), scopeValue) },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
            TargetAgentsPicker(
                targetAll = targetAll,
                selectedTargets = selectedTargets,
                agents = ALL_AGENT_TARGETS,
                onChange = { all, selected -> targetAll = all; selectedTargets = selected },
            )
            ScopePicker(scope = scopeValue, projects = projects, defaultCwd = defaultCwd, onChange = { scopeValue = it })
        }
    }
}
