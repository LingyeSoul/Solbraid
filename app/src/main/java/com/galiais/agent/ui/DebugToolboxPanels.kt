package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.debug.DebugCheckStatus
import com.galiais.agent.engine.debug.DebugHealthCheckItem
import com.galiais.agent.engine.debug.DebugLogEntry
import com.galiais.agent.engine.debug.DebugMetricSnapshot
import com.galiais.agent.engine.debug.DebugProcessInfo
import com.galiais.agent.engine.debug.DebugTarget
import com.galiais.agent.engine.debug.DebugTargetKind
import kotlinx.coroutines.launch
import java.util.Locale

private val DebugPanelPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)

@Composable
internal fun DebugSubTabChip(
    text: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = D.chipShape,
        color = if (active) G.accentContainer else G.surfaceSubtle,
        border = BorderStroke(0.85.dp, if (active) G.accent.copy(alpha = 0.45f) else G.border),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = if (active) G.onAccentContainer else G.inkMuted,
            maxLines = 1,
            modifier = Modifier
                .clickable(onClick = onClick)
                .padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}

@Composable
internal fun DebugDoctorPanel(
    target: DebugTarget,
    metrics: DebugMetricSnapshot?,
    checks: List<DebugHealthCheckItem>,
    running: Boolean,
    listState: LazyListState,
    onRunCheck: () -> Unit,
    onCopyReport: () -> Unit,
) {
    val okCount = checks.count { it.status == DebugCheckStatus.OK }
    val failCount = checks.count { it.status == DebugCheckStatus.FAIL }
    val warnCount = checks.count { it.status == DebugCheckStatus.WARN }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = DebugPanelPadding,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "doctor-metrics") {
            DebugMetricsGridCard(metrics = metrics, target = target)
        }
        item(key = "doctor-header") {
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("全景体检 · ${target.title}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                            Text("${target.osKind.label} · 权限：${target.privilege.label}", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                        }
                        PrimaryPillButton(
                            text = if (running) "体检中…" else "一键体检",
                            icon = GaliaisIcons.ShieldCheck,
                            enabled = !running,
                            onClick = onRunCheck,
                        )
                    }
                    CompactActionButton(
                        text = "复制脱敏诊断报告",
                        icon = GaliaisIcons.Copy,
                        onClick = onCopyReport,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        if (checks.isEmpty()) {
            item(key = "doctor-empty") {
                CrispCard {
                    Text(
                        text = if (running) "正在扫描权限、运行环境、网络链路与资源状态…" else "点击「一键体检」扫描当前目标的健康状态。",
                        style = MaterialTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                }
            }
        } else {
            item(key = "doctor-section") {
                SectionLabel("体检结果（正常 $okCount · 注意 $warnCount · 异常 $failCount）")
            }
            itemsIndexed(checks, key = { idx, item -> "chk-$idx-${item.category}-${item.title}" }) { _, item ->
                val (fg, bg) = when (item.status) {
                    DebugCheckStatus.OK -> G.success to G.successTint
                    DebugCheckStatus.WARN -> G.warning to G.warningTint
                    DebugCheckStatus.FAIL -> G.danger to G.dangerTint
                    DebugCheckStatus.INFO -> G.accent to G.accentContainer
                }
                CrispCard {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        TagPill(text = item.status.badge, fg = fg, bg = bg)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("${item.category} · ${item.title}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = G.ink)
                            Text(item.summary, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                            if (item.detail.isNotBlank()) {
                                Text(item.detail, fontFamily = Mono, style = MaterialTheme.typography.labelSmall, color = G.inkSubtle)
                            }
                            if (!item.actionHint.isNullOrBlank()) {
                                Text("建议：${item.actionHint}", style = MaterialTheme.typography.labelSmall, color = G.accent)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DebugPerfPanel(
    app: GaliaisApplication,
    target: DebugTarget,
    metrics: DebugMetricSnapshot?,
    currentHistory: List<Float>,
    listState: LazyListState,
    onRefresh: () -> Unit,
) {
    val settings by app.settings.state.collectAsState()
    val refreshDiag = remember(metrics?.timestampMs) { SmartRefreshRateController.diagnostics() }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = DebugPanelPadding,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "perf-metrics") {
            DebugMetricsGridCard(metrics = metrics, target = target)
        }
        item(key = "perf-controls") {
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("实时性能与能耗遥测", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                            Text(metrics?.rawSummary?.ifBlank { target.subtitle } ?: target.subtitle, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                        }
                        CompactActionButton(text = "采样", icon = GaliaisIcons.Refresh, onClick = onRefresh)
                    }
                    if (target.kind == DebugTargetKind.ANDROID_HOST) {
                        Hairline()
                        SettingsToggleRow(
                            title = "应用内性能/电量浮窗 HUD",
                            subtitle = "在屏幕角落显示净电流、温度、刷新率档位与内存（仅应用前台生效，零后台耗电）",
                            checked = settings.debugHudEnabled,
                            onCheckedChange = app.settings::setDebugHudEnabled,
                        )
                    }
                }
            }
        }
        if (target.kind == DebugTargetKind.ANDROID_HOST) {
            item(key = "perf-sparkline") {
                SectionLabel("充放电净电流趋势（mA，正值净充 / 负值净耗）")
            }
            item(key = "perf-sparkline-card") {
                CrispCard {
                    if (currentHistory.size < 2) {
                        Text("正在采样电流趋势…", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val latest = currentHistory.last()
                            val avg = currentHistory.average().toFloat()
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(
                                    text = "当前：${if (latest >= 0) "+" else ""}%.0f mA".format(Locale.US, latest),
                                    fontFamily = Mono,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (latest >= 0) G.success else G.danger,
                                )
                                Text(
                                    text = "近 ${currentHistory.size} 次均值：${if (avg >= 0) "+" else ""}%.0f mA".format(Locale.US, avg),
                                    fontFamily = Mono,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = G.inkMuted,
                                )
                            }
                            val lineColor = if (latest >= 0) G.success else G.accent
                            val zeroColor = G.borderStrong
                            Canvas(modifier = Modifier.fillMaxWidth().height(92.dp)) {
                                val minV = minOf(currentHistory.min(), -100f)
                                val maxV = maxOf(currentHistory.max(), 100f)
                                val span = (maxV - minV).coerceAtLeast(10f)
                                val zeroY = size.height * (1f - ((0f - minV) / span))
                                drawLine(color = zeroColor, start = Offset(0f, zeroY), end = Offset(size.width, zeroY), strokeWidth = 1.dp.toPx())
                                val path = Path()
                                currentHistory.forEachIndexed { i, v ->
                                    val x = size.width * i / (currentHistory.size - 1).coerceAtLeast(1)
                                    val y = size.height * (1f - ((v - minV) / span))
                                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                                }
                                drawPath(path, color = lineColor, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                            }
                        }
                    }
                }
            }
            item(key = "perf-refresh-section") {
                SectionLabel("刷新率与动画引擎状态")
            }
            item(key = "perf-refresh-card") {
                CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("当前档位：${refreshDiag.tier.name}", fontFamily = Mono, style = MaterialTheme.typography.bodySmall, color = G.ink)
                        Text(
                            "窗口聚焦：${refreshDiag.windowFocused} · 交互持有：${refreshDiag.interactiveHoldCount} · 动效订阅：${refreshDiag.hasAmbientSubscribers} (高速:${refreshDiag.hasSmoothAmbientSubscribers})",
                            style = MaterialTheme.typography.bodySmall,
                            color = G.inkMuted,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun DebugLogsPanel(
    app: GaliaisApplication,
    target: DebugTarget,
    logs: List<DebugLogEntry>,
    loading: Boolean,
    selectedSource: String,
    listState: LazyListState,
    onSelectSource: (String) -> Unit,
    onRefresh: () -> Unit,
    onCopyLogs: (List<DebugLogEntry>) -> Unit,
) {
    val sources = remember(target.id, target.osKind) { app.debugToolbox.logSourcesFor(target) }
    var levelFilter by remember(target.id) { mutableStateOf("ALL") }
    var keyword by remember(target.id) { mutableStateOf("") }

    val filtered = remember(logs, levelFilter, keyword) {
        val q = keyword.trim()
        logs.filter { e ->
            val levelOk = when (levelFilter) {
                "E" -> e.level == "E"
                "W" -> e.level == "W" || e.level == "E"
                "I" -> e.level == "I" || e.level == "W" || e.level == "E"
                else -> true
            }
            val textOk = q.isEmpty() || e.message.contains(q, ignoreCase = true) || e.tag.contains(q, ignoreCase = true)
            levelOk && textOk
        }.asReversed()
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = DebugPanelPadding,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "logs-toolbar") {
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        sources.forEach { (id, label) ->
                            DebugSubTabChip(text = label, active = selectedSource == id, onClick = { onSelectSource(id) })
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        listOf("ALL" to "全部", "I" to "I+", "W" to "W+", "E" to "仅错误").forEach { (lvl, lbl) ->
                            DebugSubTabChip(text = lbl, active = levelFilter == lvl, onClick = { levelFilter = lvl })
                        }
                        Spacer(Modifier.weight(1f))
                        CompactActionButton(text = if (loading) "拉取中" else "刷新", icon = GaliaisIcons.Refresh, enabled = !loading, onClick = onRefresh)
                        CompactActionButton(text = "复制", icon = GaliaisIcons.Copy, enabled = filtered.isNotEmpty(), onClick = { onCopyLogs(filtered.asReversed()) })
                    }
                    GaliaisTextField(
                        value = keyword,
                        onValueChange = { keyword = it },
                        placeholder = { Text("按关键字或 Tag 过滤日志…") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        item(key = "logs-count") {
            SectionLabel("日志输出（${filtered.size}/${logs.size} 条，已自动脱敏）")
        }
        if (filtered.isEmpty()) {
            item(key = "logs-empty") {
                CrispCard {
                    Text(
                        text = if (loading) "正在采集日志…" else "暂无匹配日志，点击「刷新」获取最新日志。",
                        style = MaterialTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                }
            }
        } else {
            itemsIndexed(filtered, key = { idx, e -> "log-${e.id}-$idx" }) { _, entry ->
                val lvlColor = when (entry.level) {
                    "E" -> G.danger
                    "W" -> G.warning
                    "D" -> G.inkSubtle
                    else -> G.accent
                }
                CrispCard(padding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Text(
                            text = entry.level,
                            fontFamily = Mono,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = lvlColor,
                            modifier = Modifier.width(12.dp),
                        )
                        Column(Modifier.weight(1f)) {
                            if (entry.timestamp.isNotBlank() || entry.tag.isNotBlank()) {
                                Text(
                                    text = "${entry.timestamp} ${entry.tag}".trim(),
                                    fontFamily = Mono,
                                    fontSize = 10.sp,
                                    color = G.inkSubtle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = entry.message,
                                fontFamily = Mono,
                                fontSize = 11.sp,
                                color = G.ink,
                                lineHeight = 15.sp,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DebugProcPortPanel(
    app: GaliaisApplication,
    target: DebugTarget,
    cache: DebugToolboxUiStateCache,
    listState: LazyListState,
    onProbePort: (Int) -> Unit,
    onOpenSshWorkspace: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var subTab by remember { mutableStateOf("procs") } // procs | ports | services
    var query by remember(target.id) { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var errorMsg by remember(target.id, subTab) { mutableStateOf<String?>(null) }
    var killTarget by remember { mutableStateOf<DebugProcessInfo?>(null) }

    val processes = cache.procsByTarget[target.id].orEmpty()
    val ports = cache.portsByTarget[target.id].orEmpty()
    val services = cache.servicesByTarget[target.id].orEmpty()

    fun reload(forceTarget: DebugTarget = target, tab: String = subTab) {
        val reqId = forceTarget.id
        scope.launch {
            loading = true
            errorMsg = null
            runCatching {
                when (tab) {
                    "ports" -> cache.portsByTarget[reqId] = app.debugToolbox.listPorts(forceTarget)
                    "services" -> cache.servicesByTarget[reqId] = app.debugToolbox.listServices(forceTarget)
                    else -> cache.procsByTarget[reqId] = app.debugToolbox.listProcesses(forceTarget, "")
                }
            }.onFailure { err -> errorMsg = err.message ?: "读取失败" }
            loading = false
        }
    }

    LaunchedEffect(target.id, subTab) {
        val missing = when (subTab) {
            "ports" -> cache.portsByTarget[target.id] == null
            "services" -> cache.servicesByTarget[target.id] == null
            else -> cache.procsByTarget[target.id] == null
        }
        if (missing) reload(target, subTab)
    }

    val shownProcs = remember(processes, query) {
        val q = query.trim()
        if (q.isEmpty()) processes else processes.filter {
            it.name.contains(q, ignoreCase = true) || it.command.contains(q, ignoreCase = true) || it.pid.toString() == q
        }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = DebugPanelPadding,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "proc-toolbar") {
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        listOf("procs" to "进程", "ports" to "监听端口", "services" to "系统服务").forEach { (id, label) ->
                            DebugSubTabChip(text = label, active = subTab == id, onClick = { subTab = id })
                        }
                        Spacer(Modifier.weight(1f))
                        CompactActionButton(text = if (loading) "读取中" else "刷新", icon = GaliaisIcons.Refresh, enabled = !loading, onClick = { reload() })
                    }
                    if (subTab == "procs") {
                        GaliaisTextField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = { Text("按进程名、命令行或 PID 筛选…") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    errorMsg?.let { err ->
                        Text(err, style = MaterialTheme.typography.bodySmall, color = G.danger)
                    }
                }
            }
        }

        when (subTab) {
            "procs" -> {
                item(key = "procs-sec") { SectionLabel("进程列表（${shownProcs.size}）") }
                if (shownProcs.isEmpty()) {
                    item(key = "procs-empty") {
                        CrispCard { Text(if (loading) "正在读取进程…" else "未获取到进程列表", style = MaterialTheme.typography.bodySmall, color = G.inkMuted) }
                    }
                } else {
                    itemsIndexed(shownProcs, key = { idx, p -> "p-${p.pid}-$idx" }) { _, p ->
                        CrispCard(padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f)) {
                                    Text("${p.name}  (PID ${p.pid})", fontFamily = Mono, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                                    Text(
                                        text = "CPU ${"%.1f".format(Locale.US, p.cpuPercent)}% · MEM ${"%.1f".format(Locale.US, p.memMb)} · ${p.user}",
                                        fontFamily = Mono,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = G.inkMuted,
                                    )
                                    if (p.command.isNotBlank() && p.command != p.name) {
                                        Text(p.command, fontFamily = Mono, fontSize = 10.sp, color = G.inkSubtle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                if (target.privilege.canMutate && target.kind != DebugTargetKind.LINUX_VM) {
                                    CompactActionButton(text = "结束", danger = true, onClick = { killTarget = p })
                                }
                            }
                        }
                    }
                }
            }
            "ports" -> {
                item(key = "ports-sec") { SectionLabel("监听端口（${ports.size}）") }
                if (ports.isEmpty()) {
                    item(key = "ports-empty") {
                        CrispCard { Text(if (loading) "正在扫描监听端口…" else "未检测到监听端口或权限不足", style = MaterialTheme.typography.bodySmall, color = G.inkMuted) }
                    }
                } else {
                    itemsIndexed(ports, key = { idx, pt -> "pt-${pt.protocol}-${pt.port}-${pt.pid}-$idx" }) { _, pt ->
                        CrispCard(padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TagPill(text = pt.protocol.uppercase(Locale.US), fg = G.accent, bg = G.accentContainer)
                                Column(Modifier.weight(1f)) {
                                    Text("${pt.localAddress}:${pt.port}", fontFamily = Mono, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                                    val owner = listOfNotNull(pt.processName.takeIf { it.isNotBlank() }, pt.pid?.let { "PID $it" }).joinToString(" · ")
                                    if (owner.isNotBlank()) {
                                        Text(owner, fontFamily = Mono, style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                                    }
                                }
                                CompactActionButton(text = "探测", onClick = { onProbePort(pt.port) })
                                if (target.kind == DebugTargetKind.SSH_HOST) {
                                    CompactActionButton(text = "转发", tonal = true, onClick = onOpenSshWorkspace)
                                }
                            }
                        }
                    }
                }
            }
            else -> {
                item(key = "svcs-sec") { SectionLabel("系统服务（${services.size}）") }
                if (services.isEmpty()) {
                    item(key = "svcs-empty") {
                        CrispCard {
                            Text(
                                if (loading) "正在读取服务状态…" else "当前目标暂无可列出的系统服务",
                                style = MaterialTheme.typography.bodySmall,
                                color = G.inkMuted,
                            )
                        }
                    }
                } else {
                    itemsIndexed(services, key = { idx, s -> "svc-${s.name}-$idx" }) { _, s ->
                        val active = s.status.equals("running", true) || s.status.equals("active", true)
                        CrispCard(padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(Modifier.size(7.dp).clip(CircleShape).background(if (active) G.success else G.inkSubtle))
                                Column(Modifier.weight(1f)) {
                                    Text(s.name, fontFamily = Mono, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    val sub = listOf(s.status, s.subState, s.description).filter { it.isNotBlank() }.joinToString(" · ")
                                    if (sub.isNotBlank()) {
                                        Text(sub, style = MaterialTheme.typography.labelSmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    killTarget?.let { p ->
        GaliaisAlertDialog(
            title = "确认结束进程",
            confirmText = "发送终止信号",
            dismissText = "取消",
            onConfirm = {
                killTarget = null
                scope.launch {
                    runCatching { app.debugToolbox.killProcess(target, p.pid) }
                        .onSuccess { msg -> app.conversations.notify(msg); reload() }
                        .onFailure { err -> app.conversations.notify("操作失败：${err.message}") }
                }
            },
            onDismissRequest = { killTarget = null },
        ) {
            Text("目标：${target.title} · ${p.name} (PID ${p.pid})", color = G.ink, fontWeight = FontWeight.SemiBold)
            Text("强制结束进程可能导致未保存数据丢失，是否继续？", style = MaterialTheme.typography.bodySmall, color = G.danger)
        }
    }
}
