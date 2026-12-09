package com.galiais.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AgentManifest
import com.galiais.agent.engine.AgentProfile
import com.galiais.agent.engine.AgentProfileCloneOptions
import com.galiais.agent.engine.DEFAULT_LINUX_ENV_ID
import com.galiais.agent.engine.DEFAULT_WORKSPACE
import kotlinx.coroutines.launch

private val CLONE_BADGE_COLORS = listOf("#4F46E5", "#0EA5E9", "#10B981", "#F59E0B", "#EC4899", "#8B5CF6", "#EF4444")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CreateAgentCloneDialog(
    app: GaliaisApplication,
    initialBaseEngineId: String = "claude",
    suiteModeInitial: Boolean = false,
    onDismiss: () -> Unit,
    onCreated: () -> Unit,
) {
    val settings by app.settings.state.collectAsState()
    val scope = rememberCoroutineScope()
    var suiteMode by remember { mutableStateOf(suiteModeInitial) }
    var baseEngineId by remember { mutableStateOf(initialBaseEngineId) }
    var name by remember { mutableStateOf("") }
    var groupName by remember { mutableStateOf(if (suiteModeInitial) "独立工作区" else "") }
    var sourceProfileId by remember { mutableStateOf<String?>(null) }
    var targetLinuxEnvId by remember { mutableStateOf(settings.linuxEnvs.firstOrNull { it.isDefault }?.id ?: DEFAULT_LINUX_ENV_ID) }
    var defaultCwd by remember { mutableStateOf(DEFAULT_WORKSPACE) }
    var badgeHex by remember { mutableStateOf(CLONE_BADGE_COLORS.first()) }
    var opts by remember { mutableStateOf(AgentProfileCloneOptions()) }
    var busy by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    GaliaisSheetScaffold(
        title = if (suiteMode) "克隆三 Agent 套装" else "新建克隆分身",
        subtitle = "独立隔离配置与会话，不影响默认基础层",
        onDismiss = { if (!busy) onDismiss() },
        footer = {
            SecondaryPillButton("取消", enabled = !busy, onClick = onDismiss)
            PrimaryPillButton(
                text = if (busy) "正在创建…" else if (suiteMode) "创建 3 个分身" else "创建分身",
                enabled = !busy,
                modifier = Modifier.weight(1f),
                onClick = {
                    busy = true
                    errorText = null
                    scope.launch {
                        runCatching {
                            if (suiteMode) {
                                app.agentProfiles.createSuiteClone(
                                    groupName = groupName.ifBlank { "独立工作区" },
                                    options = opts,
                                    defaultLinuxEnvId = targetLinuxEnvId,
                                    defaultCwd = defaultCwd,
                                    badgeColorHex = badgeHex,
                                )
                            } else {
                                app.agentProfiles.createClone(
                                    baseEngineId = baseEngineId,
                                    name = name,
                                    groupName = groupName,
                                    sourceProfileId = sourceProfileId,
                                    options = opts,
                                    defaultLinuxEnvId = targetLinuxEnvId,
                                    defaultCwd = defaultCwd,
                                    badgeColorHex = badgeHex,
                                )
                            }
                        }.onSuccess {
                            busy = false
                            onCreated()
                        }.onFailure { err ->
                            busy = false
                            errorText = err.message ?: "创建克隆失败"
                        }
                    }
                },
            )
        },
    ) {
        SegmentedPillBar(
            options = listOf(false to "单个克隆", true to "三 Agent 套装"),
            selected = suiteMode,
            onSelect = { suiteMode = it },
            enabled = !busy,
        )

        if (!suiteMode) {
            SectionLabel("基础引擎")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("codex" to "Codex", "claude" to "Claude Code", "antigravity" to "Antigravity").forEach { (id, label) ->
                    SelectableChip(
                        text = label,
                        selected = baseEngineId == id,
                        onClick = { baseEngineId = id; sourceProfileId = null },
                    )
                }
            }
            GaliaisTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("分身名称") },
                placeholder = { Text("如：代码审查专用、实验环境") },
                singleLine = true,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        GaliaisTextField(
            value = groupName,
            onValueChange = { groupName = it },
            label = { Text(if (suiteMode) "套装名称" else "分组名称") },
            placeholder = { Text("如：工作项目、安全审计") },
            singleLine = true,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )

        if (settings.linuxEnvs.size > 1) {
            SectionLabel("默认绑定 Linux 环境")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                settings.linuxEnvs.forEach { env ->
                    SelectableChip(
                        text = env.name,
                        selected = targetLinuxEnvId == env.id,
                        onClick = { targetLinuxEnvId = env.id },
                    )
                }
            }
        }

        GaliaisTextField(
            value = defaultCwd,
            onValueChange = { defaultCwd = it },
            label = { Text("默认工作目录") },
            singleLine = true,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono),
            modifier = Modifier.fillMaxWidth(),
        )

        SectionLabel("标识色")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            CLONE_BADGE_COLORS.forEach { hex ->
                val color = Color(AgentManifest.parseAccentHex(hex))
                val picked = badgeHex == hex
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(color)
                        .let { if (picked) it.border(2.dp, G.ink, CircleShape) else it }
                        .clickable { badgeHex = hex },
                    contentAlignment = Alignment.Center,
                ) {
                    if (picked) Box(Modifier.size(9.dp).clip(CircleShape).background(Color.White))
                }
            }
        }

        SectionHeader(title = "初始化拷贝内容") {
            CompactActionButton(text = "全选", ghost = true, onClick = { opts = AgentProfileCloneOptions.FULL_COPY })
            CompactActionButton(text = "空白开始", ghost = true, onClick = { opts = AgentProfileCloneOptions.BLANK })
        }

        CrispCard(padding = PaddingValues(0.dp)) {
            CloneDimRow("配置文件", "拷贝 config.toml、settings.json、AGENTS.md、CLAUDE.md 等", opts.copyConfig) {
                opts = opts.copy(copyConfig = it)
            }
            Hairline(Modifier.padding(start = 48.dp))
            CloneDimRow("扩展与规则", "拷贝 MCP 服务、Skills、Rules 与 Hooks", opts.copyExtensions) {
                opts = opts.copy(copyExtensions = it)
            }
            Hairline(Modifier.padding(start = 48.dp))
            CloneDimRow("登录凭据", "继承当前认证信息，关闭则需在新分身独立登录", opts.copyAuth) {
                opts = opts.copy(copyAuth = it)
            }
            Hairline(Modifier.padding(start = 48.dp))
            CloneDimRow("服务商与模型路由", "继承当前服务商、默认模型与推理强度", opts.copyProviderRouting) {
                opts = opts.copy(copyProviderRouting = it)
            }
            Hairline(Modifier.padding(start = 48.dp))
            CloneDimRow("环境变量", "继承自定义环境变量", opts.copyEnvVars) {
                opts = opts.copy(copyEnvVars = it)
            }
            Hairline(Modifier.padding(start = 48.dp))
            CloneDimRow("系统提示词前缀", "继承附加系统指令", opts.copySystemPrompt) {
                opts = opts.copy(copySystemPrompt = it)
            }
        }

        if (!errorText.isNullOrBlank()) {
            Text(errorText!!, style = MaterialTheme.typography.bodySmall, color = G.danger)
        }
    }
}

@Composable
private fun CloneDimRow(title: String, subtitle: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable { onChecked(!checked) }.padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        GaliaisCheckbox(checked = checked, onCheckedChange = onChecked)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = G.ink)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AgentProfileEditorDialog(
    app: GaliaisApplication,
    profile: AgentProfile,
    onDismiss: () -> Unit,
) {
    val settings by app.settings.state.collectAsState()
    val scope = rememberCoroutineScope()
    var tab by remember { mutableIntStateOf(0) }
    var name by remember(profile.id) { mutableStateOf(profile.name) }
    var groupName by remember(profile.id) { mutableStateOf(profile.groupName) }
    var description by remember(profile.id) { mutableStateOf(profile.description) }
    var defaultLinuxEnvId by remember(profile.id) { mutableStateOf(profile.defaultLinuxEnvId) }
    var defaultCwd by remember(profile.id) { mutableStateOf(profile.defaultCwd) }
    var providerId by remember(profile.id) { mutableStateOf(profile.providerId ?: "") }
    var model by remember(profile.id) { mutableStateOf(profile.model ?: "") }
    var effort by remember(profile.id) { mutableStateOf(profile.effort ?: "") }
    var permissionMode by remember(profile.id) { mutableStateOf(profile.permissionMode) }
    var systemPromptPrefix by remember(profile.id) { mutableStateOf(profile.systemPromptPrefix) }
    var extraEnvText by remember(profile.id) {
        mutableStateOf(profile.extraEnv.entries.joinToString("\n") { "${it.key}=${it.value}" })
    }
    var extraArgsText by remember(profile.id) {
        mutableStateOf(profile.extraCliArgs.joinToString("\n"))
    }

    val configFiles = remember(profile.baseEngineId) {
        when (profile.baseEngineId) {
            "codex" -> listOf("codex/config.toml", "codex/AGENTS.md")
            "claude" -> listOf("claude/settings.json", "claude/CLAUDE.md")
            else -> listOf("gemini/GEMINI.md", "gemini/antigravity/mcp_config.json")
        }
    }
    var selectedFile by remember(profile.id) { mutableStateOf(configFiles.first()) }
    var fileContent by remember(profile.id, selectedFile) { mutableStateOf("") }
    var fileLoading by remember { mutableStateOf(false) }
    var fileMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(tab, selectedFile) {
        if (tab == 1) {
            fileLoading = true
            fileMessage = null
            fileContent = runCatching { app.agentProfiles.readConfigFile(profile.id, selectedFile) }.getOrDefault("")
            fileLoading = false
        }
    }

    GaliaisSheetScaffold(
        title = profile.name,
        subtitle = "隔离路径 /opt/solbraid-profiles/${profile.id}",
        onDismiss = onDismiss,
        footer = {
            SecondaryPillButton("关闭", onClick = onDismiss)
            PrimaryPillButton(
                text = "保存设置",
                modifier = Modifier.weight(1f),
                onClick = {
                    val envMap = linkedMapOf<String, String>()
                    extraEnvText.lineSequence().forEach { line ->
                        val idx = line.indexOf('=')
                        if (idx > 0) {
                            val k = line.substring(0, idx).trim()
                            val v = line.substring(idx + 1).trim()
                            if (k.isNotEmpty()) envMap[k] = v
                        }
                    }
                    val args = extraArgsText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
                    scope.launch {
                        app.agentProfiles.updateProfile(
                            profile.copy(
                                name = name,
                                groupName = groupName,
                                description = description,
                                defaultLinuxEnvId = defaultLinuxEnvId,
                                defaultCwd = defaultCwd,
                                providerId = providerId.takeIf { it.isNotBlank() },
                                model = model.takeIf { it.isNotBlank() },
                                effort = effort.takeIf { it.isNotBlank() },
                                permissionMode = permissionMode.trim(),
                                systemPromptPrefix = systemPromptPrefix,
                                extraEnv = envMap,
                                extraCliArgs = args,
                            ),
                        )
                        app.conversations.notify("已保存 ${name.ifBlank { profile.name }}")
                        onDismiss()
                    }
                },
            )
        },
    ) {
        SegmentedPillBar(
            options = listOf(0 to "基础与模型", 1 to "配置文件", 2 to "环境与参数"),
            selected = tab,
            onSelect = { tab = it },
        )

        when (tab) {
            0 -> {
                GaliaisTextField(value = name, onValueChange = { name = it }, label = { Text("名称") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                GaliaisTextField(value = groupName, onValueChange = { groupName = it }, label = { Text("分组名称") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                GaliaisTextField(value = description, onValueChange = { description = it }, label = { Text("备注") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                if (settings.linuxEnvs.size > 1) {
                    SectionLabel("绑定 Linux 环境")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        settings.linuxEnvs.forEach { env ->
                            SelectableChip(text = env.name, selected = defaultLinuxEnvId == env.id, onClick = { defaultLinuxEnvId = env.id })
                        }
                    }
                }
                GaliaisTextField(value = defaultCwd, onValueChange = { defaultCwd = it }, label = { Text("默认工作目录") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
                SectionLabel("服务商绑定")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SelectableChip(text = "官方默认", selected = providerId.isEmpty(), onClick = { providerId = "" })
                    settings.allSelectableProviders().forEach { p ->
                        SelectableChip(text = p.name, selected = providerId == p.id, onClick = { providerId = p.id })
                    }
                }
                GaliaisTextField(value = model, onValueChange = { model = it }, label = { Text("默认模型") }, placeholder = { Text("留空则跟随所选服务商") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                GaliaisTextField(value = effort, onValueChange = { effort = it }, label = { Text("推理强度") }, placeholder = { Text("low / medium / high / xhigh / max") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                GaliaisTextField(value = permissionMode, onValueChange = { permissionMode = it }, label = { Text("权限模式") }, placeholder = { Text("留空则跟随全局设置") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                GaliaisTextField(
                    value = systemPromptPrefix,
                    onValueChange = { systemPromptPrefix = it },
                    label = { Text("系统提示词前缀") },
                    minLines = 3,
                    maxLines = 6,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            1 -> {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    configFiles.forEach { rel ->
                        SelectableChip(text = rel.substringAfter('/'), selected = selectedFile == rel, onClick = { selectedFile = rel })
                    }
                }
                if (fileLoading) {
                    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.Center) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = G.accent)
                    }
                } else {
                    GaliaisTextField(
                        value = fileContent,
                        onValueChange = { fileContent = it },
                        label = { Text(selectedFile) },
                        minLines = 8,
                        maxLines = 14,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        CompactActionButton(
                            text = "写入此文件",
                            tonal = true,
                            icon = GaliaisIcons.Check,
                            onClick = {
                                scope.launch {
                                    runCatching { app.agentProfiles.writeConfigFile(profile.id, selectedFile, fileContent) }
                                        .onSuccess { fileMessage = "已保存 $selectedFile" }
                                        .onFailure { fileMessage = "保存失败：${it.message}" }
                                }
                            },
                        )
                        fileMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = G.accent) }
                    }
                }
            }
            2 -> {
                GaliaisTextField(
                    value = extraEnvText,
                    onValueChange = { extraEnvText = it },
                    label = { Text("独立环境变量") },
                    placeholder = { Text("每行一项，格式为 KEY=VALUE") },
                    minLines = 4,
                    maxLines = 8,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                GaliaisTextField(
                    value = extraArgsText,
                    onValueChange = { extraArgsText = it },
                    label = { Text("附加启动参数") },
                    placeholder = { Text("每行一个命令行参数") },
                    minLines = 3,
                    maxLines = 6,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
