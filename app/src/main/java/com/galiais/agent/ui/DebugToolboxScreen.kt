package com.galiais.agent.ui

import android.content.ClipData
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.SshHostConfig
import com.galiais.agent.engine.debug.DebugAppPackageInfo
import com.galiais.agent.engine.debug.DebugCacheBucket
import com.galiais.agent.engine.debug.DebugContainerInfo
import com.galiais.agent.engine.debug.DebugHealthCheckItem
import com.galiais.agent.engine.debug.DebugLogEntry
import com.galiais.agent.ui.ds.solLazyListEdgeFade
import com.galiais.agent.engine.debug.DebugMetricCard
import com.galiais.agent.engine.debug.DebugMetricSnapshot
import com.galiais.agent.engine.debug.DebugNetworkResult
import com.galiais.agent.engine.debug.DebugPortInfo
import com.galiais.agent.engine.debug.DebugProcessInfo
import com.galiais.agent.engine.debug.DebugPropItem
import com.galiais.agent.engine.debug.DebugServiceInfo
import com.galiais.agent.engine.debug.DebugTarget
import com.galiais.agent.engine.debug.DebugTargetKind
import com.galiais.agent.engine.debug.DebugUiNodeItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 调试工具箱页面级状态缓存：
 * - 按目标 ID / 模块保留已采集结果与各模块滚动位置；
 * - 切换目标或切换功能页签时零空白闪帧、零高度塌陷、零旧异步结果回写错位。
 */
internal class DebugToolboxUiStateCache(initialAndroidMetrics: DebugMetricSnapshot? = null) {
    val metricsByTarget = mutableStateMapOf<String, DebugMetricSnapshot>().apply {
        if (initialAndroidMetrics != null) put(initialAndroidMetrics.targetId, initialAndroidMetrics)
    }
    var androidCurrentHistory by mutableStateOf<List<Float>>(
        listOfNotNull(initialAndroidMetrics?.batteryCurrentMa),
    )
    val healthByTarget = mutableStateMapOf<String, List<DebugHealthCheckItem>>()
    val logsByKey = mutableStateMapOf<String, List<DebugLogEntry>>() // "$targetId:$source"
    val procsByTarget = mutableStateMapOf<String, List<DebugProcessInfo>>()
    val portsByTarget = mutableStateMapOf<String, List<DebugPortInfo>>()
    val servicesByTarget = mutableStateMapOf<String, List<DebugServiceInfo>>()
    val deepInfoByTarget = mutableStateMapOf<String, String>()
    val uiTreeByTarget = mutableStateMapOf<String, Pair<String, List<DebugUiNodeItem>>>()
    val containersByTarget = mutableStateMapOf<String, List<DebugContainerInfo>>()
    val cdpByTarget = mutableStateMapOf<String, String>()
    var androidProps by mutableStateOf<List<DebugPropItem>>(emptyList())
    var androidApps by mutableStateOf<List<DebugAppPackageInfo>>(emptyList())
    var networkResults by mutableStateOf<List<DebugNetworkResult>>(emptyList())
    var cacheBuckets by mutableStateOf<List<DebugCacheBucket>>(emptyList())
    val listStates = mutableMapOf<String, LazyListState>()

    fun listStateFor(moduleId: String): LazyListState =
        listStates.getOrPut(moduleId) { LazyListState() }
}

/**
 * 统一跨平台调试工具箱（设置 → 调试工具箱）：
 * - 顶部固定目标切换条与 7 大功能页签，切换目标/模块零跳动、零闪烁；
 * - 所有面板采用 LazyColumn 虚拟化渲染 + 状态提升缓存，切换保持 120Hz 瞬时响应；
 * - 仅在前台 RESUMED 时按需轻采样，退出即停采，零后台耗电。
 */
@Composable
fun DebugToolboxScreen(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onOpenTerminal: (cwd: String, sshHost: SshHostConfig?) -> Unit,
    onNavigate: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val runtimeSnap by app.runtime.snapshot.collectAsState()
    val mobileStatus by app.mobileUse.status.collectAsState()
    val pcHosts by app.computerUse.hosts.collectAsState()
    val pcPings by app.computerUse.pings.collectAsState()
    val sshHosts by app.envSsh.sshHosts.collectAsState()
    val settings by app.settings.state.collectAsState()

    val cache = remember {
        DebugToolboxUiStateCache(
            initialAndroidMetrics = runCatching { app.debugToolbox.collectAndroidMetricsSync() }.getOrNull(),
        )
    }

    LaunchedEffect(runtimeSnap.ready) {
        app.mobileUse.refreshStatus()
        if (runtimeSnap.ready) app.computerUse.refreshHostsAsync()
    }

    val targets = remember(runtimeSnap, mobileStatus, pcHosts, pcPings, sshHosts, settings.effectiveRuntimeMode) {
        app.debugToolbox.buildTargets()
    }
    var selectedTargetId by rememberSaveable { mutableStateOf("android-host") }
    val activeTarget: DebugTarget = remember(targets, selectedTargetId) {
        targets.firstOrNull { it.id == selectedTargetId } ?: targets.first()
    }
    val latestTarget by rememberUpdatedState(activeTarget)

    var activeModule by rememberSaveable { mutableStateOf("doctor") }
    val latestModule by rememberUpdatedState(activeModule)

    var healthBusy by remember { mutableStateOf(false) }
    var logsBusy by remember { mutableStateOf(false) }
    val logSourceByTarget = remember { mutableStateMapOf<String, String>() }
    val selectedLogSource = logSourceByTarget[activeTarget.id]
        ?: app.debugToolbox.logSourcesFor(activeTarget).firstOrNull()?.first
        ?: "app_logcat"
    var networkPrefill by remember { mutableStateOf("https://api.openai.com") }

    fun refreshMetricsFor(target: DebugTarget) {
        val reqId = target.id
        scope.launch {
            runCatching { app.debugToolbox.collectMetrics(target) }.onSuccess { snap ->
                cache.metricsByTarget[reqId] = snap
                if (target.kind == DebugTargetKind.ANDROID_HOST) {
                    snap.batteryCurrentMa?.let { ma ->
                        cache.androidCurrentHistory = (cache.androidCurrentHistory + ma).takeLast(40)
                    }
                }
            }
        }
    }

    fun runHealth(target: DebugTarget = latestTarget) {
        val reqId = target.id
        scope.launch {
            healthBusy = true
            runCatching { app.debugToolbox.runHealthCheck(target) }
                .onSuccess { cache.healthByTarget[reqId] = it }
                .onFailure { app.conversations.notify("体检失败：${it.message}") }
            healthBusy = false
        }
    }

    fun refreshLogs(target: DebugTarget = latestTarget, source: String = selectedLogSource) {
        val logKey = "${target.id}:$source"
        scope.launch {
            logsBusy = true
            runCatching { app.debugToolbox.readLogs(target, source, lines = 220) }
                .onSuccess { cache.logsByKey[logKey] = it }
                .onFailure { app.conversations.notify("读取日志失败：${it.message}") }
            logsBusy = false
        }
    }

    fun copyRedactedReport() {
        val cur = latestTarget
        val logKey = "${cur.id}:$selectedLogSource"
        val report = app.debugToolbox.buildDiagnosticReport(
            target = cur,
            checks = cache.healthByTarget[cur.id].orEmpty(),
            metrics = cache.metricsByTarget[cur.id],
            logs = cache.logsByKey[logKey].orEmpty(),
        )
        scope.launch {
            clipboard.setClipEntry(ClipData.newPlainText("solbraid-diagnostic-report", report).toClipEntry())
            app.conversations.notify("已复制脱敏诊断报告")
        }
    }

    // 仅绑定 (lifecycleOwner, activeTarget.id)：切换下方模块页签时不取消、不重启指标轮询，彻底消除切换抖动。
    LaunchedEffect(lifecycleOwner, activeTarget.id) {
        val target = activeTarget
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            refreshMetricsFor(target)
            if (target.kind == DebugTargetKind.ANDROID_HOST || target.kind == DebugTargetKind.LINUX_VM) {
                while (true) {
                    delay(2000L)
                    if (target.kind == DebugTargetKind.ANDROID_HOST || latestModule == "perf" || latestModule == "doctor") {
                        runCatching { app.debugToolbox.collectMetrics(target) }.onSuccess { snap ->
                            cache.metricsByTarget[target.id] = snap
                            if (target.kind == DebugTargetKind.ANDROID_HOST) {
                                snap.batteryCurrentMa?.let { ma ->
                                    cache.androidCurrentHistory = (cache.androidCurrentHistory + ma).takeLast(40)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // 仅在目标/模块首次无缓存数据时自动拉取一次，切回已加载页签零重新加载闪烁。
    LaunchedEffect(activeTarget.id, activeModule, selectedLogSource) {
        val t = activeTarget
        if (activeModule == "doctor" && cache.healthByTarget[t.id] == null) {
            runHealth(t)
        } else if (activeModule == "logs" && cache.logsByKey["${t.id}:$selectedLogSource"] == null) {
            refreshLogs(t, selectedLogSource)
        }
    }

    val modules = remember {
        listOf(
            "doctor" to "全景体检",
            "perf" to "性能能耗",
            "logs" to "实时日志",
            "proc" to "进程端口",
            "net" to "网络实验",
            "device" to "设备/系统",
            "internals" to "内核抓包",
        )
    }

    SubPageScaffold(
        title = "调试工具箱",
        onBack = onBack,
        snackbar = snackbar,
        scrollable = false,
        contentPadding = PaddingValues(0.dp),
        actions = {
            IconButton(onClick = { copyRedactedReport() }) {
                Icon(GaliaisIcons.Copy, contentDescription = "复制脱敏诊断报告", tint = G.inkMuted, modifier = Modifier.size(19.dp))
            }
        },
    ) {
        Column(Modifier.fillMaxSize()) {
            // 固定顶部操作区：目标切换 + 7 模块页签，字重与描边宽度恒定，点击零横移/纵跳闪烁
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(top = 6.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    targets.forEach { t ->
                        val selected = t.id == activeTarget.id
                        val icon = when (t.kind) {
                            DebugTargetKind.ANDROID_HOST -> GaliaisIcons.Smartphone
                            DebugTargetKind.LINUX_VM -> GaliaisIcons.Cpu
                            DebugTargetKind.PC_AGENT -> GaliaisIcons.Monitor
                            DebugTargetKind.SSH_HOST -> GaliaisIcons.Server
                        }
                        Surface(
                            shape = D.chipShape,
                            color = if (selected) G.accentContainer else G.surfaceElevated,
                            border = BorderStroke(0.85.dp, if (selected) G.accent else G.border),
                        ) {
                            Row(
                                modifier = Modifier
                                    .clickable { selectedTargetId = t.id }
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Box(Modifier.size(6.dp).clip(CircleShape).background(if (t.online) G.success else G.inkSubtle))
                                Icon(icon, contentDescription = null, tint = if (selected) G.onAccentContainer else G.inkMuted, modifier = Modifier.size(14.dp))
                                Text(
                                    text = "${t.title} · ${t.osKind.label}",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = if (selected) G.onAccentContainer else G.ink,
                                    maxLines = 1,
                                )
                                if (t.latencyMs != null) {
                                    Text("${t.latencyMs}ms", fontFamily = Mono, style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    modules.forEach { (id, label) ->
                        val active = activeModule == id
                        Surface(
                            shape = D.chipShape,
                            color = if (active) G.accent else G.surfaceElevated,
                            border = BorderStroke(0.85.dp, if (active) G.accent else G.border),
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = if (active) G.onAccent else G.inkMuted,
                                maxLines = 1,
                                modifier = Modifier
                                    .clickable { activeModule = id }
                                    .padding(horizontal = 11.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
            Hairline()

            // 独立虚拟化内容视口：每模块自带 LazyColumn 与缓存状态，瞬时切换零闪烁
            val activeListState = cache.listStateFor(
                if (activeModule in setOf("doctor", "perf", "logs", "proc", "net", "device")) activeModule else "internals",
            )
            Box(Modifier.weight(1f).fillMaxWidth().solLazyListEdgeFade(activeListState)) {
                val activeMetrics = cache.metricsByTarget[activeTarget.id]
                val activeChecks = cache.healthByTarget[activeTarget.id].orEmpty()
                val activeLogs = cache.logsByKey["${activeTarget.id}:$selectedLogSource"].orEmpty()
                when (activeModule) {
                    "doctor" -> DebugDoctorPanel(
                        target = activeTarget,
                        metrics = activeMetrics,
                        checks = activeChecks,
                        running = healthBusy,
                        listState = cache.listStateFor("doctor"),
                        onRunCheck = { runHealth(activeTarget) },
                        onCopyReport = { copyRedactedReport() },
                    )
                    "perf" -> DebugPerfPanel(
                        app = app,
                        target = activeTarget,
                        metrics = activeMetrics,
                        currentHistory = cache.androidCurrentHistory,
                        listState = cache.listStateFor("perf"),
                        onRefresh = { refreshMetricsFor(activeTarget) },
                    )
                    "logs" -> DebugLogsPanel(
                        app = app,
                        target = activeTarget,
                        logs = activeLogs,
                        loading = logsBusy,
                        selectedSource = selectedLogSource,
                        listState = cache.listStateFor("logs"),
                        onSelectSource = { src ->
                            logSourceByTarget[activeTarget.id] = src
                            if (cache.logsByKey["${activeTarget.id}:$src"] == null) {
                                refreshLogs(activeTarget, src)
                            }
                        },
                        onRefresh = { refreshLogs(activeTarget, selectedLogSource) },
                        onCopyLogs = { list ->
                            val text = list.joinToString("\n") { "${it.timestamp} [${it.level}/${it.tag}] ${it.message}".trim() }
                            scope.launch {
                                clipboard.setClipEntry(ClipData.newPlainText("solbraid-debug-logs", text).toClipEntry())
                                app.conversations.notify("已复制 ${list.size} 条脱敏日志")
                            }
                        },
                    )
                    "proc" -> DebugProcPortPanel(
                        app = app,
                        target = activeTarget,
                        cache = cache,
                        listState = cache.listStateFor("proc"),
                        onProbePort = { port ->
                            val hostAddr = when (activeTarget.kind) {
                                DebugTargetKind.SSH_HOST -> activeTarget.sshHost?.host ?: "127.0.0.1"
                                DebugTargetKind.PC_AGENT -> activeTarget.pcHost?.address?.ifBlank { "127.0.0.1" } ?: "127.0.0.1"
                                else -> "127.0.0.1"
                            }
                            networkPrefill = "http://$hostAddr:$port"
                            activeModule = "net"
                        },
                        onOpenSshWorkspace = { onNavigate("tab/ssh") },
                    )
                    "net" -> DebugNetworkPanel(
                        app = app,
                        target = activeTarget,
                        cache = cache,
                        initialInput = networkPrefill,
                        listState = cache.listStateFor("net"),
                    )
                    "device" -> DebugDeviceOsPanel(
                        app = app,
                        target = activeTarget,
                        cache = cache,
                        listState = cache.listStateFor("device"),
                        onOpenTerminal = { onOpenTerminal(settings.defaultCwd, activeTarget.sshHost) },
                    )
                    else -> DebugInternalsPanel(
                        app = app,
                        target = activeTarget,
                        cache = cache,
                        listState = cache.listStateFor("internals"),
                        onOpenTerminal = { onOpenTerminal(settings.defaultCwd, activeTarget.sshHost) },
                    )
                }
            }
        }
    }
}

/** 固定高度 2×2 实时指标网格（未返回前显示等高占位，杜绝切目标时 0dp↔160dp 剧烈跳闪）。 */
@Composable
internal fun DebugMetricsGridCard(metrics: DebugMetricSnapshot?, target: DebugTarget) {
    val cards = remember(metrics, target.id) {
        val raw = metrics?.cards.orEmpty()
        if (raw.size >= 4) raw.take(4)
        else raw + List((4 - raw.size).coerceAtLeast(0)) { idx ->
            val fallbackLabel = when (idx + raw.size) {
                0 -> "状态"
                1 -> "系统"
                2 -> "内存"
                else -> "权限"
            }
            DebugMetricCard(fallbackLabel, "--", target.subtitle, "neutral")
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        cards.chunked(2).forEach { rowCards ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                rowCards.forEach { c ->
                    val valueColor = when (c.accentTone) {
                        "ok" -> G.success
                        "warn" -> G.warning
                        "danger" -> G.danger
                        "accent" -> G.accent
                        else -> G.ink
                    }
                    CrispCard(modifier = Modifier.weight(1f).height(76.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(c.label, style = MaterialTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1)
                            Text(
                                text = c.value,
                                fontFamily = Mono,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = valueColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = c.sub.ifBlank { " " },
                                style = MaterialTheme.typography.labelSmall,
                                color = G.inkSubtle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}
