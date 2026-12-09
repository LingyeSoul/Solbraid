package com.galiais.agent.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AgentProfileCloneOptions
import com.galiais.agent.engine.LinuxDistroCatalog
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.RUNTIME_MODE_ROOT
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LinuxEnvCreateDialog(
    app: GaliaisApplication,
    onDismiss: () -> Unit,
    onCreated: (String) -> Unit,
) {
    val settings by app.settings.state.collectAsState()
    val scope = rememberCoroutineScope()
    var sourceTab by remember { mutableIntStateOf(0) }
    var envName by remember { mutableStateOf("") }
    var backend by remember { mutableStateOf(settings.effectiveRuntimeMode) }
    var selectedFamily by remember { mutableStateOf(LinuxDistroCatalog.FAMILIES[1]) } // Debian
    var selectedVersion by remember(selectedFamily.distroId) { mutableStateOf(selectedFamily.versions.first().version) }
    var customVersion by remember(selectedFamily.distroId) { mutableStateOf("") }
    var mirrorPreset by remember { mutableStateOf("tuna") }
    var onlineVersions by remember(selectedFamily.distroId, mirrorPreset) { mutableStateOf<List<String>>(emptyList()) }
    var onlineVersionStatus by remember(selectedFamily.distroId, mirrorPreset) { mutableStateOf("") }
    var loadingOnlineVersions by remember(selectedFamily.distroId, mirrorPreset) { mutableStateOf(false) }
    var ociRef by remember { mutableStateOf("alpine:3.21") }
    var selectedTarUri by remember { mutableStateOf<Uri?>(null) }
    var tarDistroHint by remember { mutableStateOf("") }
    var recipeJson by remember { mutableStateOf("") }
    var alsoCloneSuite by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    val effectiveVersion = customVersion.trim().ifBlank { selectedVersion }
    val resolvedPreset = remember(selectedFamily, effectiveVersion, mirrorPreset) {
        LinuxDistroCatalog.resolveCustomVersion(selectedFamily, effectiveVersion, mirrorPreset)
    }
    val autoNameHint = when (sourceTab) {
        0 -> resolvedPreset.label
        1 -> ociRef.trim().substringAfterLast('/').ifBlank { "OCI 镜像" }
        2 -> selectedTarUri?.lastPathSegment?.substringBeforeLast('.') ?: "本地 RootFS"
        else -> ""
    }

    val tarPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) selectedTarUri = uri
    }

    GaliaisSheetScaffold(
        title = "新建 Linux 环境",
        subtitle = "自由选择发行版与任意版本号",
        onDismiss = { if (!busy) onDismiss() },
        footer = {
            SecondaryPillButton("取消", enabled = !busy, onClick = onDismiss)
            PrimaryPillButton(
                text = if (busy) "正在创建…" else if (sourceTab == 3) "导入配方" else "开始创建",
                enabled = !busy,
                modifier = Modifier.weight(1f),
                onClick = {
                    busy = true
                    errorText = null
                    scope.launch {
                        runCatching {
                            val created = when (sourceTab) {
                                0 -> app.linuxEnvs.createFromPreset(envName, resolvedPreset, backend, mirrorPreset)
                                1 -> app.linuxEnvs.createFromOci(envName, ociRef, backend)
                                2 -> {
                                    val uri = selectedTarUri ?: error("请先选择本地 RootFS 归档文件")
                                    app.linuxEnvs.createFromLocalTar(envName, uri, backend, tarDistroHint.ifBlank { "custom" })
                                }
                                else -> app.linuxEnvs.importRecipeJson(recipeJson)
                            }
                            if (alsoCloneSuite && sourceTab != 3) {
                                app.agentProfiles.createSuiteClone(
                                    groupName = created.name,
                                    options = AgentProfileCloneOptions(),
                                    defaultLinuxEnvId = created.id,
                                )
                            }
                            created.id
                        }.onSuccess { id ->
                            busy = false
                            onCreated(id)
                        }.onFailure { err ->
                            busy = false
                            errorText = err.message ?: "创建失败"
                        }
                    }
                },
            )
        },
    ) {
        SegmentedPillBar(
            options = listOf(0 to "发行版", 1 to "OCI 镜像", 2 to "本地导入", 3 to "配方"),
            selected = sourceTab,
            onSelect = { sourceTab = it },
            enabled = !busy,
        )

        if (sourceTab != 3) {
            GaliaisTextField(
                value = envName,
                onValueChange = { envName = it },
                label = { Text("环境名称") },
                placeholder = { Text("留空自动命名为 $autoNameHint") },
                singleLine = true,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            SectionLabel("运行后端")
            SegmentedPillBar(
                options = listOf(RUNTIME_MODE_ROOT to "Root chroot", RUNTIME_MODE_PROOT to "免 Root PRoot"),
                selected = backend,
                onSelect = { backend = it },
                enabled = !busy,
            )
        }

        when (sourceTab) {
            0 -> {
                SectionLabel("选择发行版")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    LinuxDistroCatalog.FAMILIES.forEach { family ->
                        SelectableChip(
                            text = family.name,
                            selected = selectedFamily.distroId == family.distroId,
                            onClick = { selectedFamily = family },
                        )
                    }
                }

                CrispCard(background = G.surfaceSubtle, padding = PaddingValues(12.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(resolvedPreset.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                            Text("~${resolvedPreset.approxSizeMb} MB · ${selectedFamily.pkgManager}", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                        }
                        Text(selectedFamily.summary, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    }
                }

                SectionHeader(title = "选择版本号") {
                    CompactActionButton(
                        text = if (loadingOnlineVersions) "查询中…" else "刷新在线版本",
                        ghost = true,
                        enabled = !loadingOnlineVersions && !busy,
                        onClick = {
                            loadingOnlineVersions = true
                            onlineVersionStatus = ""
                            errorText = null
                            scope.launch {
                                runCatching { app.linuxEnvs.listOnlineVersions(selectedFamily.lxcDistroKey, mirrorPreset) }
                                    .onSuccess { list ->
                                        onlineVersions = list
                                        onlineVersionStatus = if (list.isEmpty()) "镜像站未返回额外版本" else "已同步镜像站 ${list.size} 个在线版本"
                                        loadingOnlineVersions = false
                                    }
                                    .onFailure { err ->
                                        loadingOnlineVersions = false
                                        errorText = err.message ?: "获取在线版本列表失败"
                                    }
                            }
                        },
                    )
                }

                val presetVersions = selectedFamily.versions
                val extraOnline = remember(presetVersions, onlineVersions) {
                    val known = presetVersions.flatMap { listOf(it.version.lowercase(), it.lxcRelease.lowercase()) }.toSet()
                    onlineVersions.filterNot { it.lowercase() in known }.take(16)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    presetVersions.forEach { ver ->
                        SelectableChip(
                            text = ver.label,
                            selected = customVersion.isBlank() && selectedVersion == ver.version,
                            onClick = {
                                selectedVersion = ver.version
                                customVersion = ""
                            },
                        )
                    }
                    extraOnline.forEach { verStr ->
                        SelectableChip(
                            text = verStr,
                            selected = customVersion.isBlank() && selectedVersion == verStr,
                            onClick = {
                                selectedVersion = verStr
                                customVersion = ""
                            },
                        )
                    }
                }
                if (onlineVersionStatus.isNotBlank()) {
                    Text(onlineVersionStatus, style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                }

                GaliaisTextField(
                    value = customVersion,
                    onValueChange = { customVersion = it },
                    label = { Text("自定义版本号") },
                    placeholder = { Text("留空使用上方所选版本，或输入任意版本如 25.04、3.19、40、sid") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )

                SectionLabel("初始软件源")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("tuna" to "清华 TUNA", "ustc" to "中科大", "aliyun" to "阿里云", "official" to "官方源").forEach { (id, label) ->
                        SelectableChip(text = label, selected = mirrorPreset == id, onClick = { mirrorPreset = id })
                    }
                }
            }
            1 -> {
                GaliaisTextField(
                    value = ociRef,
                    onValueChange = { ociRef = it },
                    label = { Text("镜像名称与标签") },
                    placeholder = { Text("如：python:3.12-slim、ubuntu:24.04、alpine:3.21") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "按当前设备架构拉取 OCI v2 镜像层并解包为独立 RootFS，无需额外守护进程。",
                    style = MaterialTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
            }
            2 -> {
                SecondaryPillButton(
                    text = selectedTarUri?.lastPathSegment ?: "选择本地 RootFS 归档文件",
                    icon = GaliaisIcons.Folder,
                    onClick = { tarPicker.launch(arrayOf("*/*")) },
                    modifier = Modifier.fillMaxWidth(),
                )
                GaliaisTextField(
                    value = tarDistroHint,
                    onValueChange = { tarDistroHint = it },
                    label = { Text("发行版标识") },
                    placeholder = { Text("留空自动识别，或填写 alpine / debian / arch") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            3 -> {
                GaliaisTextField(
                    value = recipeJson,
                    onValueChange = { recipeJson = it },
                    label = { Text("环境配方 JSON") },
                    placeholder = { Text("粘贴从其他设备导出的配方 JSON") },
                    minLines = 6,
                    maxLines = 12,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        if (sourceTab != 3) {
            CrispCard(padding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                SettingsToggleRow(
                    title = "同步创建三 Agent 克隆套装",
                    subtitle = "自动生成绑定到此 Linux 环境的独立 Codex、Claude 与 Antigravity 分身",
                    checked = alsoCloneSuite,
                    onCheckedChange = { alsoCloneSuite = it },
                )
            }
        }

        if (!errorText.isNullOrBlank()) {
            Text(errorText!!, style = MaterialTheme.typography.bodySmall, color = G.danger)
        }
    }
}
