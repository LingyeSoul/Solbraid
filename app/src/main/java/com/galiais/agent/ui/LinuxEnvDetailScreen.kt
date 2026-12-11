package com.galiais.agent.ui

import android.content.ClipData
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.LinuxBindMount
import com.galiais.agent.engine.LinuxDistroCatalog
import com.galiais.agent.engine.LinuxEnvConfig
import com.galiais.agent.engine.LinuxManagedService
import com.galiais.agent.ui.ds.solVerticalScrollFade
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.linuxLoginHint
import com.galiais.agent.engine.linuxLoginName
import kotlinx.coroutines.launch

@Composable
fun LinuxEnvDetailScreen(
    app: GaliaisApplication,
    envId: String,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onOpenEnvTerminal: (String) -> Unit,
) {
    val settings by app.settings.state.collectAsState()
    val envStates by app.linuxEnvs.states.collectAsState()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val persisted = remember(settings.linuxEnvs, envId) { app.linuxEnvs.getEnv(envId) }
    val runtimeState = envStates[envId]

    var draft by remember(persisted) { mutableStateOf(persisted) }
    var tab by remember { mutableIntStateOf(0) }
    var pkgInput by remember { mutableStateOf("") }
    var pkgOutput by remember { mutableStateOf("") }
    var svcLogText by remember { mutableStateOf("") }
    var newMountHost by remember { mutableStateOf("") }
    var newMountGuest by remember { mutableStateOf("") }
    var newMountRo by remember { mutableStateOf(false) }
    var newSvcName by remember { mutableStateOf("") }
    var newSvcCmd by remember { mutableStateOf("") }
    var confirmDelete by remember { mutableStateOf(false) }
    var customDevText by remember(persisted) { mutableStateOf(persisted.devices.customDevNodes.joinToString("\n")) }
    var hostsText by remember(persisted) { mutableStateOf(persisted.network.hostsEntries.joinToString("\n")) }
    var dnsText by remember(persisted) { mutableStateOf(persisted.network.dnsServers.joinToString(", ")) }
    var envVarsText by remember(persisted) { mutableStateOf(persisted.distroOps.envVars.entries.joinToString("\n") { "${it.key}=${it.value}" }) }
    var prootArgsText by remember(persisted) { mutableStateOf(persisted.tuning.prootExtraArgs.joinToString("\n")) }

    fun saveAll() {
        if (!linuxLoginName.matches(draft.tuning.defaultUser)) {
            app.conversations.notify(linuxLoginHint)
            return
        }
        val envMap = linkedMapOf<String, String>()
        envVarsText.lineSequence().forEach { line ->
            val i = line.indexOf('=')
            if (i > 0) envMap[line.substring(0, i).trim()] = line.substring(i + 1).trim()
        }
        val merged = draft.copy(
            network = draft.network.copy(
                dnsServers = dnsText.split(",", "\n").map { it.trim() }.filter { it.isNotEmpty() },
                hostsEntries = hostsText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList(),
            ),
            devices = draft.devices.copy(
                customDevNodes = customDevText.lineSequence().map { it.trim() }.filter { it.startsWith("/dev/") }.toList(),
            ),
            tuning = draft.tuning.copy(
                prootExtraArgs = prootArgsText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList(),
            ),
            distroOps = draft.distroOps.copy(envVars = envMap),
        )
        draft = runCatching { app.linuxEnvs.saveEnvConfig(merged) }.getOrElse {
            app.conversations.notify(it.message ?: "保存失败")
            return
        }
        app.conversations.notify("已保存 ${draft.name}")
    }

    val tabs = remember { listOf("概览与快照", "挂载与存储", "网络与 SSH", "身份与内核", "运维与服务") }

    SubPageScaffold(
        title = draft.name,
        onBack = onBack,
        snackbar = snackbar,
        scrollable = false,
        contentPadding = PaddingValues(0.dp),
        actions = {
            IconButton(onClick = { onOpenEnvTerminal(draft.id) }) {
                Icon(GaliaisIcons.Terminal, contentDescription = "打开终端", tint = G.ink, modifier = Modifier.size(19.dp))
            }
            IconButton(onClick = ::saveAll) {
                Icon(GaliaisIcons.Check, contentDescription = "保存设置", tint = G.accent, modifier = Modifier.size(20.dp))
            }
        },
    ) {
        Column(Modifier.fillMaxSize()) {
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(tabs) { idx, label ->
                    SelectableChip(text = label, selected = tab == idx, onClick = { tab = idx })
                }
            }
            Hairline()
            KeepAliveTabHost(activeTab = tab, modifier = Modifier.fillMaxSize()) { active ->
                val scrollState = rememberScrollState()
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .solVerticalScrollFade(scrollState)
                        .verticalScroll(scrollState)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(D.space(10.dp)),
                ) {
                    when (active) {
                        0 -> LinuxEnvOverviewTab(
                            app = app,
                            draft = draft,
                            phase = runtimeState?.phase ?: "stopped",
                            diskBytes = runtimeState?.diskBytes ?: 0L,
                            workspaceBytes = runtimeState?.workspaceBytes ?: 0L,
                            cacheBytes = runtimeState?.cacheBytes ?: 0L,
                            onDraftChange = { draft = it },
                            onSave = ::saveAll,
                            onCopyRecipe = {
                                scope.launch {
                                    clipboard.setClipEntry(ClipData.newPlainText("env_recipe", app.linuxEnvs.exportRecipeJson(draft.id)).toClipEntry())
                                    app.conversations.notify("已复制不含敏感凭据的环境配方")
                                }
                            },
                            onRequestDelete = { confirmDelete = true },
                        )
                        1 -> LinuxEnvMountsTab(
                            app = app,
                            draft = draft,
                            diskBytes = runtimeState?.diskBytes ?: 0L,
                            workspaceBytes = runtimeState?.workspaceBytes ?: 0L,
                            cacheBytes = runtimeState?.cacheBytes ?: 0L,
                            newHost = newMountHost,
                            onNewHost = { newMountHost = it },
                            newGuest = newMountGuest,
                            onNewGuest = { newMountGuest = it },
                            newRo = newMountRo,
                            onNewRo = { newMountRo = it },
                            onDraftChange = { draft = it; if (linuxLoginName.matches(it.tuning.defaultUser)) runCatching { app.linuxEnvs.saveEnvConfig(it) }.onFailure { e -> app.conversations.notify(e.message ?: "保存失败") } },
                        )
                        2 -> LinuxEnvNetworkTab(
                            draft = draft,
                            dnsText = dnsText,
                            onDnsText = { dnsText = it },
                            hostsText = hostsText,
                            onHostsText = { hostsText = it },
                            onDraftChange = { draft = it },
                            onApply = {
                                saveAll()
                                if (linuxLoginName.matches(draft.tuning.defaultUser)) scope.launch {
                                    runCatching { app.linuxEnvs.applyNetworkConfig(draft.id) }
                                        .onSuccess { app.conversations.notify("已写入网络配置") }
                                        .onFailure { app.conversations.notify("应用失败：${it.message}") }
                                }
                            },
                        )
                        3 -> LinuxEnvKernelTab(
                            draft = draft,
                            customDevText = customDevText,
                            onCustomDevText = { customDevText = it },
                            prootArgsText = prootArgsText,
                            onProotArgsText = { prootArgsText = it },
                            onDraftChange = { draft = it },
                            onSave = ::saveAll,
                        )
                        4 -> LinuxEnvDistroOpsTab(
                            app = app,
                            draft = draft,
                            envVarsText = envVarsText,
                            onEnvVarsText = { envVarsText = it },
                            pkgInput = pkgInput,
                            onPkgInput = { pkgInput = it },
                            pkgOutput = pkgOutput,
                            onPkgOutput = { pkgOutput = it },
                            newSvcName = newSvcName,
                            onNewSvcName = { newSvcName = it },
                            newSvcCmd = newSvcCmd,
                            onNewSvcCmd = { newSvcCmd = it },
                            svcLogText = svcLogText,
                            onSvcLogText = { svcLogText = it },
                            onDraftChange = { draft = it },
                            onSave = ::saveAll,
                        )
                    }
                    Spacer(Modifier.height(28.dp))
                }
            }
        }
    }

    if (confirmDelete) {
        GaliaisConfirmDialog(
            title = "删除「${draft.name}」",
            message = "将先终止该环境内运行中的进程并安全卸载全部挂载点，再彻底删除 RootFS 与本地快照。挂载的外部目录及克隆分身均不受影响。",
            confirmText = "确认删除",
            danger = true,
            onConfirm = {
                confirmDelete = false
                scope.launch {
                    runCatching { app.linuxEnvs.deleteEnv(draft.id) }
                        .onSuccess { onBack() }
                        .onFailure { app.conversations.notify("删除失败：${it.message}") }
                }
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

@Composable
private fun LinuxEnvOverviewTab(
    app: GaliaisApplication,
    draft: LinuxEnvConfig,
    phase: String,
    diskBytes: Long,
    workspaceBytes: Long,
    cacheBytes: Long,
    onDraftChange: (LinuxEnvConfig) -> Unit,
    onSave: () -> Unit,
    onCopyRecipe: () -> Unit,
    onRequestDelete: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val snapshots = remember(draft.id) { app.linuxEnvs.listSnapshots(draft.id) }
    val backendLabel = if (draft.backend == RUNTIME_MODE_PROOT) "免 Root PRoot" else "Root chroot"

    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(draft.distroLabel, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                    Text("$backendLabel · 占用 ${formatEnvSize(diskBytes)}", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                }
                TagPill(
                    text = if (phase == "running") "运行中" else "已停止",
                    fg = if (phase == "running") G.success else G.inkMuted,
                    bg = if (phase == "running") G.successTint else G.surfaceSubtle,
                )
            }
            GaliaisTextField(
                value = draft.name,
                onValueChange = { onDraftChange(draft.copy(name = it)) },
                label = { Text("环境名称") },
                singleLine = true,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CompactActionButton(
                    text = if (phase == "running") "停止" else "启动",
                    icon = if (phase == "running") GaliaisIcons.Stop else GaliaisIcons.Play,
                    primary = phase != "running",
                    onClick = {
                        scope.launch {
                            runCatching { if (phase == "running") app.linuxEnvs.stopEnv(draft.id) else app.linuxEnvs.startEnv(draft.id) }
                                .onFailure { app.conversations.notify("操作失败：${it.message}") }
                        }
                    },
                )
                CompactActionButton(
                    text = "克隆副本",
                    icon = GaliaisIcons.Copy,
                    onClick = {
                        scope.launch {
                            runCatching { app.linuxEnvs.cloneEnv(draft.id, "${draft.name} 副本") }
                                .onFailure { app.conversations.notify("克隆失败：${it.message}") }
                        }
                    },
                )
                if (!draft.isDefault) {
                    CompactActionButton(
                        text = "设为默认",
                        tonal = true,
                        onClick = {
                            app.settings.setDefaultLinuxEnv(draft.id)
                            app.conversations.notify("已将 ${draft.name} 设为默认环境")
                        },
                    )
                }
            }
        }
    }

    SectionLabel("资源与存储监控")
    CrispCard {
        val memInfo = remember(phase) {
            runCatching {
                val txt = java.io.File("/proc/meminfo").readText()
                val totalKb = Regex("""MemTotal:\s+(\d+)""").find(txt)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val availKb = Regex("""MemAvailable:\s+(\d+)""").find(txt)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val usedKb = (totalKb - availKb).coerceAtLeast(0L)
                Triple(usedKb, totalKb, if (totalKb > 0L) usedKb.toFloat() / totalKb.toFloat() else 0f)
            }.getOrDefault(Triple(0L, 0L, 0f))
        }
        val loadAvg = remember(phase) {
            runCatching {
                java.io.File("/proc/loadavg").readText().trim().split(' ').take(3).mapNotNull { it.toDoubleOrNull() }
            }.getOrDefault(emptyList())
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                NativeGaugeChart(
                    value = memInfo.third,
                    label = "宿主内存",
                    valueText = "${(memInfo.third * 100).toInt()}%",
                    color = if (memInfo.third >= 0.85f) G.danger else G.accent,
                )
                val totalStorage = (diskBytes + workspaceBytes + cacheBytes).coerceAtLeast(1L)
                val cacheRatio = (cacheBytes.toFloat() / totalStorage.toFloat()).coerceIn(0f, 1f)
                NativeGaugeChart(
                    value = cacheRatio,
                    label = "缓存占比",
                    valueText = formatEnvSize(cacheBytes),
                    color = G.warning,
                )
            }
            if (loadAvg.size >= 2) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("系统负载 (1m / 5m / 15m): ${loadAvg.joinToString(" · ") { String.format(java.util.Locale.ROOT, "%.2f", it) }}", fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted)
                    NativeSparkline(values = loadAvg.reversed(), color = G.success, height = 26.dp)
                }
            }
            val storageSlices = remember(diskBytes, workspaceBytes, cacheBytes) {
                listOf(
                    NativePieSlice("rootfs", "系统 RootFS", (diskBytes - workspaceBytes - cacheBytes).coerceAtLeast(0L).toDouble()),
                    NativePieSlice("workspace", "工作区数据", workspaceBytes.toDouble()),
                    NativePieSlice("cache", "包与构建缓存", cacheBytes.toDouble()),
                ).filter { it.value > 0.0 }
            }
            if (storageSlices.size >= 2) {
                Hairline()
                NativeDonutChart(slices = storageSlices, centerLabel = "存储", size = 104.dp)
            }
        }
    }

    SectionLabel("休眠与自动备份")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            GaliaisTextField(
                value = draft.idleSleepMinutes.toString(),
                onValueChange = { onDraftChange(draft.copy(idleSleepMinutes = it.toIntOrNull() ?: 0)) },
                label = { Text("闲置休眠时长") },
                placeholder = { Text("单位分钟，填 0 保持常驻") },
                singleLine = true,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            Hairline()
            SettingsToggleRow(
                title = "定时自动快照备份",
                subtitle = "按周期导出压缩快照，超额时自动淘汰最旧备份",
                checked = draft.backup.enabled,
                onCheckedChange = { onDraftChange(draft.copy(backup = draft.backup.copy(enabled = it))) },
            )
            if (draft.backup.enabled) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GaliaisTextField(value = draft.backup.intervalHours.toString(), onValueChange = { onDraftChange(draft.copy(backup = draft.backup.copy(intervalHours = it.toIntOrNull() ?: 24))) }, label = { Text("间隔小时") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                    GaliaisTextField(value = draft.backup.maxKeep.toString(), onValueChange = { onDraftChange(draft.copy(backup = draft.backup.copy(maxKeep = it.toIntOrNull() ?: 3))) }, label = { Text("保留份数") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryPillButton(
                    text = "导出快照",
                    icon = GaliaisIcons.Download,
                    onClick = { scope.launch { runCatching { app.linuxEnvs.exportSnapshot(draft.id) }.onFailure { app.conversations.notify("导出失败：${it.message}") } } },
                    modifier = Modifier.weight(1f),
                )
                SecondaryPillButton(text = "复制配方", icon = GaliaisIcons.Share, onClick = onCopyRecipe)
            }
            if (snapshots.isNotEmpty()) {
                Hairline()
                snapshots.take(5).forEach { file ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(file.name, style = MaterialTheme.typography.bodySmall, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(formatEnvSize(file.length()), style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                        }
                        if (!draft.isPrimaryDefault) {
                            CompactActionButton(text = "恢复", tonal = true, onClick = {
                                scope.launch { runCatching { app.linuxEnvs.restoreSnapshot(draft.id, file) }.onFailure { app.conversations.notify("恢复失败：${it.message}") } }
                            })
                        }
                    }
                }
            }
            Text(
                "存储分布：总计 ${formatEnvSize(diskBytes)} · 工作区 ${formatEnvSize(workspaceBytes)} · 缓存 ${formatEnvSize(cacheBytes)}",
                style = MaterialTheme.typography.bodySmall,
                color = G.inkMuted,
            )
            PrimaryPillButton("保存配置", onClick = onSave, modifier = Modifier.fillMaxWidth())
        }
    }

    if (!draft.isPrimaryDefault) {
        SecondaryPillButton(
            text = "安全卸载并删除环境",
            danger = true,
            icon = GaliaisIcons.Trash,
            onClick = onRequestDelete,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

internal fun formatEnvSize(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format(java.util.Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
    bytes >= 1024L * 1024 -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024))
    bytes >= 1024L -> "${bytes / 1024} KB"
    else -> "$bytes B"
}

@Composable
private fun LinuxEnvMountsTab(
    app: GaliaisApplication,
    draft: LinuxEnvConfig,
    diskBytes: Long,
    workspaceBytes: Long,
    cacheBytes: Long,
    newHost: String,
    onNewHost: (String) -> Unit,
    newGuest: String,
    onNewGuest: (String) -> Unit,
    newRo: Boolean,
    onNewRo: (Boolean) -> Unit,
    onDraftChange: (LinuxEnvConfig) -> Unit,
) {
    val scope = rememberCoroutineScope()
    SectionLabel("存储统计与清理")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "RootFS ${formatEnvSize(diskBytes)} · 工作区 ${formatEnvSize(workspaceBytes)} · 缓存 ${formatEnvSize(cacheBytes)}",
                style = MaterialTheme.typography.bodyMedium,
                color = G.ink,
            )
            Text("统计自动跳过外部绑定挂载目录，避免重复计算。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
            CompactActionButton(
                text = "清理包缓存与临时目录",
                icon = GaliaisIcons.Eraser,
                tonal = true,
                onClick = { scope.launch { runCatching { app.linuxEnvs.clearEnvCache(draft.id) } } },
            )
        }
    }

    SectionLabel("添加绑定挂载")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CompactActionButton(
                    text = "挂载 /sdcard",
                    icon = GaliaisIcons.FolderPlus,
                    onClick = {
                        if (draft.mounts.none { it.kind == "sdcard" }) {
                            onDraftChange(draft.copy(mounts = draft.mounts + LinuxBindMount(hostPath = "/sdcard", guestPath = "/sdcard", kind = "sdcard", label = "内部存储")))
                        }
                    },
                )
                CompactActionButton(
                    text = "挂载 /shared",
                    icon = GaliaisIcons.Folders,
                    onClick = {
                        if (draft.mounts.none { it.kind == "shared" }) {
                            onDraftChange(draft.copy(mounts = draft.mounts + LinuxBindMount(hostPath = "shared", guestPath = "/shared", kind = "shared", label = "跨环境共享卷")))
                        }
                    },
                )
            }
            Hairline()
            GaliaisTextField(value = newHost, onValueChange = onNewHost, label = { Text("宿主机路径") }, placeholder = { Text("如 /sdcard/Download") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            GaliaisTextField(value = newGuest, onValueChange = onNewGuest, label = { Text("容器内路径") }, placeholder = { Text("如 /mnt/download") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            if (draft.backend == RUNTIME_MODE_PROOT) {
                Text("PRoot 仅支持读写挂载。需要内核级只读保护时请选择 Root 模式。")
            } else SettingsToggleRow(
                title = "只读挂载",
                subtitle = "禁止容器内向该路径写入或删除文件",
                checked = newRo,
                onCheckedChange = onNewRo,
            )
            PrimaryPillButton(
                text = "添加挂载规则",
                enabled = newHost.startsWith("/") && newGuest.startsWith("/"),
                onClick = {
                    onDraftChange(draft.copy(mounts = draft.mounts + LinuxBindMount(hostPath = newHost.trim(), guestPath = newGuest.trim(), readOnly = newRo && draft.backend != RUNTIME_MODE_PROOT)))
                    onNewHost(""); onNewGuest("")
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    if (draft.mounts.isNotEmpty()) {
        SectionLabel("已配置挂载点")
        CrispCard(padding = PaddingValues(0.dp)) {
            draft.mounts.forEachIndexed { idx, m ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("${m.hostPath} → ${m.guestPath}", style = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono), color = G.ink)
                        Text(
                            "${if (m.readOnly && draft.backend == RUNTIME_MODE_PROOT) "PRoot 不支持只读" else if (m.readOnly) "只读" else "读写"} · ${m.label.ifBlank { "自定义目录" }}",
                            style = MaterialTheme.typography.bodySmall,
                            color = G.inkMuted,
                        )
                    }
                    GaliaisCheckbox(
                        checked = m.enabled,
                        onCheckedChange = { en -> onDraftChange(draft.copy(mounts = draft.mounts.map { if (it.id == m.id) it.copy(enabled = en) else it })) },
                    )
                    IconButton(onClick = { onDraftChange(draft.copy(mounts = draft.mounts.filterNot { it.id == m.id })) }, modifier = Modifier.size(34.dp)) {
                        Icon(GaliaisIcons.Trash, contentDescription = "移除挂载", tint = G.danger, modifier = Modifier.size(17.dp))
                    }
                }
                if (idx < draft.mounts.lastIndex) Hairline()
            }
        }
    }
}

@Composable
private fun LinuxEnvNetworkTab(
    draft: LinuxEnvConfig,
    dnsText: String,
    onDnsText: (String) -> Unit,
    hostsText: String,
    onHostsText: (String) -> Unit,
    onDraftChange: (LinuxEnvConfig) -> Unit,
    onApply: () -> Unit,
) {
    SectionLabel("代理策略")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SegmentedPillBar(
                options = listOf("host" to "继承宿主", "custom" to "独立代理", "direct" to "直连"),
                selected = draft.network.proxyMode,
                onSelect = { onDraftChange(draft.copy(network = draft.network.copy(proxyMode = it))) },
            )
            if (draft.network.proxyMode == "custom") {
                GaliaisTextField(value = draft.network.proxyUrl, onValueChange = { onDraftChange(draft.copy(network = draft.network.copy(proxyUrl = it))) }, label = { Text("代理地址") }, placeholder = { Text("http:// 或 socks5h:// 地址") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
                GaliaisTextField(value = draft.network.noProxy, onValueChange = { onDraftChange(draft.copy(network = draft.network.copy(noProxy = it))) }, label = { Text("直连白名单") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            }
        }
    }

    SectionLabel("DNS、Hosts 与主机名")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SegmentedPillBar(
                options = listOf("android" to "跟随系统 DNS", "custom" to "自定义 DNS"),
                selected = draft.network.dnsMode,
                onSelect = { onDraftChange(draft.copy(network = draft.network.copy(dnsMode = it))) },
            )
            if (draft.network.dnsMode == "custom") {
                GaliaisTextField(value = dnsText, onValueChange = onDnsText, label = { Text("DNS 服务器") }, placeholder = { Text("多个地址用逗号分隔") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            }
            GaliaisTextField(value = draft.network.hostname, onValueChange = { onDraftChange(draft.copy(network = draft.network.copy(hostname = it))) }, label = { Text("主机名") }, placeholder = { Text("留空沿用宿主主机名") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
            GaliaisTextField(value = hostsText, onValueChange = onHostsText, label = { Text("/etc/hosts 条目") }, placeholder = { Text("每行一条，如 127.0.0.1 dev.local") }, minLines = 3, maxLines = 6, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            Hairline()
            SettingsToggleRow(
                title = "独立 SSHD 服务",
                subtitle = "为该环境分配独立端口，便于桌面 IDE 远程直连",
                checked = draft.network.sshdEnabled,
                onCheckedChange = { onDraftChange(draft.copy(network = draft.network.copy(sshdEnabled = it))) },
            )
            if (draft.network.sshdEnabled) {
                GaliaisTextField(value = draft.network.sshdPort.toString(), onValueChange = { onDraftChange(draft.copy(network = draft.network.copy(sshdPort = it.toIntOrNull() ?: 2222))) }, label = { Text("监听端口") }, placeholder = { Text("1024 至 65535") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
            }
            PrimaryPillButton("保存并应用网络配置", onClick = onApply, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun LinuxEnvKernelTab(
    draft: LinuxEnvConfig,
    customDevText: String,
    onCustomDevText: (String) -> Unit,
    prootArgsText: String,
    onProotArgsText: (String) -> Unit,
    onDraftChange: (LinuxEnvConfig) -> Unit,
    onSave: () -> Unit,
) {
    SectionLabel("身份与 Shell")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GaliaisTextField(value = draft.tuning.defaultUser, onValueChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(defaultUser = it))) }, label = { Text("默认用户") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                GaliaisTextField(value = draft.tuning.uid.toString(), onValueChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(uid = it.toIntOrNull() ?: 1000))) }, label = { Text("UID") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
            }
            if (!linuxLoginName.matches(draft.tuning.defaultUser)) Text(linuxLoginHint, color = MaterialTheme.colorScheme.error)
            GaliaisTextField(value = draft.tuning.loginShell, onValueChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(loginShell = it))) }, label = { Text("默认 Shell") }, placeholder = { Text("如 /bin/bash、/bin/zsh、/bin/ash") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            Hairline()
            SettingsToggleRow(
                title = "免密 sudo",
                subtitle = "允许默认用户执行提权命令时免输入密码",
                checked = draft.tuning.sudoNoPasswd,
                onCheckedChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(sudoNoPasswd = it))) },
            )
        }
    }

    if (draft.backend != RUNTIME_MODE_PROOT) {
        SectionLabel("Root chroot 内核与资源配额")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GaliaisTextField(value = draft.tuning.shmSizeMb.toString(), onValueChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(shmSizeMb = it.toIntOrNull() ?: 64))) }, label = { Text("共享内存 MB") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                    GaliaisTextField(value = draft.tuning.oomScoreAdj.toString(), onValueChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(oomScoreAdj = it.toIntOrNull() ?: -500))) }, label = { Text("OOM 权重") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GaliaisTextField(value = draft.tuning.cpuQuotaPercent.toString(), onValueChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(cpuQuotaPercent = it.toIntOrNull() ?: 0))) }, label = { Text("CPU 限额 %") }, placeholder = { Text("0 为不限") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                    GaliaisTextField(value = draft.tuning.memoryMaxMb.toString(), onValueChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(memoryMaxMb = it.toIntOrNull() ?: 0))) }, label = { Text("内存上限 MB") }, placeholder = { Text("0 为不限") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GaliaisTextField(value = draft.tuning.ulimitNoFile.toString(), onValueChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(ulimitNoFile = it.toIntOrNull() ?: 65536))) }, label = { Text("文件描述符上限") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                    GaliaisTextField(value = draft.tuning.ulimitNproc.toString(), onValueChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(ulimitNproc = it.toIntOrNull() ?: 4096))) }, label = { Text("进程数上限") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                }
                GaliaisTextField(value = draft.tuning.cpuSet, onValueChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(cpuSet = it))) }, label = { Text("CPU 核心绑定") }, placeholder = { Text("如 0-3 或 4-7，留空不限制") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                Hairline()
                SettingsToggleRow("隐藏宿主进程", "以 hidepid=2 挂载 /proc", draft.tuning.hidePid, onCheckedChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(hidePid = it))) })
                Hairline()
                SettingsToggleRow("noexec 挂载标志", "禁止在额外数据卷上直接执行二进制", draft.tuning.mountNoExec, onCheckedChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(mountNoExec = it))) })
                Hairline()
                SettingsToggleRow("nosuid 挂载标志", "忽略额外挂载卷上的 SUID 提权位", draft.tuning.mountNoSuid, onCheckedChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(mountNoSuid = it))) })
                Hairline()
                SettingsToggleRow("nodev 挂载标志", "禁止额外挂载卷解释字符与块设备节点", draft.tuning.mountNoDev, onCheckedChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(mountNoDev = it))) })
            }
        }

        SectionLabel("硬件与设备节点透传")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsToggleRow("USB 总线", "挂载 /dev/bus/usb", draft.devices.usb, onCheckedChange = { onDraftChange(draft.copy(devices = draft.devices.copy(usb = it))) })
                Hairline()
                SettingsToggleRow("GPU 渲染节点", "挂载 /dev/dri 与 /dev/kgsl-3d0", draft.devices.gpu, onCheckedChange = { onDraftChange(draft.copy(devices = draft.devices.copy(gpu = it))) })
                Hairline()
                SettingsToggleRow("TUN 虚拟网卡", "挂载 /dev/tun", draft.devices.tun, onCheckedChange = { onDraftChange(draft.copy(devices = draft.devices.copy(tun = it))) })
                Hairline()
                SettingsToggleRow("KVM 虚拟化节点", "设备内核支持时挂载 /dev/kvm", draft.devices.kvm, onCheckedChange = { onDraftChange(draft.copy(devices = draft.devices.copy(kvm = it))) })
                Hairline()
                Text("/sys 挂载权限", style = MaterialTheme.typography.titleSmall, color = G.ink)
                SegmentedPillBar(
                    options = listOf("ro" to "只读", "rw" to "读写", "off" to "不挂载"),
                    selected = draft.devices.sysMountMode,
                    onSelect = { onDraftChange(draft.copy(devices = draft.devices.copy(sysMountMode = it))) },
                )
                GaliaisTextField(value = customDevText, onValueChange = onCustomDevText, label = { Text("自定义设备节点") }, placeholder = { Text("每行一个 /dev/ 开头路径") }, minLines = 2, maxLines = 4, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            }
        }
    } else {
        SectionLabel("PRoot 运行参数")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsToggleRow("模拟 root 身份", "启用 -0 / --root-id 权限映射", draft.tuning.prootFakeRoot, onCheckedChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(prootFakeRoot = it))) })
                Hairline()
                SettingsToggleRow("硬链接转软链接", "启用 --link2symlink 规避文件系统限制", draft.tuning.prootLink2Symlink, onCheckedChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(prootLink2Symlink = it))) })
                Hairline()
                SettingsToggleRow("退出时清理子进程", "启用 --kill-on-exit 避免孤儿进程残留", draft.tuning.prootKillOnExit, onCheckedChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(prootKillOnExit = it))) })
                Hairline()
                SettingsToggleRow("关闭 Seccomp 加速", "设置 PROOT_NO_SECCOMP=1 以兼容部分旧内核", draft.tuning.prootNoSeccomp, onCheckedChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(prootNoSeccomp = it))) })
                Hairline()
                GaliaisTextField(value = draft.tuning.prootKernelRelease, onValueChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(prootKernelRelease = it))) }, label = { Text("内核版本标识") }, placeholder = { Text("如 6.6.0-solbraid，留空沿用宿主") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                GaliaisTextField(value = prootArgsText, onValueChange = onProotArgsText, label = { Text("附加命令行参数") }, placeholder = { Text("每行一个 PRoot 参数") }, minLines = 2, maxLines = 5, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            }
        }
    }
    PrimaryPillButton("保存身份与内核配置", onClick = onSave, modifier = Modifier.fillMaxWidth())
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LinuxEnvDistroOpsTab(
    app: GaliaisApplication,
    draft: LinuxEnvConfig,
    envVarsText: String,
    onEnvVarsText: (String) -> Unit,
    pkgInput: String,
    onPkgInput: (String) -> Unit,
    pkgOutput: String,
    onPkgOutput: (String) -> Unit,
    newSvcName: String,
    onNewSvcName: (String) -> Unit,
    newSvcCmd: String,
    onNewSvcCmd: (String) -> Unit,
    svcLogText: String,
    onSvcLogText: (String) -> Unit,
    onDraftChange: (LinuxEnvConfig) -> Unit,
    onSave: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val pm = LinuxDistroCatalog.pkgManagerFor(draft.distroId)
    fun saveServices(next: LinuxEnvConfig) {
        onDraftChange(next)
        if (linuxLoginName.matches(next.tuning.defaultUser)) {
            runCatching { app.linuxEnvs.saveEnvConfig(next) }
                .onFailure { app.conversations.notify(it.message ?: "保存失败") }
        }
    }

    SectionHeader(title = "软件源与包管理 · $pm") {
        CompactActionButton(
            text = "检测发行版",
            ghost = true,
            onClick = {
                scope.launch {
                    runCatching { app.linuxEnvs.detectDistro(draft.id) }
                        .onSuccess { info -> app.conversations.notify("当前发行版：${info.optString("prettyName", draft.distroLabel)}") }
                }
            },
        )
    }
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("tuna" to "清华 TUNA", "ustc" to "中科大", "aliyun" to "阿里云", "official" to "官方源", "custom" to "自定义").forEach { (id, label) ->
                    SelectableChip(text = label, selected = draft.distroOps.mirrorPreset == id, onClick = { onDraftChange(draft.copy(distroOps = draft.distroOps.copy(mirrorPreset = id))) })
                }
            }
            if (draft.distroOps.mirrorPreset == "custom") {
                GaliaisTextField(value = draft.distroOps.customMirrorUrl, onValueChange = { onDraftChange(draft.copy(distroOps = draft.distroOps.copy(customMirrorUrl = it))) }, label = { Text("自定义镜像根地址") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            }
            PrimaryPillButton(
                text = "应用软件源",
                onClick = {
                    scope.launch {
                        runCatching { app.linuxEnvs.applyMirrors(draft.id, draft.distroOps.mirrorPreset, draft.distroOps.customMirrorUrl) }
                            .onSuccess { app.conversations.notify("已切换软件源") }
                            .onFailure { app.conversations.notify("换源失败：${it.message}") }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Hairline()
            GaliaisTextField(value = pkgInput, onValueChange = onPkgInput, label = { Text("软件包名") }, placeholder = { Text("多个包名用空格分隔，如 git curl python3") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("update" to "刷新索引", "install" to "安装", "remove" to "卸载", "upgrade" to "全量升级", "clean" to "清理缓存").forEach { (act, label) ->
                    CompactActionButton(
                        text = label,
                        tonal = act == "install",
                        onClick = {
                            scope.launch {
                                onPkgOutput("正在执行 $pm $act…")
                                val pkgs = pkgInput.split(" ", ",").map { it.trim() }.filter { it.isNotEmpty() }
                                val res = runCatching { app.linuxEnvs.pkgExec(draft.id, act, pkgs) }.getOrNull()
                                onPkgOutput(res?.let { "${it.optString("stdout")}\n${it.optString("stderr")}".trim() } ?: "执行失败")
                            }
                        },
                    )
                }
            }
            if (pkgOutput.isNotBlank()) {
                CrispCard(background = G.codeBg, borderColor = G.codeBorder, padding = PaddingValues(10.dp)) {
                    Text(pkgOutput.takeLast(2000), style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), color = G.codeInk)
                }
            }
        }
    }

    SectionLabel("环境变量与启动 Hook")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            GaliaisTextField(value = envVarsText, onValueChange = onEnvVarsText, label = { Text("独立环境变量") }, placeholder = { Text("每行一项，格式为 KEY=VALUE") }, minLines = 3, maxLines = 6, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            GaliaisTextField(value = draft.distroOps.preStartHook, onValueChange = { onDraftChange(draft.copy(distroOps = draft.distroOps.copy(preStartHook = it))) }, label = { Text("启动前脚本") }, minLines = 2, maxLines = 4, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            GaliaisTextField(value = draft.distroOps.postStartHook, onValueChange = { onDraftChange(draft.copy(distroOps = draft.distroOps.copy(postStartHook = it))) }, label = { Text("启动后脚本") }, minLines = 2, maxLines = 4, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            PrimaryPillButton("保存环境变量与脚本", onClick = onSave, modifier = Modifier.fillMaxWidth())
        }
    }

    SectionLabel("后台托管服务")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GaliaisTextField(value = newSvcName, onValueChange = onNewSvcName, label = { Text("名称") }, placeholder = { Text("如 redis") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                GaliaisTextField(value = newSvcCmd, onValueChange = onNewSvcCmd, label = { Text("启动命令") }, placeholder = { Text("如 redis-server") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono), modifier = Modifier.weight(2f))
            }
            PrimaryPillButton(
                text = "添加服务",
                enabled = newSvcName.isNotBlank() && newSvcCmd.isNotBlank(),
                onClick = {
                    val next = draft.copy(distroOps = draft.distroOps.copy(services = draft.distroOps.services + LinuxManagedService(name = newSvcName.trim(), command = newSvcCmd.trim())))
                    saveServices(next); onNewSvcName(""); onNewSvcCmd("")
                },
                modifier = Modifier.fillMaxWidth(),
            )
            draft.distroOps.services.forEach { svc ->
                Hairline()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(svc.name, style = MaterialTheme.typography.titleSmall, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(svc.command, style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    CompactActionButton(text = "启动", tonal = true, onClick = {
                        scope.launch { runCatching { app.linuxEnvs.startService(draft.id, svc); app.conversations.notify("已启动 ${svc.name}") } }
                    })
                    CompactActionButton(text = "日志", onClick = {
                        scope.launch { onSvcLogText(runCatching { app.linuxEnvs.readServiceLogs(draft.id, svc.id) }.getOrDefault("暂无日志")) }
                    })
                    IconButton(onClick = {
                        val next = draft.copy(distroOps = draft.distroOps.copy(services = draft.distroOps.services.filterNot { it.id == svc.id }))
                        saveServices(next)
                    }, modifier = Modifier.size(34.dp)) {
                        Icon(GaliaisIcons.Trash, contentDescription = "删除服务", tint = G.danger, modifier = Modifier.size(17.dp))
                    }
                }
            }
            if (svcLogText.isNotBlank()) {
                CrispCard(background = G.codeBg, borderColor = G.codeBorder, padding = PaddingValues(10.dp)) {
                    Text(svcLogText.takeLast(2000), style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), color = G.codeInk)
                }
            }
        }
    }
}
