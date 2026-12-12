package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AgentEcosystemHook
import com.galiais.agent.engine.AgentEcosystemMcp
import com.galiais.agent.engine.AgentEcosystemSkill
import com.galiais.agent.engine.AgentEcosystemSnapshot
import com.galiais.agent.engine.ClaudeNativePlugin
import com.galiais.agent.engine.PiAuthProviderEntry
import com.galiais.agent.engine.PiSettingsSnapshot
import com.galiais.agent.engine.ToolOrchestrationSnapshot
import com.galiais.agent.engine.jsonOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private fun skillSourceLabel(source: String): String = when (source.lowercase()) {
    "managed" -> "资源库"
    "plugin" -> "插件包"
    "builtin", "system" -> "内置"
    "workspace", "repo" -> "工作区"
    "user" -> "用户"
    else -> source.ifBlank { "技能" }
}

@Composable
internal fun AgentSkillsListBlock(
    app: GaliaisApplication,
    skills: List<AgentEcosystemSkill>,
    accent: Color,
    tint: Color,
    emptyText: String,
    onMutated: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    if (skills.isEmpty()) {
        Text(emptyText, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
        return
    }
    ScrollableItems(skills) { sk ->
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        sk.name,
                        fontFamily = Mono,
                        fontSize = 12.sp,
                        color = if (sk.enabled) G.ink else G.inkSubtle,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    TagPill(
                        skillSourceLabel(sk.source),
                        fg = if (sk.source == "managed" || sk.source == "plugin") accent else G.inkMuted,
                        bg = if (sk.source == "managed" || sk.source == "plugin") tint else G.surfaceSubtle,
                    )
                }
                if (sk.description.isNotBlank()) {
                    Text(sk.description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            if (sk.toggleable && !sk.managedId.isNullOrBlank()) {
                GaliaisSwitch(
                    checked = sk.enabled,
                    onCheckedChange = { checked ->
                        scope.launch {
                            runCatching {
                                app.extensions.toggleSkill(sk.managedId, checked)
                                onMutated()
                            }.onFailure { app.conversations.notify("切换技能失败：${it.message}") }
                        }
                    },
                )
            } else {
                TagPill(if (sk.enabled) "已加载" else "停用", fg = if (sk.enabled) G.success else G.inkMuted, bg = if (sk.enabled) G.successTint else G.surfaceSubtle)
            }
        }
    }
}

@Composable
internal fun AgentMcpListBlock(
    servers: List<AgentEcosystemMcp>,
    accent: Color,
    tint: Color,
    emptyText: String,
    onToggle: ((AgentEcosystemMcp, Boolean) -> Unit)? = null,
) {
    if (servers.isEmpty()) {
        Text(emptyText, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
        return
    }
    ScrollableItems(servers) { srv ->
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        srv.name,
                        fontFamily = Mono,
                        fontSize = 12.sp,
                        color = if (srv.enabled) G.ink else G.inkSubtle,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    TagPill(srv.transport.uppercase(), fg = G.inkMuted, bg = G.surfaceSubtle)
                    if (srv.exposure.isNotBlank()) {
                        TagPill(srv.exposure, fg = accent, bg = tint)
                    }
                }
                if (srv.target.isNotBlank()) {
                    Text(srv.target, fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (onToggle != null) {
                GaliaisSwitch(checked = srv.enabled, onCheckedChange = { checked -> onToggle(srv, checked) })
            } else {
                TagPill(
                    if (srv.enabled) "已启用" else "已停用",
                    fg = if (srv.enabled) G.success else G.inkMuted,
                    bg = if (srv.enabled) G.successTint else G.surfaceSubtle,
                )
            }
        }
    }
}

@Composable
internal fun AgentHooksListBlock(
    hooks: List<AgentEcosystemHook>,
    accent: Color,
    tint: Color,
    emptyText: String,
) {
    if (hooks.isEmpty()) {
        Text(emptyText, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
        return
    }
    ScrollableItems(hooks) { hk ->
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    hk.name,
                    fontFamily = Mono,
                    fontSize = 12.sp,
                    color = if (hk.enabled) G.ink else G.inkSubtle,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (hk.event.isNotBlank()) {
                    TagPill(hk.event, fg = accent, bg = tint)
                }
            }
            if (hk.command.isNotBlank()) {
                Text(hk.command, fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Claude Code 详情页：技能、原生插件（已安装 + 官方市场）与 Hooks 全量管理区。 */
@Composable
internal fun ClaudeEcosystemSection(
    app: GaliaisApplication,
    cwd: String,
    runtimeReady: Boolean,
    onOpenExtensions: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var refreshTick by remember { mutableStateOf(0) }
    var eco by remember { mutableStateOf(AgentEcosystemSnapshot("claude", "claude")) }
    var installedPlugins by remember { mutableStateOf<List<ClaudeNativePlugin>>(emptyList()) }
    var availablePlugins by remember { mutableStateOf<List<ClaudeNativePlugin>>(emptyList()) }
    var busyKey by remember { mutableStateOf<String?>(null) }
    var marketQuery by remember { mutableStateOf("") }
    var installDialog by remember { mutableStateOf(false) }

    LaunchedEffect(runtimeReady, cwd, refreshTick) {
        if (!runtimeReady) {
            eco = AgentEcosystemSnapshot("claude", "claude")
            installedPlugins = emptyList()
            availablePlugins = emptyList()
            return@LaunchedEffect
        }
        eco = runCatching { app.conversations.hub.inspectEcosystem("claude", cwd) }.getOrDefault(eco)
        val pair = runCatching { app.conversations.hub.listClaudePlugins("claude") }.getOrNull()
        if (pair != null) {
            installedPlugins = pair.first
            availablePlugins = pair.second
        }
    }

    if (!runtimeReady) return

    SectionLabel("技能、原生插件与 Hooks")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Claude 技能（${eco.skills.size}）", style = MaterialTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
                CompactActionButton(text = "热重载", enabled = busyKey == null, onClick = {
                    busyKey = "reload-skills"
                    scope.launch {
                        try {
                            app.conversations.claude.reloadSkills()
                            refreshTick++
                            app.conversations.notify("已热重载 Claude 技能")
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (e: Exception) {
                            app.conversations.notify("热重载技能提示：${e.message}")
                        } finally {
                            busyKey = null
                        }
                    }
                })
                CompactActionButton(text = "资源库", tonal = true, onClick = onOpenExtensions)
            }
            AgentSkillsListBlock(
                app = app,
                skills = eco.skills,
                accent = G.claude,
                tint = G.claudeTint,
                emptyText = "暂无 Claude 技能，可在「资源库 → 技能」创建或导入。",
                onMutated = { refreshTick++ },
            )

            Hairline()

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Claude 原生插件（${installedPlugins.size}）", style = MaterialTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
                TagPill("安装", fg = G.claude, bg = G.claudeTint, onClick = if (busyKey == null) ({ installDialog = true }) else null)
                CompactActionButton(text = "热重载", enabled = busyKey == null, onClick = {
                    busyKey = "reload-plugins"
                    scope.launch {
                        try {
                            val res = app.conversations.claude.reloadPlugins(holdOnCacheImpact = false)
                            refreshTick++
                            app.conversations.notify("已热重载插件（${res.pluginCount} 插件，${res.commandCount} 指令）")
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (e: Exception) {
                            app.conversations.notify("热重载插件提示：${e.message}")
                        } finally {
                            busyKey = null
                        }
                    }
                })
                CompactActionButton(text = "刷新", tonal = true, onClick = { refreshTick++ })
            }
            if (installedPlugins.isEmpty()) {
                Text("暂无已安装的 Claude 原生插件。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
            } else {
                ScrollableItems(installedPlugins) { pl ->
                    val busy = busyKey == pl.id
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    pl.name,
                                    fontFamily = Mono,
                                    fontSize = 12.sp,
                                    color = if (pl.enabled) G.ink else G.inkSubtle,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (pl.builtin) TagPill("内置", fg = G.claude, bg = G.claudeTint)
                                else if (pl.version.isNotBlank()) TagPill("v${pl.version}", fg = G.inkMuted, bg = G.surfaceSubtle)
                            }
                            if (pl.description.isNotBlank()) {
                                Text(pl.description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (!pl.builtin) {
                            TagPill(
                                if (busy) "…" else "卸载",
                                fg = G.danger,
                                bg = G.dangerTint,
                                onClick = if (busyKey == null) ({
                                    busyKey = pl.id
                                    scope.launch {
                                        runCatching { app.conversations.hub.claudePluginAction("uninstall", pl.id) }
                                            .onSuccess { refreshTick++; app.conversations.notify("已卸载 ${pl.name}") }
                                            .onFailure { app.conversations.notify("卸载失败：${it.message}") }
                                        busyKey = null
                                    }
                                }) else null,
                            )
                        }
                        GaliaisSwitch(
                            checked = pl.enabled,
                            onCheckedChange = { checked ->
                                if (busyKey != null) return@GaliaisSwitch
                                busyKey = pl.id
                                scope.launch {
                                    runCatching { app.conversations.hub.claudePluginAction(if (checked) "enable" else "disable", pl.id) }
                                        .onSuccess {
                                            installedPlugins = installedPlugins.map { if (it.id == pl.id) it.copy(enabled = checked) else it }
                                            app.conversations.notify("${if (checked) "已启用" else "已停用"} ${pl.name}")
                                        }
                                        .onFailure { app.conversations.notify("切换插件失败：${it.message}") }
                                    busyKey = null
                                }
                            },
                        )
                    }
                }
            }

            if (availablePlugins.isNotEmpty()) {
                Collapsible("官方插件市场（${availablePlugins.size} 个可安装）", initiallyOpen = false) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SearchBar(
                            value = marketQuery,
                            onValueChange = { marketQuery = it },
                            placeholder = "筛选插件名称、说明或来源…",
                        )
                        val q = marketQuery.trim().lowercase()
                        val filtered = remember(availablePlugins, q) {
                            if (q.isEmpty()) availablePlugins.take(30)
                            else availablePlugins.filter {
                                it.name.lowercase().contains(q) || it.id.lowercase().contains(q) || it.description.lowercase().contains(q)
                            }.take(30)
                        }
                        ScrollableItems(filtered) { pl ->
                            val busy = busyKey == pl.id
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(pl.name, fontFamily = Mono, fontSize = 12.sp, color = G.ink, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (pl.description.isNotBlank()) {
                                        Text(pl.description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                TagPill(
                                    if (busy) "安装中…" else "安装",
                                    fg = G.onAccent,
                                    bg = G.claude,
                                    onClick = if (busyKey == null) ({
                                        busyKey = pl.id
                                        scope.launch {
                                            runCatching { app.conversations.hub.claudePluginAction("install", pl.id) }
                                                .onSuccess { refreshTick++; app.conversations.notify("已安装插件 ${pl.name}") }
                                                .onFailure { app.conversations.notify("安装失败：${it.message}") }
                                            busyKey = null
                                        }
                                    }) else null,
                                )
                            }
                        }
                    }
                }
            }

            Hairline()
            Text("已加载 Hooks（${eco.hooks.size}）", style = MaterialTheme.typography.titleSmall, color = G.ink)
            AgentHooksListBlock(
                hooks = eco.hooks,
                accent = G.claude,
                tint = G.claudeTint,
                emptyText = "暂无 Claude Hooks，可在「资源库 → 钩子」配置。",
            )
        }
    }

    if (installDialog) {
        TextInputDialog(
            title = "安装 Claude Code 插件",
            initial = "",
            onDismiss = { installDialog = false },
        ) { target ->
            val clean = target.trim()
            installDialog = false
            if (clean.isNotEmpty()) {
                busyKey = clean
                scope.launch {
                    runCatching { app.conversations.hub.claudePluginAction("install", clean) }
                        .onSuccess { out ->
                            refreshTick++
                            app.conversations.notify(out.lineSequence().firstOrNull { it.isNotBlank() }?.take(100) ?: "已安装插件 $clean")
                        }
                        .onFailure { app.conversations.notify("安装插件失败：${it.message}") }
                    busyKey = null
                }
            }
        }
    }
}

/** Antigravity 与 Pi（及其他通用 Agent）详情页：MCP 服务器、技能、Pi 扩展包/扩展/模板与 Hooks 管理区。 */
@Composable
internal fun UniversalAgentEcosystemSection(
    app: GaliaisApplication,
    agentId: String,
    cwd: String,
    accent: Color,
    tint: Color,
    isPi: Boolean,
    runtimeReady: Boolean,
    installed: Boolean,
    onOpenExtensions: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var refreshTick by remember { mutableStateOf(0) }
    var eco by remember(agentId) { mutableStateOf(AgentEcosystemSnapshot(agentId, agentId)) }
    var piSettings by remember(agentId) { mutableStateOf(PiSettingsSnapshot()) }
    var orchestration by remember(agentId) { mutableStateOf(ToolOrchestrationSnapshot(agentId = agentId)) }
    var piAuthList by remember(agentId) { mutableStateOf<List<PiAuthProviderEntry>>(emptyList()) }
    var piAuthDialog by remember { mutableStateOf(false) }
    var piAuthProviderDraft by remember { mutableStateOf("anthropic") }
    var piAuthKeyDraft by remember { mutableStateOf("") }
    var busyKey by remember { mutableStateOf<String?>(null) }
    var installPkgDialog by remember { mutableStateOf(false) }

    LaunchedEffect(runtimeReady, agentId, cwd, refreshTick) {
        if (!runtimeReady) {
            eco = AgentEcosystemSnapshot(agentId, agentId)
            piAuthList = emptyList()
            orchestration = ToolOrchestrationSnapshot(agentId = agentId)
            return@LaunchedEffect
        }
        eco = runCatching { app.conversations.hub.inspectEcosystem(agentId, cwd) }.getOrDefault(eco)
        orchestration = runCatching { app.conversations.hub.readToolOrchestrationSettings(agentId) }.getOrDefault(orchestration)
        if (isPi) {
            piSettings = runCatching { app.conversations.hub.readPiSettings(agentId) }.getOrDefault(piSettings)
            piAuthList = runCatching { app.conversations.hub.listPiAuth(agentId) }.getOrDefault(piAuthList)
        }
    }

    if (!runtimeReady) return

    SectionLabel("MCP 服务与技能")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("MCP 服务器（${eco.mcpServers.size}）", style = MaterialTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
                CompactActionButton(text = "刷新", onClick = { refreshTick++ })
                CompactActionButton(text = "资源库", tonal = true, onClick = onOpenExtensions)
            }
            val isAgyAgent = eco.baseEngineId == "antigravity"
            AgentMcpListBlock(
                servers = eco.mcpServers,
                accent = accent,
                tint = tint,
                emptyText = if (isPi) "暂无 MCP 服务，可在「资源库 → MCP」添加或编辑 ~/.pi/agent/mcp.json。" else "暂无 MCP 服务，可在「资源库 → MCP」添加并自动同步。",
                onToggle = if (isAgyAgent) ({ srv, checked ->
                    scope.launch {
                        runCatching { app.conversations.hub.agyMcpAction(if (checked) "enable" else "disable", srv.name, agentId) }
                            .onSuccess { refreshTick++; app.conversations.notify("${if (checked) "已启用" else "已停用"} MCP ${srv.name}") }
                            .onFailure { app.conversations.notify("切换 MCP 失败：${it.message}") }
                    }
                }) else null,
            )

            Hairline()
            Text("已发现技能（${eco.skills.size}）", style = MaterialTheme.typography.titleSmall, color = G.ink)
            AgentSkillsListBlock(
                app = app,
                skills = eco.skills,
                accent = accent,
                tint = tint,
                emptyText = "暂未发现技能，可在「资源库 → 技能」创建或导入。",
                onMutated = { refreshTick++ },
            )
        }
    }

    if (isPi) {
        fun patchPi(vararg pairs: Pair<String, Any>) {
            scope.launch {
                runCatching { app.conversations.hub.patchPiSettings(agentId, jsonOf(*pairs)) }
                    .onSuccess { piSettings = it }
                    .onFailure { app.conversations.notify("保存 Pi 设置失败：${it.message}") }
            }
        }
        SectionLabel("Pi 运行参数与多服务商凭据")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsToggleRow(
                    title = "自动上下文压缩",
                    subtitle = "接近上下文上限时自动摘要早期对话（compaction.enabled）",
                    checked = piSettings.autoCompaction,
                    onCheckedChange = { patchPi("autoCompaction" to it) },
                )
                SettingsToggleRow(
                    title = "失败自动重试",
                    subtitle = "遇网络抖动或限流时按退避策略自动重试（retry.enabled）",
                    checked = piSettings.autoRetry,
                    onCheckedChange = { patchPi("autoRetry" to it) },
                )
                SettingsToggleRow(
                    title = "启用技能斜杠指令",
                    subtitle = "将已发现的 SKILL.md 自动暴露为 /skill 快捷指令",
                    checked = piSettings.enableSkillCommands,
                    onCheckedChange = { patchPi("enableSkillCommands" to it) },
                )
                Hairline()
                AgentOptionChips(
                    "引导投递模式（steeringMode）",
                    listOf("one-at-a-time" to "逐条引导", "all" to "合并引导"),
                    piSettings.steeringMode,
                ) { v -> if (v != null) patchPi("steeringMode" to v) }
                AgentOptionChips(
                    "排队投递模式（followUpMode）",
                    listOf("one-at-a-time" to "逐条执行", "all" to "合并执行"),
                    piSettings.followUpMode,
                ) { v -> if (v != null) patchPi("followUpMode" to v) }
                AgentOptionChips(
                    "提示缓存预热（cacheWarming）",
                    listOf("off" to "关闭", "streaming" to "流式期间", "idle" to "含闲置预热"),
                    piSettings.cacheWarming,
                ) { v -> if (v != null) patchPi("cacheWarming" to v) }
                Hairline()
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("原生服务商凭据（auth.json · ${piAuthList.size}）", style = MaterialTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
                    TagPill("+ 添加密钥", fg = accent, bg = tint, onClick = { piAuthKeyDraft = ""; piAuthDialog = true })
                }
                if (piAuthList.isEmpty()) {
                    Text("尚未在 ~/.pi/agent/auth.json 保存独立密钥（也可直接使用下方 Solbraid 服务商网关）。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                } else {
                    piAuthList.forEach { entry ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(entry.provider, fontFamily = Mono, fontSize = 12.sp, color = G.ink, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                            TagPill(if (entry.type == "oauth") "OAuth" else "API Key", fg = accent, bg = tint)
                            TagPill("移除", fg = G.danger, bg = G.dangerTint, onClick = {
                                scope.launch {
                                    runCatching { app.conversations.hub.removePiAuth(entry.provider, agentId) }
                                        .onSuccess { piAuthList = it; app.conversations.notify("已移除 ${entry.provider} 凭据") }
                                        .onFailure { app.conversations.notify("移除失败：${it.message}") }
                                }
                            })
                        }
                    }
                }
            }
        }

        SectionLabel("Pi 扩展包、扩展与提示词模板")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("已安装扩展包（${eco.piPackages.size}）", style = MaterialTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
                    TagPill(
                        "安装",
                        fg = accent,
                        bg = tint,
                        onClick = if (installed && busyKey == null) ({ installPkgDialog = true }) else null,
                    )
                    CompactActionButton(
                        text = if (busyKey == "pi-update") "更新中…" else "更新全部",
                        enabled = installed && busyKey == null && eco.piPackages.isNotEmpty(),
                        onClick = {
                            busyKey = "pi-update"
                            scope.launch {
                                runCatching { app.conversations.hub.piPackageAction("update", cwd = cwd, agentId = agentId) }
                                    .onSuccess { refreshTick++; app.conversations.notify("Pi 扩展包更新完成") }
                                    .onFailure { app.conversations.notify("更新失败：${it.message}") }
                                busyKey = null
                            }
                        },
                    )
                    CompactActionButton(text = "刷新", tonal = true, onClick = { refreshTick++ })
                }
                if (eco.piPackages.isEmpty()) {
                    Text(
                        if (installed) "暂无 Pi 扩展包，点击「安装」支持 npm:包名、git:仓库地址或本地路径。"
                        else "请先在上方安装 Pi CLI 后即可安装与管理扩展包。",
                        style = MaterialTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                } else {
                    ScrollableItems(eco.piPackages) { pkg ->
                        val busy = busyKey == pkg.source
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(pkg.source, fontFamily = Mono, fontSize = 12.sp, color = G.ink, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("作用域：${if (pkg.scope == "project") "当前项目" else "全局"}", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                            }
                            TagPill(
                                if (busy) "移除中…" else "移除",
                                fg = G.danger,
                                bg = G.dangerTint,
                                onClick = if (installed && busyKey == null) ({
                                    busyKey = pkg.source
                                    scope.launch {
                                        runCatching {
                                            app.conversations.hub.piPackageAction(
                                                action = "remove",
                                                source = pkg.source,
                                                local = pkg.scope == "project",
                                                cwd = cwd,
                                                agentId = agentId,
                                            )
                                        }.onSuccess {
                                            refreshTick++
                                            app.conversations.notify("已移除 ${pkg.source}")
                                        }.onFailure {
                                            app.conversations.notify("移除失败：${it.message}")
                                        }
                                        busyKey = null
                                    }
                                }) else null,
                            )
                        }
                    }
                }

                if (eco.piExtensions.isNotEmpty() || eco.piPrompts.isNotEmpty()) {
                    Hairline()
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (eco.piExtensions.isNotEmpty()) {
                            TagPill("本地扩展 ${eco.piExtensions.size} 个", fg = accent, bg = tint)
                        }
                        if (eco.piPrompts.isNotEmpty()) {
                            TagPill("提示词模板 ${eco.piPrompts.size} 个", fg = G.inkMuted, bg = G.surfaceSubtle)
                        }
                    }
                    eco.piExtensions.take(8).forEach { ext ->
                        Text("• 扩展：${ext.name} (${ext.scope})", fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    eco.piPrompts.take(8).forEach { pr ->
                        Text("• /${pr.name}${if (pr.description.isNotBlank()) " — ${pr.description}" else ""}", fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }

    if (orchestration.supported) {
        fun patchOrchestration(vararg pairs: Pair<String, Any>) {
            scope.launch {
                runCatching { app.conversations.hub.patchToolOrchestrationSettings(agentId, jsonOf(*pairs)) }
                    .onSuccess { orchestration = it }
                    .onFailure { app.conversations.notify("保存工具编排设置失败：${it.message}") }
            }
        }
        val orchestrationBase = orchestration.baseEngineId.ifBlank { eco.baseEngineId }
        SectionLabel("工具编排（Code Mode）")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("修改在下次新建或恢复会话时生效。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                when (orchestrationBase) {
                    "pi" -> {
                        SettingsToggleRow(
                            title = "启用 Codemode",
                            subtitle = "用 JavaScript 脚本组合调用工具与 MCP 服务器，减少轮次和上下文占用（defaultTools + codemode）",
                            checked = orchestration.enabled,
                            onCheckedChange = { patchOrchestration("enabled" to it) },
                        )
                        if (orchestration.enabled) {
                            AgentOptionChips(
                                "工具呈现方式",
                                listOf("on" to "保留直接工具", "only" to "仅脚本调用"),
                                orchestration.mode,
                            ) { v -> if (v != null) patchOrchestration("mode" to v) }
                        }
                        SettingsToggleRow(
                            title = "MCP 自动启用 Codemode",
                            subtitle = "MCP 服务器以 codemode 暴露时自动激活脚本工具（mcp.json · autoEnableCodemode）",
                            checked = orchestration.autoEnable,
                            onCheckedChange = { patchOrchestration("autoEnable" to it) },
                        )
                    }
                    "omp" -> {
                        SettingsToggleRow(
                            title = "MCP Eval 命名空间",
                            subtitle = "把每个 MCP 服务器暴露为 eval 全局，用脚本批量调用（mcp.evalNamespaces）",
                            checked = orchestration.mcpEvalNamespaces,
                            onCheckedChange = { patchOrchestration("enabled" to it) },
                        )
                        SettingsToggleRow(
                            title = "JavaScript Eval",
                            subtitle = "允许 eval 工具执行 JavaScript cell（eval.js）",
                            checked = orchestration.evalJs,
                            onCheckedChange = { patchOrchestration("evalJs" to it) },
                        )
                        SettingsToggleRow(
                            title = "Python Eval",
                            subtitle = "允许 eval 工具执行 Python cell（eval.py）",
                            checked = orchestration.evalPy,
                            onCheckedChange = { patchOrchestration("evalPy" to it) },
                        )
                        SettingsToggleRow(
                            title = "Eval 定义工具",
                            subtitle = "允许 eval cell 用 @tool / tool() 定义供子代理调用的工具（eval.tools.enabled）",
                            checked = orchestration.evalToolsEnabled,
                            onCheckedChange = { patchOrchestration("evalToolsEnabled" to it) },
                        )
                    }
                    "opencode2" -> {
                        SettingsToggleRow(
                            title = "Code Mode（execute）",
                            subtitle = "允许 execute 用脚本组合内置与 MCP 工具；关闭后按工具权限直接暴露（permissions · execute）",
                            checked = orchestration.enabled,
                            onCheckedChange = { patchOrchestration("enabled" to it) },
                        )
                    }
                }
            }
        }
    }

    SectionLabel("已加载 Hooks")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Hooks（${eco.hooks.size}）", style = MaterialTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
                CompactActionButton(text = "管理钩子", tonal = true, onClick = onOpenExtensions)
            }
            AgentHooksListBlock(
                hooks = eco.hooks,
                accent = accent,
                tint = tint,
                emptyText = if (isPi) "Pi 原生通过扩展模块监听事件，也可在「资源库 → 钩子」管理通用钩子。" else "暂无 Hooks，可在「资源库 → 钩子」配置并自动同步。",
            )
        }
    }

    if (piAuthDialog) {
        GaliaisAlertDialog(
            title = "添加 Pi 原生服务商 API Key",
            onDismissRequest = { piAuthDialog = false },
            confirmText = "保存",
            confirmEnabled = piAuthProviderDraft.isNotBlank() && piAuthKeyDraft.isNotBlank(),
            onConfirm = {
                val p = piAuthProviderDraft.trim().lowercase()
                val k = piAuthKeyDraft.trim()
                piAuthDialog = false
                scope.launch {
                    runCatching { app.conversations.hub.setPiAuthKey(p, k, agentId) }
                        .onSuccess { piAuthList = it; app.conversations.notify("已保存 Pi 凭据：$p") }
                        .onFailure { app.conversations.notify("保存失败：${it.message}") }
                }
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("选择服务商并输入 API Key，将安全写入 ~/.pi/agent/auth.json（权限 0600）。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("anthropic", "openai", "google", "openrouter", "xai", "deepseek", "groq", "mistral").forEach { pid ->
                        SelectableChip(pid, selected = piAuthProviderDraft == pid, onClick = { piAuthProviderDraft = pid })
                    }
                }
                GaliaisTextField(
                    value = piAuthKeyDraft,
                    onValueChange = { piAuthKeyDraft = it },
                    label = { Text("$piAuthProviderDraft API Key") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
    if (installPkgDialog) {
        TextInputDialog(
            title = "安装 Pi 扩展包",
            initial = "npm:",
            onDismiss = { installPkgDialog = false },
        ) { target ->
            val clean = target.trim()
            installPkgDialog = false
            if (clean.isNotEmpty() && clean != "npm:") {
                busyKey = clean
                scope.launch {
                    runCatching { app.conversations.hub.piPackageAction("install", source = clean, cwd = cwd, agentId = agentId) }
                        .onSuccess { out ->
                            refreshTick++
                            app.conversations.notify(out.lineSequence().firstOrNull { it.isNotBlank() }?.take(100) ?: "已安装扩展包 $clean")
                        }
                        .onFailure { app.conversations.notify("安装失败：${it.message}") }
                    busyKey = null
                }
            }
        }
    }
}
