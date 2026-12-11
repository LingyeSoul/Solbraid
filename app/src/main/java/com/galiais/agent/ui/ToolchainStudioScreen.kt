package com.galiais.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ProjectDepEcosystem
import com.galiais.agent.engine.ToolchainCmdResult
import com.galiais.agent.engine.ToolchainItem
import com.galiais.agent.ui.ds.SolLinearProgress
import com.galiais.agent.ui.ds.solVerticalScrollFade
import kotlinx.coroutines.launch

/** 编译器多版本管理、项目依赖、Ubuntu 系统包与编译工坊。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ToolchainStudioScreen(app: GaliaisApplication, snackbar: SnackbarHostState, onBack: () -> Unit) {
    val runtime by app.runtime.snapshot.collectAsState()
    val settings by app.settings.state.collectAsState()
    val tcSnap by app.toolchains.snapshot.collectAsState()
    val progress by app.toolchains.progress.collectAsState()
    val lastInstallSpec by app.toolchains.lastInstallSpec.collectAsState()
    val logLines by app.toolchains.logLines.collectAsState()
    val projectScan by app.toolchains.projectScan.collectAsState()
    val aptPackages by app.toolchains.aptPackages.collectAsState()
    val cacheStats by app.toolchains.cacheStats.collectAsState()
    val scope = rememberCoroutineScope()

    var section by rememberSaveable { mutableStateOf("compilers") } // "compilers" | "deps" | "apt" | "build"
    var categoryFilter by rememberSaveable { mutableStateOf("all") } // "all" | "compiler" | "sdk"
    var localBusyOp by remember { mutableStateOf(false) }
    val operationActive by app.toolchains.operationActive.collectAsState()
    val busyOp = localBusyOp || operationActive
    var lastOutput by remember { mutableStateOf<ToolchainCmdResult?>(null) }
    var manageTarget by remember { mutableStateOf<Pair<ToolchainItem, String>?>(null) } // item to preselectedVersion
    var addDepEco by remember { mutableStateOf<ProjectDepEcosystem?>(null) }

    val projectPaths = remember(settings.projects, settings.defaultCwd) {
        (listOf(settings.defaultCwd) + settings.projects).filter { it.isNotBlank() }.distinct()
    }
    var selectedCwd by rememberSaveable(projectPaths) { mutableStateOf(projectPaths.firstOrNull() ?: "/home/agent/workspace") }

    LaunchedEffect(runtime.ready) {
        if (runtime.ready) {
            runCatching { app.toolchains.refreshToolchains() }
            runCatching { app.toolchains.scanProject(selectedCwd) }
            runCatching { app.toolchains.refreshCaches() }
        }
    }

    LaunchedEffect(section, selectedCwd, runtime.ready) {
        if (!runtime.ready) return@LaunchedEffect
        if (section == "deps" || section == "build") runCatching { app.toolchains.scanProject(selectedCwd) }
        if (section == "apt" && aptPackages.isEmpty()) runCatching { app.toolchains.queryApt("list", "") }
        if (section == "build") runCatching { app.toolchains.refreshCaches() }
    }

    val installedCount = tcSnap.toolchains.count { it.installed }
    val javaReady = tcSnap.toolchains.any { it.id == "java" && it.installed }
    val sdkCount = tcSnap.toolchains.count { it.category == "sdk" }
    val compilerCount = tcSnap.toolchains.size - sdkCount
    var toolchainSearch by rememberSaveable { mutableStateOf("") }
    val visibleToolchains = remember(tcSnap.toolchains, categoryFilter, toolchainSearch) {
        val byCat = when (categoryFilter) {
            "installed" -> tcSnap.toolchains.filter { it.installed }
            "compiler" -> tcSnap.toolchains.filter { it.category != "sdk" }
            "sdk" -> tcSnap.toolchains.filter { it.category == "sdk" }
            else -> tcSnap.toolchains
        }
        val q = toolchainSearch.trim().lowercase()
        if (q.isEmpty()) byCat else byCat.filter { it.name.lowercase().contains(q) || it.id.lowercase().contains(q) || it.summary.lowercase().contains(q) }
    }

    SubPageScaffold(
        title = "工具链中心",
        onBack = onBack,
        snackbar = snackbar,
        loading = busyOp,
        scrollable = false,
        contentPadding = PaddingValues(0.dp),
        actions = {
            if (runtime.ready) {
                CompactActionButton(text = "刷新", tonal = true, onClick = {
                        scope.launch {
                            runCatching { app.toolchains.refreshToolchains() }
                            if (section == "deps" || section == "build") runCatching { app.toolchains.scanProject(selectedCwd) }
                            if (section == "build") runCatching { app.toolchains.refreshCaches() }
                        }
                    })
            }
        },
    ) {
        SegmentedPillBar(
            options = listOf(
                "compilers" to "工具链 ($installedCount)",
                "deps" to "项目依赖",
                "apt" to "系统包",
                "build" to "编译与源",
            ),
            selected = section,
            onSelect = { section = it },
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
        )

        if (!runtime.ready || progress != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(D.space(8.dp)),
            ) {
                if (!runtime.ready) {
                    CrispCard(background = G.surfaceSubtle, padding = PaddingValues(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("运行环境未启动，启动后可管理多版本编译器、项目依赖与系统包。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted, modifier = Modifier.weight(1f))
                            if (!runtime.busy && runtime.bound) TagPill("启动环境", fg = G.onAccent, bg = G.accent, onClick = app.runtime::start)
                        }
                    }
                }

                // 实时进度、下载速率/ETA 遥测、镜像源显示与一键终止/重试
                progress?.let { p ->
                    val isError = p.stage == "error"
                    val isCancelled = p.stage == "cancelled"
                    val isDone = !busyOp && !isError && !isCancelled && p.percent >= 100
                    val toneFg = when {
                        isError -> G.danger
                        isCancelled -> G.inkMuted
                        isDone -> G.success
                        else -> G.accent
                    }
                    val toneBg = when {
                        isError -> G.dangerTint.copy(alpha = 0.55f)
                        isCancelled -> G.surfaceSubtle
                        isDone -> G.successTint.copy(alpha = 0.5f)
                        else -> G.accentContainer.copy(alpha = 0.42f)
                    }
                    val phaseLabel = when (p.phase) {
                        "prepare" -> "准备"
                        "download" -> "下载中"
                        "verify" -> "校验中"
                        "extract" -> "解压中"
                        "install" -> "安装中"
                        else -> ""
                    }
                    CrispCard(background = toneBg, borderColor = toneFg.copy(alpha = 0.35f), padding = PaddingValues(12.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (phaseLabel.isNotEmpty() && busyOp) {
                                    TagPill(phaseLabel, fg = toneFg, bg = G.surface)
                                }
                                Text(
                                    p.message.ifBlank { p.stage },
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = if (isError) G.danger else G.ink,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (!isError && !isCancelled) {
                                    Text("${p.percent.coerceIn(0, 100)}%", fontFamily = Mono, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = toneFg)
                                }
                                if (busyOp) {
                                    CompactActionButton(text = "终止", danger = true, onClick = { scope.launch { app.toolchains.cancelActive() } })
                                } else {
                                    if ((isError || isCancelled) && lastInstallSpec != null && runtime.ready) {
                                        CompactActionButton(text = "重试", primary = true, onClick = {
                                            val s = lastInstallSpec!!
                                            app.toolchains.launchInstall(s.id, s.version, s.setDefault, s.extraTargets, s.aptComponents)
                                        })
                                    }
                                    CompactActionButton(text = "收起", onClick = { app.toolchains.clearProgress() })
                                }
                            }
                            if (!isError && !isCancelled) {
                                SolLinearProgress(
                                    progress = p.percent.coerceIn(0, 100) / 100f,
                                    modifier = Modifier.fillMaxWidth(),
                                    color = toneFg,
                                    trackColor = G.surface,
                                    height = 5.dp,
                                    shape = D.chipShape,
                                )
                            }
                            val hasMetrics = p.downloadedBytes > 0L || p.speedBytesPerSec > 0L || p.mirror.isNotBlank()
                            if (hasMetrics && !isError && !isCancelled) {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    if (p.downloadedBytes > 0L) {
                                        val dlMb = String.format("%.1f MB", p.downloadedBytes / 1048576.0)
                                        val txt = if (p.totalBytes > 0L) "$dlMb / ${String.format("%.1f MB", p.totalBytes / 1048576.0)}" else "已下 $dlMb"
                                        TagPill(txt, fg = G.ink, bg = G.surface)
                                    }
                                    if (p.speedBytesPerSec >= 1024L && busyOp) {
                                        val spd = if (p.speedBytesPerSec >= 1048576L) String.format("%.2f MB/s", p.speedBytesPerSec / 1048576.0) else "${p.speedBytesPerSec / 1024L} KB/s"
                                        TagPill(spd, fg = G.accent, bg = G.surface)
                                    }
                                    if (p.etaSeconds > 0 && busyOp) {
                                        val eta = if (p.etaSeconds >= 60) "剩余 ${p.etaSeconds / 60}m${p.etaSeconds % 60}s" else "剩余 ${p.etaSeconds}s"
                                        TagPill(eta, fg = G.inkMuted, bg = G.surface)
                                    }
                                    if (p.mirror.isNotBlank()) {
                                        TagPill(p.mirror, fg = G.inkMuted, bg = G.surface)
                                    }
                                }
                            }
                            if (logLines.isNotEmpty()) {
                                Column(Modifier.fillMaxWidth().clip(D.shape(8.dp)).background(G.surfaceSubtle).padding(8.dp)) {
                                    Text(logLines.takeLast(6).joinToString("\n"), fontFamily = Mono, fontSize = 10.sp, lineHeight = 14.sp, color = G.inkMuted)
                                }
                            }
                        }
                    }
                }
            }
        }

        KeepAliveTabHost(
            activeTab = section,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) { activeSection ->
            val tabScrollState = rememberScrollState()
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .solVerticalScrollFade(tabScrollState)
                    .verticalScroll(tabScrollState)
                    .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(D.space(10.dp)),
            ) {
            when (activeSection) {
                "compilers" -> {
                    CrispCard(background = G.surfaceSubtle, padding = PaddingValues(12.dp)) {
                        Text(
                            "管理多版本编译器、运行时与 SDK，校验后切换生效。",
                            style = MaterialTheme.typography.bodySmall,
                            color = G.inkMuted,
                        )
                    }
                    SearchBar(
                        value = toolchainSearch,
                        onValueChange = { toolchainSearch = it },
                        placeholder = "搜索工具链（如 Go / Rust / Python / JDK / Android）",
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SelectableChip("全部 (${tcSnap.toolchains.size})", selected = categoryFilter == "all", onClick = { categoryFilter = "all" })
                        if (installedCount > 0) {
                            SelectableChip("已安装 ($installedCount)", selected = categoryFilter == "installed", onClick = { categoryFilter = "installed" })
                        }
                        SelectableChip("编译器与运行时 ($compilerCount)", selected = categoryFilter == "compiler", onClick = { categoryFilter = "compiler" })
                        SelectableChip("SDK 与构建 ($sdkCount)", selected = categoryFilter == "sdk", onClick = { categoryFilter = "sdk" })
                    }
                    CrispCard(padding = PaddingValues(0.dp)) {
                        visibleToolchains.forEachIndexed { idx, tc ->
                            Column(
                                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(tc.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (tc.category == "sdk") TagPill("SDK", fg = G.artifact, bg = G.artifactTint)
                                    else if (tc.rootless) TagPill("免 Root", fg = G.success, bg = G.successTint)
                                    if (tc.requiresJdk && !javaReady && !tc.installed) TagPill("需 JDK", fg = G.warning, bg = G.warningTint)
                                    TagPill(
                                        text = if (tc.installed) (tc.activeVersion.ifBlank { "已就绪" }) else "未安装",
                                        fg = if (tc.installed) G.success else G.inkMuted,
                                        bg = if (tc.installed) G.successTint else G.surfaceSubtle,
                                    )
                                }
                                Text(tc.summary, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                                if (tc.installed && tc.version.isNotBlank()) {
                                    Text(
                                        buildString {
                                            append(tc.version)
                                            if (tc.diskBytes > 0) append(" · ${String.format("%.1f MB", tc.diskBytes / 1048576.0)}")
                                        },
                                        fontFamily = Mono, fontSize = 11.sp, color = G.accent, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                // 多版本快捷切换芯片
                                if (tc.installedVersions.size > 1) {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        tc.installedVersions.forEach { ver ->
                                            SelectableChip(ver, selected = ver == tc.activeVersion, onClick = {
                                                if (!busyOp && ver != tc.activeVersion && runtime.ready) {
                                                    localBusyOp = true
                                                    scope.launch {
                                                        try { app.toolchains.useVersion(tc.id, ver) }
                                                        catch (e: Exception) { app.conversations.notify("切换失败：${e.message}") }
                                                        finally { localBusyOp = false }
                                                    }
                                                }
                                            })
                                        }
                                    }
                                }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    TagPill(
                                        text = if (tc.installed) "版本管理" else "选择版本并安装",
                                        fg = if (tc.installed) G.accent else G.onAccent,
                                        bg = if (tc.installed) G.accentContainer else G.accent,
                                        onClick = { if (runtime.ready) manageTarget = tc to "" },
                                    )
                                }
                            }
                            if (idx < visibleToolchains.lastIndex) Hairline()
                        }
                    }
                }

                "deps" -> {
                    ProjectPathPickerCard(projectPaths, selectedCwd, onSelect = { selectedCwd = it })
                    // 项目版本约束体检提示（.tool-versions / .nvmrc / .python-version / go.mod / rust-toolchain.toml）
                    val hints = projectScan?.versionHints.orEmpty()
                    if (hints.isNotEmpty()) {
                        CrispCard(background = G.surfaceSubtle, padding = PaddingValues(12.dp)) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("项目声明版本约束", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = G.ink)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    hints.forEach { h ->
                                        val tc = tcSnap.toolchains.find { it.id == h.toolchainId }
                                        val cleanReq = h.required.replace(Regex("[^0-9A-Za-z._-]"), "")
                                        CompactActionButton(text = "${h.toolchainId} ${h.required} (${h.source})", tonal = true, onClick = { if (tc != null && runtime.ready) manageTarget = tc to cleanReq })
                                    }
                                }
                            }
                        }
                    }
                    val ecos = projectScan?.ecosystems.orEmpty()
                    if (ecos.isEmpty()) {
                        CrispCard(background = G.surfaceSubtle) {
                            Text("当前目录未检测到受支持的项目依赖清单。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                        }
                    } else {
                        ecos.forEach { eco ->
                            val reqTc = tcSnap.toolchains.find { it.id == eco.requiredToolchain }
                            CrispCard(padding = PaddingValues(14.dp)) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(eco.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink, modifier = Modifier.weight(1f))
                                        TagPill(eco.manifest, fg = G.inkMuted, bg = G.surfaceSubtle)
                                        if (eco.lockfile.isNotBlank()) TagPill(eco.lockfile, fg = G.success, bg = G.successTint)
                                        TagPill("${eco.depCount} 项", fg = G.accent, bg = G.accentContainer)
                                    }
                                    if (eco.ecosystem == "python") {
                                        Text(
                                            if (eco.envReady) "虚拟环境：已检测到 .venv" else "虚拟环境：同步依赖时自动创建 .venv",
                                            style = MaterialTheme.typography.labelSmall, color = G.inkMuted,
                                        )
                                    }
                                    if (reqTc != null && !reqTc.installed) {
                                        CompactActionButton(text = "缺少 ${reqTc.name} · 选择版本安装", danger = true, onClick = {
                                            if (runtime.ready) manageTarget = reqTc to ""
                                        })
                                    }
                                    if (eco.ecosystem in setOf("node", "go", "rust", "python", "maven", "dart", "dotnet")) {
                                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            CompactActionButton(text = "同步依赖", primary = true, onClick = {
                                                if (!busyOp && runtime.ready) {
                                                    localBusyOp = true
                                                    scope.launch {
                                                        try { lastOutput = app.toolchains.runProjectDepAction(eco.cwd, eco.ecosystem, "install") }
                                                        catch (e: Exception) { app.conversations.notify("同步依赖失败：${e.message}") }
                                                        finally { localBusyOp = false }
                                                    }
                                                }
                                            })
                                            if (eco.ecosystem != "maven") {
                                                CompactActionButton(text = "添加依赖", tonal = true, onClick = { addDepEco = eco })
                                            }
                                            CompactActionButton(text = "检查更新", onClick = {
                                                if (!busyOp && runtime.ready) {
                                                    localBusyOp = true
                                                    scope.launch {
                                                        try { lastOutput = app.toolchains.runProjectDepAction(eco.cwd, eco.ecosystem, "outdated") }
                                                        catch (e: Exception) { app.conversations.notify("检查更新失败：${e.message}") }
                                                        finally { localBusyOp = false }
                                                    }
                                                }
                                            })
                                        }
                                    }
                                    if (eco.deps.isNotEmpty()) {
                                        Hairline()
                                        eco.deps.take(30).forEach { d ->
                                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                Text(d.name, fontFamily = Mono, style = MaterialTheme.typography.bodySmall, color = G.ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text(d.version, fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted)
                                                if (d.dev) TagPill("dev", fg = G.inkMuted, bg = G.surfaceSubtle)
                                                if (eco.ecosystem in setOf("node", "rust", "python", "dart", "dotnet")) {
                                                    CompactActionButton(text = "移除", danger = true, onClick = {
                                                        if (!busyOp && runtime.ready) {
                                                            localBusyOp = true
                                                            scope.launch {
                                                                try { lastOutput = app.toolchains.runProjectDepAction(eco.cwd, eco.ecosystem, "remove", listOf(d.name)) }
                                                                catch (e: Exception) { app.conversations.notify("移除失败：${e.message}") }
                                                                finally { localBusyOp = false }
                                                            }
                                                        }
                                                    })
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    lastOutput?.let { ToolchainOutputCard(it, onDismiss = { lastOutput = null }) }
                }

                "apt" -> {
                    ToolchainAptTab(
                        app = app,
                        runtimeReady = runtime.ready,
                        aptWritable = tcSnap.aptWritable,
                        busy = busyOp,
                        onBusyChange = { localBusyOp = it },
                        packages = aptPackages,
                        lastOutput = lastOutput,
                        onOutput = { lastOutput = it },
                    )
                }

                "build" -> {
                    ToolchainBuildAndMirrorTab(
                        app = app,
                        runtimeReady = runtime.ready,
                        busy = busyOp,
                        onBusyChange = { localBusyOp = it },
                        projectPaths = projectPaths,
                        selectedCwd = selectedCwd,
                        onSelectCwd = { selectedCwd = it },
                        tcSnap = tcSnap,
                        projectScan = projectScan,
                        cacheStats = cacheStats,
                        lastOutput = lastOutput,
                        onOutput = { lastOutput = it },
                    )
                }
            }
            }
        }
    }

    manageTarget?.let { (item, preVer) ->
        val freshItem = tcSnap.toolchains.find { it.id == item.id } ?: item
        ToolchainInstallSheet(
            app = app,
            tc = freshItem,
            tcSnap = tcSnap,
            initialVersion = preVer,
            busy = busyOp,
            onInstall = { ver, setDef, targets, aptComps ->
                manageTarget = null
                app.toolchains.launchInstall(freshItem.id, ver, setDef, targets, aptComps)
            },
            onJumpToToolchain = { targetId ->
                tcSnap.toolchains.find { it.id == targetId }?.let { target -> manageTarget = target to "" }
            },
            onUseVersion = { ver ->
                localBusyOp = true
                scope.launch {
                    try { app.toolchains.useVersion(freshItem.id, ver) }
                    catch (e: Exception) { app.conversations.notify("切换版本失败：${e.message}") }
                    finally { localBusyOp = false }
                }
            },
            onUninstallVersion = { ver ->
                localBusyOp = true
                scope.launch {
                    try { app.toolchains.uninstallToolchain(freshItem.id, ver) }
                    catch (e: Exception) { app.conversations.notify("移除版本失败：${e.message}") }
                    finally { localBusyOp = false }
                }
            },
            onDismiss = { manageTarget = null },
        )
    }

    addDepEco?.let { eco ->
        var pkgText by remember { mutableStateOf("") }
        var isDev by remember { mutableStateOf(false) }
        GaliaisSheetScaffold(
            title = "添加依赖 · ${eco.label}",
            subtitle = "多个包名以空格分隔，遵循全局镜像与代理配置",
            onDismiss = { addDepEco = null },
            footer = {
                SecondaryPillButton("取消", onClick = { addDepEco = null })
                PrimaryPillButton("安装并写入清单", enabled = pkgText.isNotBlank() && !busyOp, modifier = Modifier.weight(1f), onClick = {
                    val pkgs = pkgText.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
                    val targetEco = eco
                    addDepEco = null
                    localBusyOp = true
                    scope.launch {
                        try { lastOutput = app.toolchains.runProjectDepAction(targetEco.cwd, targetEco.ecosystem, "add", pkgs, isDev) }
                        catch (e: Exception) { app.conversations.notify("添加依赖失败：${e.message}") }
                        finally { localBusyOp = false }
                    }
                })
            },
        ) {
            GaliaisTextField(
                value = pkgText,
                onValueChange = { pkgText = it },
                label = { Text("包名（如 axios / fastapi / serde）") },
                singleLine = true,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            if (eco.ecosystem !in setOf("go", "dotnet")) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("作为开发依赖（devDependencies）安装", style = MaterialTheme.typography.bodySmall, color = G.ink, modifier = Modifier.weight(1f))
                    GaliaisSwitch(checked = isDev, onCheckedChange = { isDev = it })
                }
            }
        }
    }
}
