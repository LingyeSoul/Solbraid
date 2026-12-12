package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.BuildConfig
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.ui.ds.solVerticalScrollFade

internal data class SettingsSearchEntry(
    val route: String,
    val title: String,
    val section: String,
    val keywords: List<String>,
)

private val settingsSearchCatalog = listOf(
    SettingsSearchEntry("settings/runtime", "本地运行环境", "运行环境", listOf(
        "runtime", "Ubuntu", "Linux", "Root", "PRoot", "免 Root", "Agent Hub", "启动", "停止", "重启", "后台运行", "保活", "低耗能", "熄屏", "省电", "幻影进程", "cgroup", "Doze", "开机自启", "WakeLock", "ADB", "存储", "重置",
    )),
    SettingsSearchEntry("settings/general", "常规", "常规与个性化", listOf(
        "general", "editor", "编辑器", "纯文本", "Markdown", "实时预览", "助手", "富文本", "渲染", "输入", "卡片",
    )),
    SettingsSearchEntry("settings/theme", "主题与外观", "常规与个性化", listOf(
        "theme", "appearance", "dark", "light", "深色", "暗黑", "浅色", "字体", "字号", "圆角", "Material", "对比度", "配色", "颜色", "行内代码", "链接颜色", "链接样式", "阴影",
    )),
    SettingsSearchEntry("settings/island", "灵动岛与实况通知", "常规与个性化", listOf(
        "island", "dynamic", "live", "update", "capsule", "灵动岛", "超级岛", "流体云", "原子岛", "实况通知", "焦点通知", "胶囊", "悬浮", "Now Bar", "Flyme", "HyperOS", "ColorOS", "OriginOS",
    )),
    SettingsSearchEntry("settings/agents", "Agent 管理", "模型与 Agent", listOf(
        "agent", "智能体", "安装", "更新", "Codex", "Claude Code", "Gemini", "Antigravity", "模型", "默认",
    )),
    SettingsSearchEntry("settings/remote", "连接电脑桌面端", "模型与 Agent", listOf(
        "桌面", "电脑", "远连", "扫码", "二维码", "QR", "remote", "CCR", "WebSocket", "Codex", "Claude", "Antigravity", "同账号",
    )),
    SettingsSearchEntry("settings/providers", "服务商", "模型与 Agent", listOf(
        "provider", "API", "Key", "OpenAI", "Claude", "Anthropic", "Gemini", "路由", "代理", "接口", "密钥", "订阅", "账号", "模型", "计费",
    )),
    SettingsSearchEntry("settings/usage", "用量中心", "模型与 Agent", listOf(
        "usage", "token", "cost", "用量", "费用", "估算", "请求", "统计", "会话", "账单",
    )),
    SettingsSearchEntry("settings/extensions", "资源库", "模型与 Agent", listOf(
        "extension", "MCP", "技能", "Skill", "插件", "plugin", "Hook", "子代理", "subagent", "指令", "instruction", "工具",
    )),
    SettingsSearchEntry("settings/superagent", "Super-Agent 编排", "模型与 Agent", listOf(
        "superagent", "orchestration", "worker", "多智能体", "并行", "任务", "委派", "协作", "编排",
    )),
    SettingsSearchEntry("settings/clones", "Agent 克隆分身", "模型与 Agent", listOf(
        "clone", "profile", "克隆", "分身", "隔离", "套装", "跨环境会话", "复制会话", "Codex", "Claude", "Antigravity", "沙箱",
    )),
    SettingsSearchEntry("settings/linux-envs", "多 Linux 环境", "协作与环境", listOf(
        "linux", "distro", "发行版", "多Linux", "Ubuntu", "Debian", "Alpine", "musl", "Arch", "Fedora", "Kali", "openSUSE", "Void",
        "OCI", "Docker", "Tar", "RootFS", "快照", "备份", "挂载", "Bind Mount", "sdcard", "shared", "换源", "TUNA", "包管理", "apt", "apk", "pacman", "dnf", "cgroup", "USB", "GPU", "PRoot", "chroot",
    )),
    SettingsSearchEntry("settings/env", "环境中心", "协作与环境", listOf(
        "environment", "env", "PATH", "变量", "别名", "alias", "Git", ".env", "工具链路径",
    )),
    SettingsSearchEntry("settings/toolchains", "工具链中心", "协作与环境", listOf(
        "toolchain", "APT", "编译器", "compiler", "SDK", "依赖", "dependency", "Ubuntu", "交叉编译", "Java", "Kotlin", "Node", "Python", "Rust",
    )),
    SettingsSearchEntry("tab/ssh", "SSH 工作台", "协作与环境", listOf(
        "SSH", "隧道", "tunnel", "SFTP", "密钥", "key", "终端", "terminal", "远程", "主机", "服务器", "文件传输",
    )),
    SettingsSearchEntry("settings/workspace", "工作区与会话", "协作与环境", listOf(
        "workspace", "session", "cwd", "目录", "工作目录", "跨 Agent", "委派", "会话", "归档",
    )),
    SettingsSearchEntry("settings/mobileuse", "手机操控", "协作与环境", listOf(
        "mobile", "phone", "Android", "Root", "Shizuku", "无障碍", "accessibility", "手机操控", "权限", "自动化", "急停",
    )),
    SettingsSearchEntry("settings/browser", "浏览器使用", "协作与环境", listOf(
        "浏览器", "browser", "WebView", "网页", "截图", "自动打开", "后台",
    )),
    SettingsSearchEntry("settings/computeruse", "电脑操控", "协作与环境", listOf(
        "computer", "desktop", "PC", "USB", "局域网", "SSH", "公网", "中继", "配对", "远程控制", "权限", "急停",
    )),
    SettingsSearchEntry("settings/selfbuild", "本机构建 APK", "协作与环境", listOf(
        "APK", "build", "compile", "signing", "编译", "构建", "签名", "ARM64", "工具链", "自更新", "看门狗",
    )),
    SettingsSearchEntry("settings/debug", "调试工具箱", "协作与环境", listOf(
        "debug", "devtools", "toolbox", "调试", "工具箱", "体检", "诊断", "logcat", "日志", "dmesg", "journalctl", "EventLog",
        "进程", "端口", "服务", "网络", "DNS", "TCP", "TLS", "HTTP", "电池", "电流", "功耗", "刷新率", "HUD",
        "抓包", "Wiretap", "RPC", "MCP", "UI树", "getprop", "ADB", "CDP", "浏览器", "Docker", "缓存",
        "Android", "Linux", "Windows", "macOS", "SSH",
    )),
    SettingsSearchEntry("settings/about", "关于 Solbraid", "其他", listOf(
        "about", "version", "版本", "Solbraid", "开源", "许可", "license",
    )),
)

internal fun searchSettingsDestinations(query: String): List<SettingsSearchEntry> {
    val term = query.trim()
    if (term.isEmpty()) return emptyList()
    return settingsSearchCatalog.filter { entry ->
        entry.title.contains(term, ignoreCase = true) ||
            entry.keywords.any { it.contains(term, ignoreCase = true) } ||
            entry.section.contains(term, ignoreCase = true)
    }.sortedBy { entry ->
        when {
            entry.title.equals(term, ignoreCase = true) -> 0
            entry.title.contains(term, ignoreCase = true) -> 1
            else -> 2
        }
    }.distinctBy { it.route }
}

/** 设置中心：按功能域分组的清晰分类导航页，点击各项进入独立子页面。 */
@Composable
fun SettingsScreen(app: GaliaisApplication, modifier: Modifier, onNavigate: (String) -> Unit) {
    val runtime by app.runtime.snapshot.collectAsState()
    val settings by app.settings.state.collectAsState()
    val hubStatuses by app.conversations.hub.statuses.collectAsState()
    val extRegistry by app.extensions.registry.collectAsState()
    val tickets by app.superAgent.tickets.collectAsState()
    val envConfig by app.envSsh.envConfig.collectAsState()
    val sshHosts by app.envSsh.sshHosts.collectAsState()
    val activeTunnels by app.envSsh.activeTunnels.collectAsState()
    val mobileStatus by app.mobileUse.status.collectAsState()
    val pcHosts by app.computerUse.hosts.collectAsState()
    val pcEmergencyStop by app.computerUse.emergencyStop.collectAsState()
    val remoteConnState by app.remoteConnections.state.collectAsState()
    val tcSnap by app.toolchains.snapshot.collectAsState()
    val islandCaps by app.dynamicIsland.capabilities.collectAsState()
    androidx.compose.runtime.LaunchedEffect(runtime.ready, runtime.mode) {
        app.mobileUse.refreshStatus()
        if (runtime.ready) {
            app.computerUse.refreshHostsAsync()
            app.toolchains.refreshToolchainsAsync()
            app.remoteConnections.refresh()
        }
    }
    var openingPluginSurface by remember { mutableStateOf<Pair<String, String>?>(null) }
    var openingPluginPanel by remember { mutableStateOf<Pair<String, com.galiais.agent.engine.ChatArtifact>?>(null) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val searchResults = remember(searchQuery) { searchSettingsDestinations(searchQuery) }
    val showingSearchResults = searching && searchQuery.isNotBlank()
    val settingsScrollState = rememberScrollState()
    val searchScrollState = rememberScrollState()

    val cliStates by app.conversations.cliUpdates.states.collectAsState()
    val installedAgents = remember(hubStatuses, cliStates) {
        AgentCatalog.all().filter { agent ->
            agent.preinstalled || hubStatuses[agent.id]?.installed == true ||
                cliStates[agent.baseEngineId ?: agent.id]?.installedVersion?.isNotBlank() == true
        }
    }
    val agentsSummary = remember(installedAgents) {
        buildString {
            append("已安装 ${installedAgents.size} 个 · ")
            append(installedAgents.take(3).joinToString("、") { it.name })
        }
    }

    val configuredProviders = settings.providers
    val providersSummary = remember(configuredProviders, settings.routingGroups) {
        if (configuredProviders.isEmpty() && settings.routingGroups.isEmpty()) {
            "API 服务商与路由组"
        } else {
            val enabledCnt = configuredProviders.count { it.enabled }
            val names = configuredProviders.filter { it.enabled }.take(3).joinToString("、") { it.name }
            val grp = if (settings.routingGroups.isNotEmpty()) " · ${settings.routingGroups.size} 路由组" else ""
            "已启用 $enabledCnt/${configuredProviders.size}$grp" + if (names.isNotBlank()) " · $names" else ""
        }
    }

    val workspaceSummary = remember(settings.delegationEnabled, settings.defaultCwd) {
        buildString {
            append(if (settings.delegationEnabled) "跨 Agent 委派已开启" else "跨 Agent 委派已关闭")
            append(" · ")
            append(settings.defaultCwd)
        }
    }

    val modeTag = if (settings.effectiveRuntimeMode == RUNTIME_MODE_PROOT) "免 Root" else "Root"
    val hubDegraded = runtime.ready && !app.runtime.hubAvailable
    val runtimeSummary = remember(modeTag, hubDegraded, runtime, settings.keepRuntimeOnExit, settings.autoStartRuntime) {
        when {
            hubDegraded -> "$modeTag · 服务异常（点此重启）"
            runtime.ready -> if (settings.keepRuntimeOnExit) "$modeTag · 运行中 · 后台保活" else "$modeTag · 运行中"
            runtime.standby -> "$modeTag · 常驻待命"
            runtime.busy -> "$modeTag · ${runtime.message}"
            runtime.state == "error" -> "$modeTag · 运行异常"
            else -> if (settings.autoStartRuntime) "$modeTag · 模式、后台与存储" else "$modeTag · 未启动"
        }
    }

    val generalSummary = remember(settings.plainTextEditor, settings.editorAutoPreview, settings.assistantRichRender, settings.inlineVisualArtifacts) {
        buildString {
            append(if (settings.plainTextEditor) "纯文本编辑器" else "自动渲染编辑器")
            if (!settings.plainTextEditor && settings.editorAutoPreview) append(" · 实时预览")
            if (!settings.assistantRichRender) append(" · 助手纯文本")
            else if (!settings.inlineVisualArtifacts) append(" · 轻量卡片")
        }
    }
    val islandSummary = remember(settings.dynamicIsland, islandCaps) {
        val cfg = settings.dynamicIsland
        if (!cfg.enabled) "已关闭 · 支持 Android 16 实时更新与厂商灵动岛"
        else "${islandCaps.resolveBackend(cfg).label} · ${islandCaps.rom.displayName}"
    }

    val readyToolchains = remember(tcSnap.toolchains) { tcSnap.toolchains.filter { it.installed } }
    val tcSummary = remember(readyToolchains) {
        if (readyToolchains.isEmpty()) {
            "编译器、SDK 与项目依赖"
        } else {
            val names = readyToolchains.take(4).joinToString(" · ") { it.id.uppercase() }
            val more = if (readyToolchains.size > 4) " 等" else ""
            "已就绪 $names$more"
        }
    }

    val mu = settings.mobileUse
    val mobileSummary = remember(mobileStatus, mu.enabled) {
        when {
            mobileStatus.emergencyStopped -> "手机操控已暂停"
            !mu.enabled -> "已关闭 · Root / Shizuku / 无障碍"
            mobileStatus.activeBackend.id == "root" -> "已就绪 · Root"
            mobileStatus.activeBackend.id == "shizuku" -> "已就绪 · Shizuku"
            mobileStatus.activeBackend.id == "accessibility" -> "已就绪 · 无障碍"
            else -> "待授权 · 需开启 Root、Shizuku 或无障碍"
        }
    }

    val bu = settings.browserUse
    val browserSummary = remember(bu) {
        if (!bu.enabled) {
            "已关闭 · WebView 网页浏览与截图"
        } else {
            buildString {
                append(if (bu.openMode == "background") "后台静默" else "自动打开面板")
                append(" · 截图")
                append(
                    when (bu.screenshotMode) {
                        "background" -> "后台"
                        "off" -> "关闭"
                        else -> "可见"
                    },
                )
                append(" · ${bu.maxSessions} 会话 × ${bu.maxTabsPerSession} 标签")
            }
        }
    }

    val defaultPc = remember(pcHosts) { pcHosts.firstOrNull { it.isDefault } ?: pcHosts.firstOrNull() }
    val pcSummary = remember(pcEmergencyStop, pcHosts, defaultPc) {
        when {
            pcEmergencyStop -> "已暂停"
            pcHosts.isEmpty() -> "未配对主机"
            else -> buildString {
                append("已配对 ${pcHosts.size} 台")
                if (defaultPc != null) {
                    append(" · ${defaultPc.name}（${defaultPc.transportLabel}）")
                }
            }
        }
    }

    val sb = settings.selfBuild
    val selfBuildSummary = remember(sb) {
        if (!sb.enabled) {
            "已关闭 · 本机编译与更新"
        } else {
            buildString {
                append("已启用 · ${sb.targetAbis} · ${sb.variant}")
                append(if (sb.allowAgentBuild) " · 允许 Agent 编译" else " · 仅手动")
            }
        }
    }
    val wiretapEnabled by com.galiais.agent.engine.debug.DebugWiretap.enabledFlow.collectAsState()
    val debugSummary = remember(pcHosts.size, sshHosts.size, settings.debugHudEnabled, wiretapEnabled) {
        buildString {
            append("手机 · 机内 Linux")
            if (pcHosts.isNotEmpty()) append(" · ${pcHosts.size} 台电脑")
            if (sshHosts.isNotEmpty()) append(" · ${sshHosts.size} 台 SSH")
            if (settings.debugHudEnabled) append(" · HUD 已开")
            if (wiretapEnabled) append(" · 抓包中")
        }
    }

    val activeDesktopCount = remoteConnState.activeByEngine.size
    val desktopConnectSummary = remember(remoteConnState.activeByEngine, remoteConnState.endpoints) {
        when {
            activeDesktopCount > 0 -> {
                val activeNames = remoteConnState.activeByEngine.values
                    .mapNotNull { id -> remoteConnState.endpoints.firstOrNull { it.id == id }?.name }
                    .take(2)
                    .joinToString("、")
                "已连 $activeDesktopCount 台桌面" + if (activeNames.isNotBlank()) " · $activeNames" else ""
            }
            remoteConnState.endpoints.isNotEmpty() -> "已保存 ${remoteConnState.endpoints.size} 个桌面端点 · 扫码 / 同账号发现"
            else -> "扫码或同账号连接电脑版 Codex / Claude / Antigravity"
        }
    }
    val extensionsSummary = remember(extRegistry) {
        "指令 ${extRegistry.instructions.size} · MCP ${extRegistry.mcpServers.size} · 技能 ${extRegistry.skills.size} · 子代理 ${extRegistry.subagents.size} · 插件 ${extRegistry.plugins.size}"
    }
    val environmentSummary = remember(envConfig) {
        "变量 ${envConfig.vars.count { it.enabled }} · PATH +${envConfig.extraPaths.size} · 别名 ${envConfig.aliases.size} · Git · .env"
    }
    val sshSummary = remember(sshHosts.size, activeTunnels.size) {
        "已保存 ${sshHosts.size} 台主机" + if (activeTunnels.isNotEmpty()) " · ${activeTunnels.size} 条隧道运行中" else " · 终端 · 隧道 · SFTP · 多密钥"
    }

    Column(modifier.fillMaxSize().galiaisCanvasBackground()) {
        Row(
            modifier = Modifier.fillMaxWidth().height(if (D.material) 64.dp else 56.dp).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("设置", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = G.ink)
            Spacer(Modifier.weight(1f))
            IconButton(
                onClick = {
                    searching = !searching
                    if (!searching) searchQuery = ""
                },
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    if (searching) GaliaisIcons.Close else GaliaisIcons.Search,
                    contentDescription = if (searching) "关闭设置搜索" else "搜索设置",
                    tint = if (searching) G.accent else G.inkMuted,
                    modifier = Modifier.size(19.dp),
                )
            }
        }
        if (searching) {
            SearchBar(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = "搜索设置项…",
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            )
        }
        HeaderProgressSlot(runtime.busy)

        val activeScrollState = if (showingSearchResults) searchScrollState else settingsScrollState
        Column(
            modifier = Modifier
                .fillMaxSize()
                .solVerticalScrollFade(activeScrollState)
                .verticalScroll(activeScrollState)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(D.space(10.dp)),
        ) {
            if (showingSearchResults) {
                CrispCard(padding = PaddingValues(0.dp)) {
                    if (searchResults.isEmpty()) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text("未找到匹配「$searchQuery」的设置项", style = MaterialTheme.typography.bodyMedium, color = G.inkMuted)
                            SecondaryPillButton("清除搜索", onClick = { searchQuery = "" })
                        }
                    } else {
                        searchResults.forEachIndexed { index, entry ->
                            val subtitle = when (entry.route) {
                                "settings/runtime" -> runtimeSummary
                                "settings/general" -> generalSummary
                                "settings/theme" -> themeSummary(settings.theme)
                                "settings/island" -> islandSummary
                                "settings/agents" -> agentsSummary
                                "settings/clones" -> if (settings.agentProfiles.isEmpty()) "独立隔离配置与会话" else "已创建 ${settings.agentProfiles.size} 个克隆分身"
                                "settings/linux-envs" -> "共 ${settings.linuxEnvs.size} 个 Linux 环境"
                                "settings/remote" -> desktopConnectSummary
                                "settings/providers" -> providersSummary
                                "settings/usage" -> "请求用量、会话统计和估算费用"
                                "settings/extensions" -> extensionsSummary
                                "settings/superagent" -> formatSuperAgentPipelineSummary(settings, tickets.count { it.active })
                                "settings/env" -> environmentSummary
                                "settings/toolchains" -> tcSummary
                                "tab/ssh" -> sshSummary
                                "settings/workspace" -> workspaceSummary
                                "settings/mobileuse" -> mobileSummary
                                "settings/browser" -> browserSummary
                                "settings/computeruse" -> pcSummary
                                "settings/selfbuild" -> selfBuildSummary
                                "settings/debug" -> debugSummary
                                else -> "版本 ${BuildConfig.VERSION_NAME} · Fork ${BuildConfig.FORK_VERSION_NAME}"
                            }
                            val icon = when (entry.route) {
                                "settings/runtime", "settings/toolchains", "settings/selfbuild" -> GaliaisIcons.Cpu
                                "settings/theme" -> GaliaisIcons.Palette
                                "settings/island" -> GaliaisIcons.Sparkles
                                "settings/agents" -> GaliaisIcons.Sparkles
                                "settings/clones" -> GaliaisIcons.Copy
                                "settings/linux-envs" -> GaliaisIcons.Server
                                "settings/remote" -> GaliaisIcons.QrCode
                                "settings/providers" -> GaliaisIcons.Server
                                "settings/usage" -> GaliaisIcons.Activity
                                "settings/extensions" -> GaliaisIcons.Code
                                "settings/superagent" -> GaliaisIcons.GitBranch
                                "settings/env" -> GaliaisIcons.Wrench
                                "tab/ssh" -> GaliaisIcons.Terminal
                                "settings/workspace" -> GaliaisIcons.Layers
                                "settings/mobileuse" -> GaliaisIcons.Smartphone
                                "settings/browser" -> GaliaisIcons.Globe
                                "settings/computeruse" -> GaliaisIcons.Monitor
                                "settings/debug" -> GaliaisIcons.Wrench
                                "settings/about" -> GaliaisIcons.Info
                                else -> GaliaisIcons.Gear
                            }
                            val (iconTint, iconBg) = when (entry.route) {
                                "settings/general", "settings/agents", "settings/clones", "settings/linux-envs", "settings/env" -> G.accent to G.accentContainer
                                "settings/island" -> if (settings.dynamicIsland.enabled) G.accent to G.accentContainer else G.inkMuted to G.surfaceSubtle
                                "settings/remote" -> if (activeDesktopCount > 0) G.success to G.successTint else G.accent to G.accentContainer
                                "settings/theme", "settings/extensions", "settings/toolchains" -> G.artifact to G.artifactTint
                                "settings/providers", "tab/ssh" -> G.codex to G.codexTint
                                "settings/usage" -> G.success to G.successTint
                                "settings/mobileuse" -> if (mobileStatus.emergencyStopped) G.danger to G.dangerTint else if (mu.enabled) G.accent to G.accentContainer else G.inkMuted to G.surfaceSubtle
                                "settings/browser" -> if (bu.enabled) G.accent to G.accentContainer else G.inkMuted to G.surfaceSubtle
                                "settings/computeruse" -> if (pcEmergencyStop) G.danger to G.dangerTint else if (pcHosts.isNotEmpty()) G.accent to G.accentContainer else G.inkMuted to G.surfaceSubtle
                                "settings/selfbuild" -> if (sb.enabled) G.accent to G.accentContainer else G.inkMuted to G.surfaceSubtle
                                "settings/debug" -> if (settings.debugHudEnabled || wiretapEnabled) G.accent to G.accentContainer else G.codex to G.codexTint
                                else -> G.inkMuted to G.surfaceSubtle
                            }
                            SettingsNavRow(
                                icon = icon,
                                title = entry.title,
                                subtitle = "${entry.section} · $subtitle",
                                iconTint = iconTint,
                                iconBg = iconBg,
                                onClick = { onNavigate(entry.route) },
                            )
                            if (index < searchResults.lastIndex) Hairline(Modifier.padding(start = 66.dp))
                        }
                    }
                }
            } else {
                // 顶部紧凑运行环境状态卡（快捷启停，点整张卡进入运行环境详情页，去除下方重复入口）
                CrispCard(
                    onClick = { onNavigate("settings/runtime") },
                    padding = PaddingValues(D.space(14.dp)),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    "本地运行环境",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = G.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                RuntimeBadge(runtime)
                            }
                            Text(
                                runtimeSummary,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (runtime.state == "error") G.danger else G.inkMuted,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (runtime.busy || runtime.ready) {
                            if (hubDegraded) {
                                CompactActionButton("重启", primary = true, onClick = app.runtime::restart)
                            } else {
                                CompactActionButton("停止", onClick = app.runtime::stop, enabled = runtime.state != "stopping" && !runtime.maintenance)
                            }
                        } else {
                            CompactActionButton(
                                text = if (runtime.state == "error") "重试" else "启动",
                                primary = true,
                                onClick = app.runtime::start,
                                enabled = runtime.bound,
                            )
                        }
                        Icon(GaliaisIcons.ChevronRight, contentDescription = "查看运行环境详情", tint = G.inkSubtle, modifier = Modifier.size(18.dp))
                    }
                    if (runtime.busy) {
                        Spacer(Modifier.height(10.dp))
                        GaliaisProgressBar(thin = false, progress = runtime.progress)
                    }
                }

                SectionLabel("常规与个性化")
                CrispCard(padding = PaddingValues(0.dp)) {
                    SettingsNavRow(
                        icon = GaliaisIcons.Gear,
                        title = "常规",
                        subtitle = generalSummary,
                        iconTint = G.accent,
                        iconBg = G.accentContainer,
                        onClick = { onNavigate("settings/general") },
                    )
                    Hairline(Modifier.padding(start = 66.dp))
                    SettingsNavRow(
                        icon = GaliaisIcons.Palette,
                        title = "主题与外观",
                        subtitle = themeSummary(settings.theme),
                        iconTint = G.artifact,
                        iconBg = G.artifactTint,
                        onClick = { onNavigate("settings/theme") },
                    )
                    Hairline(Modifier.padding(start = 66.dp))
                    SettingsNavRow(
                        icon = GaliaisIcons.Sparkles,
                        title = "灵动岛与实况通知",
                        subtitle = islandSummary,
                        badge = if (settings.dynamicIsland.enabled) islandCaps.resolveBackend(settings.dynamicIsland).label else null,
                        iconTint = if (settings.dynamicIsland.enabled) G.accent else G.inkMuted,
                        iconBg = if (settings.dynamicIsland.enabled) G.accentContainer else G.surfaceSubtle,
                        onClick = { onNavigate("settings/island") },
                    )
                }

                SectionLabel("模型与 Agent")
                CrispCard(padding = PaddingValues(0.dp)) {
                    SettingsNavRow(
                        icon = GaliaisIcons.Sparkles,
                        title = "Agent 管理",
                        subtitle = agentsSummary,
                        badge = "${installedAgents.size}",
                        iconTint = G.accent,
                        iconBg = G.accentContainer,
                        onClick = { onNavigate("settings/agents") },
                    )
                    Hairline(Modifier.padding(start = 66.dp))
                    SettingsNavRow(
                        icon = GaliaisIcons.Copy,
                        title = "Agent 克隆分身",
                        subtitle = if (settings.agentProfiles.isEmpty()) "独立隔离配置与会话，支持跨环境复制" else "已创建 ${settings.agentProfiles.size} 个克隆分身",
                        badge = if (settings.agentProfiles.isNotEmpty()) "${settings.agentProfiles.size}" else null,
                        iconTint = G.accent,
                        iconBg = G.accentContainer,
                        onClick = { onNavigate("settings/clones") },
                    )
                    Hairline(Modifier.padding(start = 66.dp))
                    SettingsNavRow(
                        icon = GaliaisIcons.QrCode,
                        title = "连接电脑桌面端",
                        subtitle = desktopConnectSummary,
                        badge = if (activeDesktopCount > 0) "已连 $activeDesktopCount" else null,
                        iconTint = if (activeDesktopCount > 0) G.success else G.accent,
                        iconBg = if (activeDesktopCount > 0) G.successTint else G.accentContainer,
                        onClick = { onNavigate("settings/remote") },
                    )
                    Hairline(Modifier.padding(start = 66.dp))
                    SettingsNavRow(
                        icon = GaliaisIcons.Server,
                        title = "服务商",
                        subtitle = providersSummary,
                        badge = if (configuredProviders.isNotEmpty()) "${configuredProviders.size}" else null,
                        iconTint = G.codex,
                        iconBg = G.codexTint,
                        onClick = { onNavigate("settings/providers") },
                    )
                    Hairline(Modifier.padding(start = 66.dp))
                    SettingsNavRow(
                        icon = GaliaisIcons.Activity,
                        title = "用量中心",
                        subtitle = "请求用量、会话统计和估算费用",
                        iconTint = G.success,
                        iconBg = G.successTint,
                        onClick = { onNavigate("settings/usage") },
                    )
                    Hairline(Modifier.padding(start = 66.dp))
                    val extCount = extRegistry.totalCount
                    SettingsNavRow(
                        icon = GaliaisIcons.Code,
                        title = "资源库",
                        subtitle = extensionsSummary,
                        badge = if (extCount > 0) "$extCount" else null,
                        iconTint = G.artifact,
                        iconBg = G.artifactTint,
                        onClick = { onNavigate("settings/extensions") },
                    )
                    Hairline(Modifier.padding(start = 66.dp))
                    val activeTicketCount = tickets.count { it.active }
                    SettingsNavRow(
                        icon = GaliaisIcons.GitBranch,
                        title = "Super-Agent 编排",
                        subtitle = formatSuperAgentPipelineSummary(settings, activeTicketCount),
                        badge = if (activeTicketCount > 0) "$activeTicketCount" else null,
                        iconTint = if (activeTicketCount > 0) G.accent else G.inkMuted,
                        iconBg = if (activeTicketCount > 0) G.accentContainer else G.surfaceSubtle,
                        onClick = { onNavigate("settings/superagent") },
                    )
                }

                SectionLabel("协作与环境")
                CrispCard(padding = PaddingValues(0.dp)) {
                    SettingsNavRow(
                        icon = GaliaisIcons.Server,
                        title = "多 Linux 环境",
                        subtitle = "已管理 ${settings.linuxEnvs.size} 个发行版环境",
                        badge = if (settings.linuxEnvs.size > 1) "${settings.linuxEnvs.size}" else null,
                        iconTint = G.accent,
                        iconBg = G.accentContainer,
                        onClick = { onNavigate("settings/linux-envs") },
                    )
                    Hairline(Modifier.padding(start = 66.dp))
                    val enabledEnvCount = envConfig.vars.count { it.enabled }
                    SettingsNavRow(
                        icon = GaliaisIcons.Wrench,
                        title = "环境中心",
                        subtitle = environmentSummary,
                        badge = if (enabledEnvCount > 0) "$enabledEnvCount" else null,
                        iconTint = G.accent,
                        iconBg = G.accentContainer,
                        onClick = { onNavigate("settings/env") },
                    )
                    Hairline(Modifier.padding(start = 66.dp))
                    SettingsNavRow(
                        icon = GaliaisIcons.Cpu,
                        title = "工具链中心",
                        subtitle = tcSummary,
                        badge = if (readyToolchains.isNotEmpty()) "${readyToolchains.size} 已装" else null,
                        iconTint = G.artifact,
                        iconBg = G.artifactTint,
                        onClick = { onNavigate("settings/toolchains") },
                    )
                    Hairline(Modifier.padding(start = 66.dp))
                    SettingsNavRow(
                        icon = GaliaisIcons.Terminal,
                        title = "SSH 工作台",
                        subtitle = sshSummary,
                        badge = if (sshHosts.isNotEmpty()) "${sshHosts.size}" else null,
                        iconTint = G.codex,
                        iconBg = G.codexTint,
                        onClick = { onNavigate("tab/ssh") },
                    )
                    Hairline(Modifier.padding(start = 66.dp))
                    SettingsNavRow(
                        icon = GaliaisIcons.Layers,
                        title = "工作区与会话",
                        subtitle = workspaceSummary,
                        iconTint = G.inkMuted,
                        iconBg = G.surfaceSubtle,
                        onClick = { onNavigate("settings/workspace") },
                    )
                    Hairline(Modifier.padding(start = 66.dp))
                    SettingsNavRow(
                        icon = GaliaisIcons.Smartphone,
                        title = "手机操控",
                        subtitle = mobileSummary,
                        badge = when {
                            mobileStatus.emergencyStopped -> "急停"
                            mu.enabled && mobileStatus.activeBackend.id != "none" -> when (mobileStatus.activeBackend.id) {
                                "root" -> "Root"
                                "shizuku" -> "Shizuku"
                                else -> "无障碍"
                            }
                            else -> null
                        },
                        iconTint = if (mobileStatus.emergencyStopped) G.danger else if (mu.enabled) G.accent else G.inkMuted,
                        iconBg = if (mobileStatus.emergencyStopped) G.dangerTint else if (mu.enabled) G.accentContainer else G.surfaceSubtle,
                        onClick = { onNavigate("settings/mobileuse") },
                    )
                    Hairline(Modifier.padding(start = 66.dp))
                    SettingsNavRow(
                        icon = GaliaisIcons.Globe,
                        title = "浏览器使用",
                        subtitle = browserSummary,
                        badge = if (bu.enabled) "已开" else null,
                        iconTint = if (bu.enabled) G.accent else G.inkMuted,
                        iconBg = if (bu.enabled) G.accentContainer else G.surfaceSubtle,
                        onClick = { onNavigate("settings/browser") },
                    )
                    Hairline(Modifier.padding(start = 66.dp))
                    SettingsNavRow(
                        icon = GaliaisIcons.Monitor,
                        title = "电脑操控",
                        subtitle = pcSummary,
                        badge = when {
                            pcEmergencyStop -> "急停"
                            pcHosts.isNotEmpty() -> "${pcHosts.size} 台"
                            else -> null
                        },
                        iconTint = if (pcEmergencyStop) G.danger else if (pcHosts.isNotEmpty()) G.accent else G.inkMuted,
                        iconBg = if (pcEmergencyStop) G.dangerTint else if (pcHosts.isNotEmpty()) G.accentContainer else G.surfaceSubtle,
                        onClick = { onNavigate("settings/computeruse") },
                    )
                    Hairline(Modifier.padding(start = 66.dp))
                    SettingsNavRow(
                        icon = GaliaisIcons.Cpu,
                        title = "本机构建 APK",
                        subtitle = selfBuildSummary,
                        badge = if (sb.enabled) "已开" else null,
                        iconTint = if (sb.enabled) G.accent else G.inkMuted,
                        iconBg = if (sb.enabled) G.accentContainer else G.surfaceSubtle,
                        onClick = { onNavigate("settings/selfbuild") },
                    )
                    Hairline(Modifier.padding(start = 66.dp))
                    SettingsNavRow(
                        icon = GaliaisIcons.Wrench,
                        title = "调试工具箱",
                        subtitle = debugSummary,
                        badge = when {
                            wiretapEnabled -> "抓包中"
                            settings.debugHudEnabled -> "HUD"
                            else -> null
                        },
                        iconTint = if (settings.debugHudEnabled || wiretapEnabled) G.accent else G.codex,
                        iconBg = if (settings.debugHudEnabled || wiretapEnabled) G.accentContainer else G.codexTint,
                        onClick = { onNavigate("settings/debug") },
                    )
                }

                PluginSlotBannerColumn(
                    app = app,
                    slotName = "settings.section",
                    cwd = settings.defaultCwd,
                    onOpenSurface = { pid, sid -> openingPluginSurface = pid to sid },
                    onOpenPanel = { pid, art -> openingPluginPanel = pid to art },
                )

                SectionLabel("其他")
                CrispCard(padding = PaddingValues(0.dp)) {
                    SettingsNavRow(
                        icon = GaliaisIcons.Info,
                        title = "关于 Solbraid",
                        subtitle = "版本 ${BuildConfig.VERSION_NAME} · Fork ${BuildConfig.FORK_VERSION_NAME}",
                        iconTint = G.inkMuted,
                        iconBg = G.surfaceSubtle,
                        onClick = { onNavigate("settings/about") },
                    )
                }
            }

            Spacer(Modifier.height(20.dp + LocalFloatingNavBottomInset.current))
        }
    }
    PluginSlotOverlayHost(
        app = app,
        cwd = settings.defaultCwd,
        openingSurface = openingPluginSurface,
        openingPanel = openingPluginPanel,
        onOpenSurface = { openingPluginSurface = it },
        onOpenPanel = { openingPluginPanel = it },
    )
}
