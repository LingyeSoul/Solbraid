package com.galiais.agent.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.SshHostConfig
import com.galiais.agent.ui.ds.SolMotionTokens
import com.galiais.agent.ui.ds.computeSlidingIndicatorBoundsPx
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

private data class Tab(val label: String, val icon: ImageVector)
private val tabs: List<Tab>
    get() = listOf(
        Tab("会话", GaliaisIcons.Comments),
        Tab("SSH", GaliaisIcons.Terminal),
        Tab("文件", GaliaisIcons.Folders),
        Tab("设置", GaliaisIcons.Gear),
    )

/** 从文件页或欢迎卡片跳转到新建会话时携带的工作目录、可选引用文件与默认引擎。 */
data class PendingCreate(val cwd: String, val referenceFile: String? = null, val engine: EngineKind? = null)

/** 单窗口终端路由启动参数（避免 Android Dialog 独立窗口导致进终端闪白）。 */
private data class TerminalLaunchRequest(
    val cwd: String,
    val sshHost: SshHostConfig? = null,
    val initialSessionId: String? = null,
    val conversation: ConversationKey? = null,
    val linuxEnvId: String = com.galiais.agent.engine.DEFAULT_LINUX_ENV_ID,
    val onClosed: (() -> Unit)? = null,
)

@Composable
fun GaliaisApp(app: GaliaisApplication) {
    val settings by app.settings.state.collectAsState()
    if (settings.runtimeMode == null) {
        ModeSelectionScreen(app)
        return
    }
    if (!settings.agentSetupCompleted) {
        AgentSetupScreen(app)
        return
    }
    val navigation = rememberNavController()
    val snackbar = remember { SnackbarHostState() }
    val tabStateHolder = rememberSaveableStateHolder()
    LaunchedEffect(Unit) {
        app.conversations.messages.collectLatest { text ->
            snackbar.currentSnackbarData?.dismiss()
            val showJob = launch { snackbar.showSnackbar(text, duration = SnackbarDuration.Indefinite) }
            val holdMs = if (text.contains("失败") || text.contains("异常") || text.contains("错误") || text.length > 28) 3800L else 2400L
            try {
                delay(holdMs)
            } finally {
                snackbar.currentSnackbarData?.dismiss()
                showJob.cancel()
            }
        }
    }
    fun safeNavigate(route: String) {
        navigation.navigate(route) { launchSingleTop = true }
    }
    fun safePopBack() {
        if (navigation.previousBackStackEntry != null) navigation.popBackStack()
    }
    val activeCodePalette = D.code
    val activeRenderMath = settings.renderMathFormulas
    val latestCodePalette by rememberUpdatedState(activeCodePalette)
    val latestRenderMath by rememberUpdatedState(activeRenderMath)
    DisposableEffect(app.conversations) {
        app.conversations.timelinePrewarmHook = { key, items, turnDurations, running ->
            val firstVisible = ChatTimelinePrepCache.computeFirstVisibleIndex(items)
            val slice = if (firstVisible == 0) items else items.subList(firstVisible, items.size)
            ChatTimelinePrepCache.prepare(
                key = key,
                slice = slice,
                turnDurations = turnDurations,
                running = running,
                renderMath = latestRenderMath,
                codePalette = latestCodePalette,
            )
        }
        onDispose {
            app.conversations.timelinePrewarmHook = null
        }
    }
    val openConversation: (ConversationKey) -> Unit = { key ->
        traceChatEntry("ChatEntry.openClick") {
            // 触发跳转的同时立即开始拉取历史并后台预热轮次分组与尾屏 AST/语法高亮，与 260ms 转场并行完成。
            if (app.runtime.snapshot.value.ready) app.conversations.open(key)
            ChatTimelinePrepCache.prewarmFromState(
                key = key,
                state = app.conversations.state(key),
                renderMath = activeRenderMath,
                codePalette = activeCodePalette,
            )
            val route = "chat/${key.route}"
            val currentEntry = navigation.currentBackStackEntry
            val currentKey = currentEntry?.takeIf { it.destination.route == "chat/{engine}/{id}" }?.arguments?.let { args ->
                val engine = args.getString("engine")
                val id = args.getString("id")
                if (engine != null && id != null) ConversationKey(EngineKind.of(engine), ConversationKey.decodeRouteId(id)) else null
            }
            if (currentKey != key && !navigation.popBackStack(route, inclusive = false)) {
                val currentParent = currentKey?.let { app.conversations.state(it)?.summary?.parent }
                val targetParent = app.conversations.state(key)?.summary?.parent
                navigation.navigate(route) {
                    launchSingleTop = true
                    // 子→父（父页不在栈中）或兄弟切换替换当前页，父→子则保留父页。
                    if (currentParent != null && (key == currentParent || targetParent == currentParent)) {
                        popUpTo(currentEntry.destination.id) { inclusive = true }
                    }
                }
            }
        }
    }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val pendingSharedUris by app.fileManager.pendingSharedUris.collectAsState()
    LaunchedEffect(pendingSharedUris) {
        if (pendingSharedUris.isNotEmpty()) {
            tab = 2
            if (navigation.currentBackStackEntry?.destination?.route != "home") {
                navigation.popBackStack("home", inclusive = false)
            }
        }
    }
    val pendingOpenConv by app.conversations.pendingOpenConversation.collectAsState()
    LaunchedEffect(pendingOpenConv) {
        val target = pendingOpenConv ?: return@LaunchedEffect
        app.conversations.consumePendingOpenConversation(target)
        tab = 0
        openConversation(target)
    }
    val pendingProviderImport by app.conversations.pendingProviderImport.collectAsState()
    LaunchedEffect(pendingProviderImport) {
        if (pendingProviderImport != null && navigation.currentBackStackEntry?.destination?.route != "settings/providers") {
            safeNavigate("settings/providers")
        }
    }
    val hostPlugins by app.extensions.hostPlugins.collectAsState()
    val navTabSlots = remember(hostPlugins) { app.extensions.activePluginUiSlots("nav.tab").take(2) }
    val extraNavLabels = remember(navTabSlots) { navTabSlots.map { it.label.take(4) } }
    LaunchedEffect(navTabSlots.size) {
        if (tab >= 4 + navTabSlots.size) tab = 0
    }
    var pendingCreate by remember { mutableStateOf<PendingCreate?>(null) }
    var pendingAddProject by remember { mutableStateOf(false) }
    var pendingBrowseDir by remember { mutableStateOf<String?>(null) }
    var pendingFileReveal by remember { mutableStateOf<FileRevealRequest?>(null) }
    var terminalRequest by remember { mutableStateOf<TerminalLaunchRequest?>(null) }
    val openTerminal: (cwd: String, sshHost: SshHostConfig?, initialSessionId: String?, onClosed: (() -> Unit)?) -> Unit = { cwd, sshHost, sessionId, onClosed ->
        terminalRequest = TerminalLaunchRequest(cwd, sshHost, sessionId, onClosed = onClosed)
        safeNavigate("terminal")
    }
    val openEnvTerminal: (String) -> Unit = { envId ->
        val env = app.linuxEnvs.getEnv(envId)
        val envCwd = "/home/${env.tuning.defaultUser}/workspace"
        terminalRequest = TerminalLaunchRequest(cwd = envCwd, linuxEnvId = envId)
        safeNavigate("terminal")
    }

    val navBackStackEntry by navigation.currentBackStackEntryAsState()
    val currentLogicalRoute = remember(navBackStackEntry?.destination?.route, tab) {
        val raw = navBackStackEntry?.destination?.route ?: "home"
        when {
            raw == "home" -> when (tab) {
                0 -> "home"
                1 -> "ssh"
                2 -> "files"
                3 -> "settings"
                else -> "nav.tab"
            }
            raw.startsWith("chat/") -> "chat"
            raw == "terminal" -> "terminal"
            raw.startsWith("plugin/") -> "plugin"
            raw.startsWith("settings/") -> "settings"
            else -> raw
        }
    }
    val openPluginFullPage: (String, String) -> Unit = { pid, sid ->
        val ep = java.net.URLEncoder.encode(pid, "UTF-8").replace("+", "%20")
        val es = java.net.URLEncoder.encode(sid, "UTF-8").replace("+", "%20")
        safeNavigate("plugin/$ep/$es")
    }

    val bottomChromeInset = when (currentLogicalRoute) {
        "home", "ssh", "files", "settings", "nav.tab" -> 78.dp
        "chat" -> 96.dp
        else -> 0.dp
    }
    LaunchedEffect(currentLogicalRoute, tab) {
        SmartRefreshRateController.boostInteractive()
    }

    CompositionLocalProvider(
        LocalRenderPrefs provides settings,
        LocalPluginNavigator provides openPluginFullPage,
        LocalBottomChromeInset provides bottomChromeInset,
    ) {
    InWindowPopoverHost(Modifier.fillMaxSize().background(G.canvas)) {
        NavHost(
            navController = navigation,
            startDestination = "home",
            modifier = Modifier.fillMaxSize().background(G.canvas),
            enterTransition = { GaliaisMotion.navEnter },
            exitTransition = { GaliaisMotion.navExit },
            popEnterTransition = { GaliaisMotion.navPopEnter },
            popExitTransition = { GaliaisMotion.navPopExit },
        ) {
            composable("home") {
                BackHandler(enabled = tab != 0) { tab = 0 }
                val isFloatingNav = D.navBarStyle !in setOf("m3_expressive", "editorial_bar")
                val density = LocalDensity.current
                var floatingBarHeightDp by remember { mutableStateOf(82.dp) }
                if (isFloatingNav) {
                    // 悬浮式底栏：去除外围不透明裁切，让主内容区铺满整屏并穿透滚动至半透明悬浮底栏下方
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(G.canvas)
                            .galiaisCanvasBackground(),
                    ) {
                        CompositionLocalProvider(LocalFloatingNavBottomInset provides floatingBarHeightDp) {
                            val modifier = Modifier.fillMaxSize().statusBarsPadding()
                            KeepAliveTabHost(
                                activeTab = tab,
                                tabCount = 4 + navTabSlots.size,
                                modifier = Modifier.fillMaxSize(),
                            ) { currentTab ->
                                tabStateHolder.SaveableStateProvider(currentTab) {
                                    when (currentTab) {
                                        0 -> PluginPageTakeoverHost(app = app, replaceSlotName = "home.replace", cwd = settings.defaultCwd, modifier = modifier) {
                                            ConversationListScreen(
                                                app = app,
                                                modifier = modifier,
                                                open = openConversation,
                                                pendingCreate = pendingCreate,
                                                onConsumePendingCreate = { pendingCreate = null },
                                                pendingAddProject = pendingAddProject,
                                                onConsumePendingAddProject = { pendingAddProject = false },
                                                onOpenDirectory = { dir -> pendingBrowseDir = dir; tab = 2 },
                                            )
                                        }
                                        1 -> PluginPageTakeoverHost(app = app, replaceSlotName = "ssh.replace", cwd = settings.defaultCwd, modifier = modifier) {
                                            SshScreen(
                                                app = app,
                                                modifier = modifier,
                                                onOpenEnvironmentHub = { safeNavigate("settings/env") },
                                                onOpenTerminal = { dir, host -> openTerminal(dir, host, null, null) },
                                                onOpenTerminalSession = { sid -> openTerminal(settings.defaultCwd, null, sid, null) },
                                                onNavigateAgent = { id -> safeNavigate("agent/${java.net.URLEncoder.encode(id, "UTF-8").replace("+", "%20")}") },
                                                onOpenComputerUse = { safeNavigate("settings/computeruse") },
                                            )
                                        }
                                        2 -> PluginPageTakeoverHost(app = app, replaceSlotName = "files.replace", cwd = settings.defaultCwd, modifier = modifier) {
                                            FilesScreen(
                                                app = app,
                                                modifier = modifier,
                                                requestedPath = pendingBrowseDir,
                                                requestedFile = pendingFileReveal,
                                                onConsumeRequestedFile = { pendingFileReveal = null },
                                                onConsumeRequestedPath = { pendingBrowseDir = null },
                                                onOpenSsh = { tab = 1 },
                                                onOpenTerminal = { dir, onClosed -> openTerminal(dir, null, null, onClosed) },
                                                onUseDirectory = { cwd ->
                                                    app.settings.addProject(cwd)
                                                    app.settings.setDefaultCwd(cwd)
                                                    app.conversations.notify("已添加到项目并设为默认目录：$cwd")
                                                    tab = 0
                                                },
                                                onReferenceFile = { cwd, file ->
                                                    app.settings.addProject(cwd)
                                                    app.settings.setDefaultCwd(cwd)
                                                    pendingCreate = PendingCreate(cwd, file)
                                                    tab = 0
                                                },
                                            )
                                        }
                                        3 -> PluginPageTakeoverHost(app = app, replaceSlotName = "settings.replace", cwd = settings.defaultCwd, modifier = modifier) {
                                            SettingsScreen(
                                                app = app,
                                                modifier = modifier,
                                                onNavigate = { route ->
                                                    if (route == "tab/ssh") tab = 1
                                                    else safeNavigate(route)
                                                },
                                            )
                                        }
                                        else -> {
                                            val dynSlot = navTabSlots.getOrNull(currentTab - 4)
                                            if (dynSlot != null) {
                                                PluginFullTabScreen(
                                                    app = app,
                                                    slot = dynSlot,
                                                    cwd = settings.defaultCwd,
                                                    modifier = modifier,
                                                )
                                            } else {
                                                SettingsScreen(
                                                    app = app,
                                                    modifier = modifier,
                                                    onNavigate = { route ->
                                                        if (route == "tab/ssh") tab = 1
                                                        else safeNavigate(route)
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = floatingBarHeightDp + 6.dp),
                        ) {
                            GaliaisSnackbarHost(snackbar)
                        }
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .onSizeChanged { size ->
                                    val measured = with(density) { size.height.toDp() }
                                    if (measured > 0.dp && measured != floatingBarHeightDp) floatingBarHeightDp = measured
                                },
                        ) {
                            GaliaisBottomBar(
                                selectedIndex = tab,
                                onSelect = { tab = it },
                                onQuickCreate = {
                                    pendingAddProject = true
                                    tab = 0
                                },
                                extraTabLabels = extraNavLabels,
                            )
                        }
                    }
                } else {
                    Scaffold(
                        containerColor = Color.Transparent,
                        modifier = Modifier.fillMaxSize().background(G.canvas).galiaisCanvasBackground(),
                        snackbarHost = { GaliaisSnackbarHost(snackbar) },
                        bottomBar = {
                            GaliaisBottomBar(
                                selectedIndex = tab,
                                onSelect = { tab = it },
                                onQuickCreate = {
                                    pendingAddProject = true
                                    tab = 0
                                },
                                extraTabLabels = extraNavLabels,
                            )
                        },
                    ) { padding ->
                        val modifier = Modifier.padding(padding)
                        KeepAliveTabHost(
                            activeTab = tab,
                            tabCount = 4 + navTabSlots.size,
                            modifier = Modifier.fillMaxSize(),
                        ) { currentTab ->
                            tabStateHolder.SaveableStateProvider(currentTab) {
                                when (currentTab) {
                                    0 -> PluginPageTakeoverHost(app = app, replaceSlotName = "home.replace", cwd = settings.defaultCwd, modifier = modifier) {
                                        ConversationListScreen(
                                            app = app,
                                            modifier = modifier,
                                            open = openConversation,
                                            pendingCreate = pendingCreate,
                                            onConsumePendingCreate = { pendingCreate = null },
                                            pendingAddProject = pendingAddProject,
                                            onConsumePendingAddProject = { pendingAddProject = false },
                                            onOpenDirectory = { dir -> pendingBrowseDir = dir; tab = 2 },
                                            onOpenSuperAgentSettings = { safeNavigate("settings/superagent") },
                                        )
                                    }
                                    1 -> PluginPageTakeoverHost(app = app, replaceSlotName = "ssh.replace", cwd = settings.defaultCwd, modifier = modifier) {
                                        SshScreen(
                                            app = app,
                                            modifier = modifier,
                                            onOpenEnvironmentHub = { safeNavigate("settings/env") },
                                            onOpenTerminal = { dir, host -> openTerminal(dir, host, null, null) },
                                            onOpenTerminalSession = { sid -> openTerminal(settings.defaultCwd, null, sid, null) },
                                            onNavigateAgent = { id -> safeNavigate("agent/${java.net.URLEncoder.encode(id, "UTF-8").replace("+", "%20")}") },
                                            onOpenComputerUse = { safeNavigate("settings/computeruse") },
                                        )
                                    }
                                    2 -> PluginPageTakeoverHost(app = app, replaceSlotName = "files.replace", cwd = settings.defaultCwd, modifier = modifier) {
                                        FilesScreen(
                                            app = app,
                                            modifier = modifier,
                                            requestedPath = pendingBrowseDir,
                                            requestedFile = pendingFileReveal,
                                            onConsumeRequestedFile = { pendingFileReveal = null },
                                            onConsumeRequestedPath = { pendingBrowseDir = null },
                                            onOpenSsh = { tab = 1 },
                                            onOpenTerminal = { dir, onClosed -> openTerminal(dir, null, null, onClosed) },
                                            onUseDirectory = { cwd ->
                                                app.settings.addProject(cwd)
                                                app.settings.setDefaultCwd(cwd)
                                                app.conversations.notify("已添加到项目并设为默认目录：$cwd")
                                                tab = 0
                                            },
                                            onReferenceFile = { cwd, file ->
                                                app.settings.addProject(cwd)
                                                app.settings.setDefaultCwd(cwd)
                                                pendingCreate = PendingCreate(cwd, file)
                                                tab = 0
                                            },
                                        )
                                    }
                                    3 -> PluginPageTakeoverHost(app = app, replaceSlotName = "settings.replace", cwd = settings.defaultCwd, modifier = modifier) {
                                        SettingsScreen(
                                            app = app,
                                            modifier = modifier,
                                            onNavigate = { route ->
                                                if (route == "tab/ssh") tab = 1
                                                else safeNavigate(route)
                                            },
                                        )
                                    }
                                    else -> {
                                        val dynSlot = navTabSlots.getOrNull(currentTab - 4)
                                        if (dynSlot != null) {
                                            PluginFullTabScreen(
                                                app = app,
                                                slot = dynSlot,
                                                cwd = settings.defaultCwd,
                                                modifier = modifier,
                                            )
                                        } else {
                                            SettingsScreen(
                                                app = app,
                                                modifier = modifier,
                                                onNavigate = { route ->
                                                    if (route == "tab/ssh") tab = 1
                                                    else safeNavigate(route)
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            composable("agent/{id}", arguments = listOf(navArgument("id") { type = NavType.StringType })) { entry ->
                val id = ConversationKey.decodeRouteId(entry.arguments!!.getString("id")!!)
                when (id) {
                    "codex" -> CodexSettingsScreen(
                        app, snackbar,
                        onBack = ::safePopBack,
                        onOpenProviders = { safeNavigate("settings/providers") },
                        onOpenExtensions = { safeNavigate("settings/extensions") },
                    )
                    "claude" -> ClaudeSettingsScreen(
                        app, snackbar,
                        onBack = ::safePopBack,
                        onOpenProviders = { safeNavigate("settings/providers") },
                        onOpenExtensions = { safeNavigate("settings/extensions") },
                    )
                    else -> UniversalAgentDetailScreen(
                        app = app,
                        agentId = id,
                        snackbar = snackbar,
                        onBack = ::safePopBack,
                        onOpenProviders = { safeNavigate("settings/providers") },
                        onOpenExtensions = { safeNavigate("settings/extensions") },
                    )
                }
            }
            composable("settings/agents") {
                AgentsScreen(
                    app = app,
                    modifier = Modifier.fillMaxSize(),
                    snackbar = snackbar,
                    onOpenAgent = { id -> safeNavigate("agent/${java.net.URLEncoder.encode(id, "UTF-8").replace("+", "%20")}") },
                    onOpenDesktopConnect = { safeNavigate("settings/remote") },
                    onBack = ::safePopBack,
                )
            }
            composable("settings/clones") {
                AgentCloneStudioScreen(
                    app = app,
                    snackbar = snackbar,
                    onBack = ::safePopBack,
                    onOpenConversation = openConversation,
                    onOpenLinuxEnvs = { safeNavigate("settings/linux-envs") },
                )
            }
            composable("settings/linux-envs") {
                LinuxEnvManagerScreen(
                    app = app,
                    snackbar = snackbar,
                    onBack = ::safePopBack,
                    onOpenDetail = { id -> safeNavigate("settings/linux-envs/$id") },
                    onOpenEnvTerminal = openEnvTerminal,
                    onOpenAgentClones = { safeNavigate("settings/clones") },
                )
            }
            composable("settings/linux-envs/{envId}", arguments = listOf(navArgument("envId") { type = NavType.StringType })) { entry ->
                val envId = entry.arguments?.getString("envId") ?: com.galiais.agent.engine.DEFAULT_LINUX_ENV_ID
                LinuxEnvDetailScreen(
                    app = app,
                    envId = envId,
                    snackbar = snackbar,
                    onBack = ::safePopBack,
                    onOpenEnvTerminal = openEnvTerminal,
                )
            }
            composable("settings/remote") {
                DesktopConnectScreen(
                    app = app,
                    snackbar = snackbar,
                    onBack = ::safePopBack,
                    onNavigateAgent = { id -> safeNavigate("agent/${java.net.URLEncoder.encode(id, "UTF-8").replace("+", "%20")}") },
                    onOpenComputerUse = { safeNavigate("settings/computeruse") },
                )
            }
            composable("settings/general") { GeneralSettingsScreen(app, snackbar, onBack = ::safePopBack) }
            composable("settings/island") { DynamicIslandSettingsScreen(app, snackbar, onBack = ::safePopBack) }
            composable("settings/env") { EnvironmentHubScreen(app, snackbar, onBack = ::safePopBack) }
            composable("settings/theme") { ThemeSettingsScreen(app, snackbar, onBack = ::safePopBack) }
            composable("settings/providers") { ProvidersSettingsScreen(app, snackbar, onBack = ::safePopBack) }
            composable("settings/usage") {
                UsageScreen(
                    app = app,
                    snackbar = snackbar,
                    onBack = ::safePopBack,
                    onOpenConversation = openConversation,
                )
            }
            composable("settings/extensions") { ExtensionsScreen(app, snackbar, onBack = ::safePopBack) }
            composable("settings/superagent") {
                SuperAgentSettingsScreen(
                    app = app,
                    snackbar = snackbar,
                    onBack = ::safePopBack,
                    onOpenConversation = openConversation,
                )
            }
            composable("settings/codex") {
                CodexSettingsScreen(
                    app, snackbar,
                    onBack = ::safePopBack,
                    onOpenProviders = { safeNavigate("settings/providers") },
                    onOpenExtensions = { safeNavigate("settings/extensions") },
                )
            }
            composable("settings/claude") {
                ClaudeSettingsScreen(
                    app, snackbar,
                    onBack = ::safePopBack,
                    onOpenProviders = { safeNavigate("settings/providers") },
                    onOpenExtensions = { safeNavigate("settings/extensions") },
                )
            }
            composable("settings/workspace") { WorkspaceSettingsScreen(app, snackbar, onBack = ::safePopBack) }
            composable("settings/mobileuse") { MobileUseSettingsScreen(app, snackbar, onBack = ::safePopBack) }
            composable("settings/browser") { SettingsBrowserScreen(app, snackbar, onBack = ::safePopBack) }
            composable("settings/computeruse") { ComputerUseScreen(app, snackbar, onBack = ::safePopBack) }
            composable("settings/toolchains") { ToolchainStudioScreen(app, snackbar, onBack = ::safePopBack) }
            composable("settings/runtime") {
                RuntimeSettingsScreen(
                    app = app,
                    snackbar = snackbar,
                    onBack = ::safePopBack,
                    onOpenLinuxEnvs = { safeNavigate("settings/linux-envs") },
                )
            }
            composable("settings/selfbuild") { SelfBuildSettingsScreen(app, snackbar, onBack = ::safePopBack) }
            composable("settings/debug") {
                DebugToolboxScreen(
                    app = app,
                    snackbar = snackbar,
                    onBack = ::safePopBack,
                    onOpenTerminal = { cwd, ssh -> openTerminal(cwd, ssh, null, null) },
                    onNavigate = { route ->
                        if (route == "tab/ssh") {
                            tab = 1
                            navigation.popBackStack("home", inclusive = false)
                        } else {
                            safeNavigate(route)
                        }
                    },
                )
            }
            composable("settings/about") {
                AboutSettingsScreen(
                    snackbar = snackbar,
                    onNavigate = ::safeNavigate,
                    onBack = ::safePopBack,
                )
            }
            composable("settings/about/agreement") { UserAgreementScreen(snackbar = snackbar, onBack = ::safePopBack) }
            composable("settings/about/licenses") { OpenSourceLicensesScreen(snackbar = snackbar, onBack = ::safePopBack) }

            composable("terminal") {
                val req = terminalRequest
                Box(Modifier.fillMaxSize()) {
                    TerminalSheet(
                        app = app,
                        cwd = req?.cwd ?: settings.defaultCwd,
                        sshHost = req?.sshHost,
                        initialSessionId = req?.initialSessionId,
                        conversation = req?.conversation,
                        initialLinuxEnvId = req?.linuxEnvId ?: com.galiais.agent.engine.DEFAULT_LINUX_ENV_ID,
                        onDismiss = {
                            req?.onClosed?.invoke()
                            safePopBack()
                        },
                    )
                    Box(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 48.dp)) {
                        GaliaisSnackbarHost(snackbar)
                    }
                }
            }

            composable(
                route = "plugin/{pluginId}/{surfaceId}",
                arguments = listOf(
                    navArgument("pluginId") { type = NavType.StringType },
                    navArgument("surfaceId") { type = NavType.StringType },
                ),
            ) { entry ->
                val pid = ConversationKey.decodeRouteId(entry.arguments!!.getString("pluginId")!!)
                val sid = ConversationKey.decodeRouteId(entry.arguments!!.getString("surfaceId")!!)
                PluginFullPageRouteScreen(
                    app = app,
                    pluginId = pid,
                    surfaceId = sid,
                    cwd = settings.defaultCwd,
                    onBack = ::safePopBack,
                )
            }

            composable(
                route = "chat/{engine}/{id}",
                arguments = listOf(navArgument("engine") { type = NavType.StringType }, navArgument("id") { type = NavType.StringType }),
                enterTransition = {
                    if (initialState.destination.route?.startsWith("chat/") == true) EnterTransition.None
                    else GaliaisMotion.navEnter
                },
                exitTransition = {
                    if (targetState.destination.route?.startsWith("chat/") == true) ExitTransition.None
                    else GaliaisMotion.navExit
                },
                popEnterTransition = {
                    if (initialState.destination.route?.startsWith("chat/") == true) EnterTransition.None
                    else GaliaisMotion.navPopEnter
                },
                popExitTransition = {
                    if (targetState.destination.route?.startsWith("chat/") == true) ExitTransition.None
                    else GaliaisMotion.navPopExit
                },
            ) { entry ->
                val key = ConversationKey(
                    EngineKind.of(entry.arguments!!.getString("engine")!!),
                    ConversationKey.decodeRouteId(entry.arguments!!.getString("id")!!),
                )
                val navTransitionSettled by remember(transition) {
                    derivedStateOf { !transition.isRunning && transition.currentState == transition.targetState }
                }
                PluginPageTakeoverHost(
                    app = app,
                    replaceSlotName = "chat.replace",
                    cwd = app.conversations.state(key)?.summary?.cwd ?: settings.defaultCwd,
                    onBack = ::safePopBack,
                ) {
                    ChatScreen(
                        app = app,
                        key = key,
                        snackbar = snackbar,
                        onBack = ::safePopBack,
                        onOpenConversation = openConversation,
                        navTransitionSettled = navTransitionSettled,
                        onReplaceConversation = { nextKey ->
                            if (navigation.currentBackStackEntry == entry) {
                                navigation.navigate("chat/${nextKey.route}") {
                                    popUpTo(entry.destination.id) { inclusive = true }
                                }
                            }
                        },
                        onRevealFile = { target ->
                            pendingBrowseDir = null
                            pendingFileReveal = target
                            tab = 2
                            navigation.popBackStack("home", inclusive = false)
                        },
                        onOpenDirectory = { dir ->
                            pendingFileReveal = null
                            pendingBrowseDir = dir
                            tab = 2
                            navigation.popBackStack("home", inclusive = false)
                        },
                        onOpenNativeTui = { tuiCwd, onClosed ->
                            terminalRequest = TerminalLaunchRequest(
                                cwd = tuiCwd,
                                conversation = key,
                                onClosed = onClosed,
                            )
                            safeNavigate("terminal")
                        },
                        onOpenSuperAgentSettings = { safeNavigate("settings/superagent") },
                    )
                }
            }
        }
        // 方案 A：全局自由定位 / 可拖拽悬浮层（无插件注册时零节点、零触摸拦截）
        PluginGlobalOverlayLayer(
            app = app,
            currentRoute = currentLogicalRoute,
            cwd = settings.defaultCwd,
        )
        val pendingSelfBuild by app.mobileUse.pendingSelfBuildInstall.collectAsState()
        pendingSelfBuild?.takeIf {
            it.phase == com.galiais.agent.engine.mobile.DeferredInstallPhase.WAITING_FOR_IDLE ||
                it.phase == com.galiais.agent.engine.mobile.DeferredInstallPhase.SETTLING
        }?.let { pending ->
            val settling = pending.phase == com.galiais.agent.engine.mobile.DeferredInstallPhase.SETTLING
            Surface(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .fillMaxWidth(),
                shape = D.shape(14.dp),
                color = G.surfaceElevated,
                border = BorderStroke(0.85.dp, G.accent.copy(alpha = 0.45f)),
                shadowElevation = 0.dp,
                tonalElevation = 0.dp,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        GaliaisIcons.Download,
                        contentDescription = null,
                        tint = G.accent,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        when {
                            settling && pending.requireConfirmation -> "回复已结束，即将弹出安装确认…"
                            settling -> "回复已结束，即将自动安装并重启…"
                            pending.requireConfirmation -> "新版本 APK 已就绪，回复结束后确认安装"
                            else -> "新版本 APK 已就绪，回复结束后自动安装"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = G.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (!settling) {
                        CompactActionButton(text = "立即安装", tonal = true, onClick = { app.mobileUse.triggerPendingSelfBuildInstallNow(pending.id) })
                    }
                    CompactActionButton(text = "取消", onClick = { app.mobileUse.cancelPendingSelfBuildInstall("已取消待执行的自动安装", pending.id) })
                }
            }
        }
        val mobileApproval by app.mobileUse.pendingApproval.collectAsState()
        mobileApproval?.let { request ->
            val isSelfBuildInstall = request.action == com.galiais.agent.engine.mobile.SELF_BUILD_INSTALL_APPROVAL_ACTION
            val isSelfBuildRollback = request.action == "回滚应用"
            GaliaisAlertDialog(
                title = when {
                    isSelfBuildInstall -> "安装自编译 APK"
                    isSelfBuildRollback -> "回滚应用版本"
                    else -> "确认手机操作"
                },
                confirmText = when {
                    isSelfBuildInstall -> "立即安装并重启"
                    isSelfBuildRollback -> "确认回滚"
                    else -> "允许本次"
                },
                dismissText = if (isSelfBuildInstall) "暂不安装" else "拒绝",
                onConfirm = { app.mobileUse.resolveApproval(request.id, true) },
                onDismissRequest = { app.mobileUse.resolveApproval(request.id, false) },
            ) {
                Text("${request.action} · ${request.packageName}", color = G.ink, fontWeight = FontWeight.Medium)
                Text(request.details, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                Text(
                    when {
                        isSelfBuildInstall -> "确认后校验签名并安装重启；暂不安装将保留 APK。"
                        isSelfBuildRollback -> "确认后将恢复上一稳定版本并重启应用。"
                        request.returnToApp -> "确认后请在 30 秒内返回目标应用，仅本次有效。"
                        else -> "仅本次操作有效。"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = G.inkSubtle,
                )
            }
        }
        val pcApproval by app.computerUse.pendingApproval.collectAsState()
        pcApproval?.let { req ->
            GaliaisAlertDialog(
                title = "确认高危电脑操作",
                confirmText = "允许本次",
                dismissText = "拒绝",
                onConfirm = { app.computerUse.resolveApproval(req.id, true) },
                onDismissRequest = { app.computerUse.resolveApproval(req.id, false) },
            ) {
                Text("${req.hostName} · ${req.action}${if (req.subAction.isNotBlank()) ".${req.subAction}" else ""}", color = G.ink, fontWeight = FontWeight.SemiBold)
                Text(req.reason, style = MaterialTheme.typography.bodySmall, color = G.danger)
                if (req.summary.isNotBlank()) {
                    Text(req.summary, fontFamily = Mono, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                }
                Text("仅本次操作有效，60 秒无响应自动拒绝。", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle)
            }
        }
        val browserUi by app.browserUse.uiState.collectAsState()
        val browserApproval by app.browserUse.pendingApproval.collectAsState()
        if (browserUi.visible) {
            BrowserSheet(
                app = app,
                uiState = browserUi,
                approval = browserApproval?.takeIf { it.sessionId == browserUi.sessionId },
                onDismiss = { app.browserUse.hideBrowser() },
            )
        }
        if (!browserUi.visible) browserApproval?.let { req ->
            GaliaisAlertDialog(
                title = "确认浏览器操作",
                confirmText = "允许本次",
                dismissText = "拒绝",
                onConfirm = { app.browserUse.resolveApproval(req.id, true) },
                onDismissRequest = { app.browserUse.resolveApproval(req.id, false) },
            ) {
                Text("${req.action} · ${req.host}", color = G.ink, fontWeight = FontWeight.SemiBold)
                if (req.details.isNotBlank()) {
                    Text(req.details, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                }
                Text("仅本次操作有效。", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle)
            }
        }
        // 全局 SSH 交互式主机指纹确认（TOFU/MITM）与 2FA/OTP/密码质询弹窗
        SshPromptDialogHost(app.envSsh.nativeSsh)
        if (settings.debugHudEnabled) {
            DebugHudOverlay(
                app = app,
                onOpenDebugToolbox = { safeNavigate("settings/debug") },
                modifier = Modifier.align(Alignment.TopEnd),
            )
        }
    }
    }
}

/** 5 种模块化底部导航栏：全部采用零子组合 GPU 滑动指示器 + 图标/文字色彩同步渐变 + 无涟漪误闪，切换丝滑连贯。 */
@Composable
fun GaliaisBottomBar(
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    onQuickCreate: (() -> Unit)? = null,
    previewOnly: Boolean = false,
    extraTabLabels: List<String> = emptyList(),
) {
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberSolbraidHaptics()
    val allTabs = remember(extraTabLabels) {
        if (extraTabLabels.isEmpty()) tabs
        else tabs + extraTabLabels.map { Tab(it, GaliaisIcons.Sparkles) }
    }
    val navPadMod = if (previewOnly) Modifier else Modifier.navigationBarsPadding()
    val safeIndex = selectedIndex.coerceIn(0, allTabs.lastIndex)
    val animatedIndexState = animateFloatAsState(
        targetValue = safeIndex.toFloat(),
        animationSpec = if (reducedMotion) tween(0) else spring(dampingRatio = 0.90f, stiffness = 740f),
        label = "navSlideIdx",
    )
    val colorDur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)

    when (d.navBarStyle) {
        "m3_expressive" -> {
            val container = if (d.material) MaterialTheme.colorScheme.surfaceContainer else g.surfaceFilled
            val topShape = RoundedCornerShape(topStart = d.radius(20.dp).coerceAtMost(24.dp), topEnd = d.radius(20.dp).coerceAtMost(24.dp))
            Surface(color = container, shape = topShape) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(navPadMod)
                        .padding(horizontal = 8.dp, vertical = 10.dp)
                        .drawBehind {
                            val (slotX, slotW) = computeSlidingIndicatorBoundsPx(size.width, allTabs.size, 0f, animatedIndexState.value)
                            val pillW = 60.dp.toPx().coerceAtMost((slotW - 8.dp.toPx()).coerceAtLeast(36.dp.toPx()))
                            val pillH = 30.dp.toPx()
                            val x = slotX + (slotW - pillW) / 2f
                            val y = 2.dp.toPx()
                            drawRoundRect(
                                color = g.accentContainer,
                                topLeft = Offset(x, y),
                                size = Size(pillW, pillH),
                                cornerRadius = CornerRadius(pillH / 2f, pillH / 2f),
                            )
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    allTabs.forEachIndexed { index, item ->
                        val active = safeIndex == index
                        val interaction = remember { MutableInteractionSource() }
                        val iconTint by animateColorAsState(if (active) g.onAccentContainer else g.inkMuted, tween(colorDur), label = "m3Icon")
                        val labelColor by animateColorAsState(if (active) g.ink else g.inkMuted, tween(colorDur), label = "m3Lbl")
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .semantics { selected = active }
                                .clickable(interactionSource = interaction, indication = null, role = Role.Tab) {
                                    if (!active) haptics.segmentTick()
                                    onSelect(index)
                                }
                                .padding(vertical = 2.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Box(Modifier.height(30.dp), contentAlignment = Alignment.Center) {
                                Icon(item.icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(19.dp))
                            }
                            Text(
                                item.label,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = labelColor,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
        "hardware_slots" -> {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(navPadMod)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(6.dp),
                    color = g.surface,
                    border = BorderStroke(1.dp, g.borderStrong),
                    shadowElevation = 0.dp,
                    tonalElevation = 0.dp,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(58.dp)
                            .drawBehind {
                                val divW = 1.dp.toPx()
                                val (slotX, slotW) = computeSlidingIndicatorBoundsPx(size.width, allTabs.size, divW, animatedIndexState.value)
                                drawRect(
                                    color = g.surfaceSubtle,
                                    topLeft = Offset(slotX, 0f),
                                    size = Size(slotW, size.height),
                                )
                                val indW = 20.dp.toPx()
                                val indH = 3.dp.toPx()
                                drawRoundRect(
                                    color = g.accent,
                                    topLeft = Offset(slotX + (slotW - indW) / 2f, 6.dp.toPx()),
                                    size = Size(indW, indH),
                                    cornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx()),
                                )
                            },
                    ) {
                        allTabs.forEachIndexed { index, item ->
                            val active = safeIndex == index
                            val interaction = remember { MutableInteractionSource() }
                            val fg by animateColorAsState(if (active) g.ink else g.inkMuted, tween(colorDur), label = "hwFg")
                            if (index > 0) {
                                Box(Modifier.width(1.dp).fillMaxHeight().background(g.border))
                            }
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .semantics { selected = active }
                                    .clickable(interactionSource = interaction, indication = null, role = Role.Tab) {
                                        if (!active) haptics.segmentTick()
                                        onSelect(index)
                                    }
                                    .padding(top = 9.dp, bottom = 4.dp, start = 2.dp, end = 2.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
                            ) {
                                Icon(item.icon, contentDescription = null, tint = fg, modifier = Modifier.size(18.dp))
                                Text(
                                    item.label,
                                    fontFamily = Mono,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = fg,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
        "split_fab" -> {
            val scrim = if (previewOnly) Modifier else Modifier.background(
                androidx.compose.ui.graphics.Brush.verticalGradient(
                    colors = listOf(Color.Transparent, g.canvas.copy(alpha = 0.72f), g.canvas.copy(alpha = 0.96f)),
                ),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(scrim)
                    .then(navPadMod)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FloatingDockTrack(
                    selectedIndex = safeIndex,
                    animatedIndexState = animatedIndexState,
                    onSelect = onSelect,
                    tabItems = allTabs,
                    modifier = Modifier.weight(1f),
                )
                val fabShape = if (d.buttonStyle == "chamfer_tactile" || d.cardStyle == "hardware_tactile") RoundedCornerShape(12.dp) else CircleShape
                Surface(
                    onClick = { onQuickCreate?.invoke() ?: onSelect(0) },
                    modifier = Modifier.size(56.dp).semantics { contentDescription = "创建项目" },
                    shape = fabShape,
                    color = g.accent,
                    contentColor = g.onAccent,
                    shadowElevation = 0.dp,
                    tonalElevation = 0.dp,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(GaliaisIcons.Add, contentDescription = null, modifier = Modifier.size(22.dp))
                    }
                }
            }
        }
        "editorial_bar" -> {
            Surface(color = g.surface) {
                Column(Modifier.fillMaxWidth().then(navPadMod)) {
                    Hairline()
                    val edRadius = d.segmentedInnerRadius
                    val edBorder = g.accent.copy(alpha = if (g.dark) 0.34f else 0.24f)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(if (allTabs.size >= 5) 60.dp else 56.dp)
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                            .drawBehind {
                                val (slotX, slotW) = computeSlidingIndicatorBoundsPx(size.width, allTabs.size, 0f, animatedIndexState.value)
                                val inset = 3.dp.toPx()
                                val pillW = (slotW - inset * 2f).coerceAtLeast(0f)
                                if (pillW > 0f && size.height > 0f) {
                                    val rPx = edRadius.toPx().coerceAtMost(minOf(pillW, size.height) / 2f)
                                    val cr = CornerRadius(rPx, rPx)
                                    val tl = Offset(slotX + inset, 0f)
                                    val sz = Size(pillW, size.height)
                                    drawRoundRect(color = g.accentContainer, topLeft = tl, size = sz, cornerRadius = cr)
                                    drawRoundRect(color = edBorder, topLeft = tl, size = sz, cornerRadius = cr, style = Stroke(width = 0.75.dp.toPx()))
                                }
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        allTabs.forEachIndexed { index, item ->
                            val active = safeIndex == index
                            val fg by animateColorAsState(if (active) g.onAccentContainer else g.inkSubtle, tween(colorDur), label = "edFg")
                            val interaction = remember { MutableInteractionSource() }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .semantics { selected = active }
                                    .clickable(interactionSource = interaction, indication = null, role = Role.Tab) {
                                        if (!active) haptics.segmentTick()
                                        onSelect(index)
                                    }
                                    .padding(horizontal = 4.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (allTabs.size >= 5) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)) {
                                        Icon(item.icon, contentDescription = null, tint = fg, modifier = Modifier.size(17.dp))
                                        Text(
                                            item.label,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Medium,
                                            color = fg,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                } else {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                        Icon(item.icon, contentDescription = null, tint = fg, modifier = Modifier.size(18.dp))
                                        Text(
                                            item.label,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Medium,
                                            color = fg,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        else -> {
            // floating_glass（默认）：底部渐变遮罩防滚动文字穿帮透底
            val scrim = if (previewOnly) Modifier else Modifier.background(
                androidx.compose.ui.graphics.Brush.verticalGradient(
                    colors = listOf(Color.Transparent, g.canvas.copy(alpha = 0.72f), g.canvas.copy(alpha = 0.96f)),
                ),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(scrim)
                    .then(navPadMod)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                FloatingDockTrack(
                    selectedIndex = safeIndex,
                    animatedIndexState = animatedIndexState,
                    onSelect = onSelect,
                    tabItems = allTabs,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun FloatingDockTrack(
    selectedIndex: Int,
    animatedIndexState: androidx.compose.runtime.State<Float>,
    onSelect: (Int) -> Unit,
    tabItems: List<Tab> = tabs,
    modifier: Modifier = Modifier,
) {
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberSolbraidHaptics()
    val colorDur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val dockShape = d.floatingNavShape
    val innerShape = d.floatingNavInnerShape
    val innerRadius = d.floatingNavInnerRadius
    val pillBorder = g.accent.copy(alpha = if (g.dark) 0.30f else 0.18f)
    Surface(
        modifier = modifier,
        shape = dockShape,
        color = g.surfaceElevated.copy(alpha = if (g.dark) 0.96f else 0.98f),
        border = BorderStroke(D.borderWidth, g.borderStrong.copy(alpha = if (g.dark) 0.72f else 0.60f)),
        shadowElevation = 0.dp,
        tonalElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp)
                .height(48.dp)
                .drawBehind {
                    val (slotX, slotW) = computeSlidingIndicatorBoundsPx(size.width, tabItems.size, 0f, animatedIndexState.value)
                    if (slotW > 0f && size.height > 0f) {
                        val rPx = innerRadius.toPx().coerceAtMost(minOf(slotW, size.height) / 2f)
                        val cr = CornerRadius(rPx, rPx)
                        val tl = Offset(slotX, 0f)
                        val sz = Size(slotW, size.height)
                        drawRoundRect(color = g.accentContainer, topLeft = tl, size = sz, cornerRadius = cr)
                        drawRoundRect(color = pillBorder, topLeft = tl, size = sz, cornerRadius = cr, style = Stroke(width = 0.65.dp.toPx()))
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabItems.forEachIndexed { index, item ->
                val active = selectedIndex == index
                val fg by animateColorAsState(if (active) g.onAccentContainer else g.inkMuted, tween(colorDur), label = "dockFg")
                val interaction = remember { MutableInteractionSource() }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(innerShape)
                        .semantics { selected = active }
                        .clickable(interactionSource = interaction, indication = null, role = Role.Tab) {
                            if (!active) haptics.segmentTick()
                            onSelect(index)
                        }
                        .padding(horizontal = 3.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
                ) {
                    Icon(
                        item.icon,
                        contentDescription = null,
                        tint = fg,
                        modifier = Modifier.size(19.dp),
                    )
                    Text(
                        item.label,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = fg,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
