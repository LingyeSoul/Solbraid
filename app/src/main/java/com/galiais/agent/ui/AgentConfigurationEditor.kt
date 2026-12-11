package com.galiais.agent.ui

import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ds.SolActionStrip
import com.galiais.agent.ui.ds.SolButton
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolSize
import com.galiais.agent.ui.ds.SolTone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

private val SENSITIVE_CONFIG_KEY_RE = Regex("(?i)key|token|secret|password")

@Composable
fun ProviderModelEffortsCard(app: GaliaisApplication, agentId: String) {
    val settings by app.settings.state.collectAsState()
    val kind = AgentCatalog.find(agentId)?.engineKind ?: return
    val provider = settings.provider(settings.defaultProviderIdFor(kind)) ?: return
    if (provider.isRoutingGroup) return
    val model = settings.defaultModelFor(kind) ?: provider.models.firstOrNull() ?: return
    val runtime by app.runtime.snapshot.collectAsState()
    var selectedEfforts by remember(provider.id, model) {
        mutableStateOf(provider.reasoningEffortsFor(model, extraCustomEfforts = settings.customReasoningEfforts))
    }
    var selectedTiers by remember(provider.id, model) {
        mutableStateOf(provider.serviceTiersFor(model, extraCustomTiers = settings.customServiceTiers).map { it.id })
    }
    val initialCapability = remember(provider.id, model) { provider.capabilityFor(model) }
    var contextDraft by remember(provider.id, model, initialCapability.contextWindow) {
        mutableStateOf(initialCapability.contextWindow?.toString().orEmpty())
    }
    var maxOutputDraft by remember(provider.id, model, initialCapability.maxOutputTokens) {
        mutableStateOf(initialCapability.maxOutputTokens?.toString().orEmpty())
    }
    var inputTypes by remember(provider.id, model, initialCapability.inputTypes) {
        mutableStateOf(initialCapability.inputTypes)
    }
    var supportsReasoning by remember(provider.id, model, initialCapability.supportsReasoning) {
        mutableStateOf(initialCapability.supportsReasoning)
    }
    fun currentCapability(): ModelCapability = ModelCapability(
        contextWindow = contextDraft.toLongOrNull()?.takeIf { it > 0 },
        maxOutputTokens = maxOutputDraft.toLongOrNull()?.takeIf { it > 0 },
        inputTypes = ModelCapability.normalizeInputTypes(inputTypes),
        supportsReasoning = supportsReasoning,
    )
    var edited by remember(provider.id, model) { mutableStateOf(false) }
    var showCustomEffortDialog by remember { mutableStateOf(false) }
    var showCustomTierDialog by remember { mutableStateOf(false) }

    LaunchedEffect(provider.id, model, runtime.ready) {
        if (!runtime.ready) return@LaunchedEffect
        val reported = try { app.conversations.adapter(kind).models(null).selectedModel(model) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
        if (!edited && reported != null) {
            selectedEfforts = reported.reasoningEfforts()
            if (kind.isCodexFamily) {
                selectedTiers = reported.serviceTiers.map { it.id }
            }
        }
    }

    val effortPool = remember(settings.customReasoningEfforts, selectedEfforts) {
        (REASONING_EFFORT_VALUES + settings.customReasoningEfforts + selectedEfforts).distinct()
    }
    val tierPool = remember(settings.customServiceTiers, selectedTiers) {
        (SERVICE_TIER_VALUES + settings.customServiceTiers + selectedTiers).distinct()
    }

    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("服务商模型能力 · ${provider.name}", style = MaterialTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                Text(model, style = MaterialTheme.typography.bodyMedium, color = G.ink, fontFamily = Mono)
                Text(
                    "自定义当前模型启用的推理强度与速度档位，支持新增或删除自定义项。",
                    style = MaterialTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text("推理强度", style = MaterialTheme.typography.labelMedium, color = G.inkMuted, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                TagPill("+ 自定义", fg = G.accent, bg = G.accentContainer, onClick = { showCustomEffortDialog = true })
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                effortPool.forEach { value ->
                    SelectableChip(effortLabel(value), selected = value in selectedEfforts, onClick = {
                        edited = true
                        selectedEfforts = if (value in selectedEfforts) selectedEfforts - value else selectedEfforts + value
                    })
                }
            }
            Hairline()
            Text("上下文与输入", style = MaterialTheme.typography.labelMedium, color = G.inkMuted, fontWeight = FontWeight.SemiBold)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GaliaisTextField(
                    value = contextDraft,
                    onValueChange = {
                        contextDraft = it.filter(Char::isDigit).take(10)
                        edited = true
                    },
                    label = { Text("上下文窗口 tokens") },
                    placeholder = { Text("自动") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.weight(1f),
                )
                GaliaisTextField(
                    value = maxOutputDraft,
                    onValueChange = {
                        maxOutputDraft = it.filter(Char::isDigit).take(10)
                        edited = true
                    },
                    label = { Text("最大输出 tokens") },
                    placeholder = { Text("自动") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.weight(1f),
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ModelCapability.INPUT_TYPES.forEach { kind ->
                    val active = kind in inputTypes
                    SelectableChip(
                        text = kind,
                        selected = active,
                        onClick = {
                            inputTypes = ModelCapability.normalizeInputTypes(if (active) inputTypes - kind else inputTypes + kind)
                            edited = true
                        },
                    )
                }
            }
            AgentOptionChips(
                title = "推理支持",
                options = listOf(null to "自动", "true" to "支持", "false" to "不支持"),
                selected = supportsReasoning?.toString(),
                onSelect = {
                    supportsReasoning = it?.toBooleanStrictOrNull()
                    edited = true
                },
            )
            if (kind.isCodexFamily) {
                Hairline()
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Text("速度档位", style = MaterialTheme.typography.labelMedium, color = G.inkMuted, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    TagPill("+ 自定义", fg = G.accent, bg = G.accentContainer, onClick = { showCustomTierDialog = true })
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    tierPool.forEach { tierId ->
                        SelectableChip(serviceTierLabel(tierId), selected = tierId in selectedTiers, onClick = {
                            edited = true
                            selectedTiers = if (tierId in selectedTiers) selectedTiers - tierId else selectedTiers + tierId
                        })
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SecondaryPillButton("保存模型能力", onClick = {
                    val capability = currentCapability()
                    val updated = provider.copy(
                        modelEfforts = provider.modelEfforts + (model to selectedEfforts),
                        modelServiceTiers = if (kind.isCodexFamily) provider.modelServiceTiers + (model to selectedTiers) else provider.modelServiceTiers,
                        modelCapabilities = if (capability.isEmpty) provider.modelCapabilities - model
                            else provider.modelCapabilities + (model to capability),
                    )
                    runCatching { app.settings.saveProvider(updated) }
                        .onSuccess {
                            edited = false
                            app.conversations.notify("已保存 ${provider.name} / $model 的能力档位")
                        }
                        .onFailure { app.conversations.notify("保存失败：${it.message}") }
                })
                SecondaryPillButton("恢复默认", onClick = {
                    val updated = provider.copy(
                        modelEfforts = provider.modelEfforts - model,
                        modelServiceTiers = provider.modelServiceTiers - model,
                        modelCapabilities = provider.modelCapabilities - model,
                    )
                    runCatching { app.settings.saveProvider(updated) }
                        .onSuccess {
                            edited = false
                            app.conversations.notify("已恢复 ${provider.name} / $model 自动识别")
                        }
                        .onFailure { app.conversations.notify("保存失败：${it.message}") }
                })
            }
        }
    }

    if (showCustomEffortDialog) {
        CustomModelOptionDialog(
            title = "自定义推理强度",
            placeholder = "例如：deep、turbo、xhigh",
            hint = "添加后将自动勾选并加入全局可选列表，点击已有标签可删除。",
            customItems = settings.customReasoningEfforts,
            onAdd = { raw ->
                val added = app.settings.addCustomReasoningEffort(raw)
                edited = true
                if (added !in selectedEfforts) selectedEfforts = selectedEfforts + added
                app.conversations.notify("已添加自定义推理强度：$added")
            },
            onDelete = { value ->
                edited = true
                selectedEfforts = selectedEfforts.filterNot { it.equals(value, ignoreCase = true) }
                app.conversations.removeCustomReasoningEffort(value)
                app.conversations.notify("已删除自定义推理强度：$value")
            },
            onDismiss = { showCustomEffortDialog = false },
        )
    }
    if (showCustomTierDialog) {
        CustomModelOptionDialog(
            title = "自定义速度档位",
            placeholder = "例如：ultrafast、turbo、batch",
            hint = "已内置 Fast、Ultrafast、Flex；可继续添加服务商支持的自定义速度档位，点击已有标签可删除。",
            customItems = settings.customServiceTiers,
            onAdd = { raw ->
                val added = app.settings.addCustomServiceTier(raw)
                edited = true
                if (added !in selectedTiers) selectedTiers = selectedTiers + added
                app.conversations.notify("已添加自定义速度档位：${serviceTierLabel(added)}")
            },
            onDelete = { value ->
                edited = true
                selectedTiers = selectedTiers.filterNot { it.equals(value, ignoreCase = true) }
                app.conversations.removeCustomServiceTier(value)
                app.conversations.notify("已删除自定义速度档位：$value")
            },
            onDismiss = { showCustomTierDialog = false },
        )
    }
}

@Composable
fun AgentConfigurationEntry(app: GaliaisApplication, agentId: String) {
    var open by remember { mutableStateOf(false) }
    CrispCard(onClick = { open = true }) {
        Text("配置文件与高级设置", style = MaterialTheme.typography.titleSmall, color = G.ink)
        Text("全局与项目配置 · 可视化／源码编辑 · 校验与恢复", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
    }
    if (open) Dialog(onDismissRequest = {}, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = false)) {
        SyncFullscreenDialogWindow(G.canvas)
        AgentConfigurationEditor(app, agentId) { open = false }
    }
}

@Composable
private fun AgentConfigurationEditor(app: GaliaisApplication, agentId: String, onClose: () -> Unit) {
    val runtime by app.runtime.snapshot.collectAsState()
    val coroutineScope = rememberCoroutineScope()
    var scope by remember { mutableStateOf("global") }
    var cwd by remember { mutableStateOf("/home/agent/workspace") }
    var cwdDraft by remember { mutableStateOf(cwd) }
    var files by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var directories by remember { mutableStateOf("") }
    var file by remember { mutableStateOf("") }
    var fileDraft by remember { mutableStateOf("") }
    var document by remember { mutableStateOf<JSONObject?>(null) }
    var draft by remember { mutableStateOf("") }
    var original by remember { mutableStateOf("") }
    var revision by remember { mutableStateOf("") }
    var fields by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var visual by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var fieldEditor by remember { mutableStateOf<JSONObject?>(null) }
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    var restorePrompt by remember { mutableStateOf(false) }
    var loadedLocation by remember { mutableStateOf("") }
    val dirty = draft != original
    fun change(action: () -> Unit) { if (busy) return; if (dirty) pending = action else action() }
    fun params() = jsonOf("agentId" to agentId, "scope" to scope, "cwd" to cwd, "file" to file,
        "content" to draft, "revision" to revision)
    fun accept(result: JSONObject) {
        document = result
        draft = result.optString("content")
        original = draft
        revision = result.optString("revision")
        fields = result.arr("fields").objects()
        val relative = result.optString("relative", file)
        val entry = jsonOf("file" to relative, "exists" to result.optBoolean("exists"), "format" to result.optString("format"))
        files = if (files.any { it.optString("file") == relative }) files.map { if (it.optString("file") == relative) entry else it } else files + entry
        error = result.optString("validationError", "")
        message = ""
    }
    fun run(action: suspend () -> Unit) {
        coroutineScope.launch {
            busy = true; error = ""; message = ""
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "操作失败" }
            finally { busy = false }
        }
    }
    fun openFile(name: String) = change {
        run {
            val result = app.runtime.hubRequest("agentConfig/read", params().put("file", name))
            file = name; fileDraft = name; accept(result)
        }
    }
    val close = { change(onClose) }
    BackHandler { close() }
    LaunchedEffect(scope, cwd, runtime.ready) {
        if (!runtime.ready) return@LaunchedEffect
        busy = true; error = ""
        try {
            val result = app.runtime.hubRequest("agentConfig/list", params())
            files = result.arr("files").objects()
            directories = result.arr("directories").strings().joinToString("、")
            if (loadedLocation != "$scope:$cwd") {
                document = null; file = ""; fileDraft = ""; draft = ""; original = ""; fields = emptyList()
                loadedLocation = "$scope:$cwd"
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "读取失败" }
        finally { busy = false }
    }
    Surface(Modifier.fillMaxSize(), color = G.canvas) {
        SubPageScaffold(title = "${AgentCatalog.find(agentId)?.name ?: agentId} 配置", onBack = close, loading = busy) {
            Text("编辑原生配置文件；会话内手动选择优先生效，保存后新会话生效。",
                style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
            if (!runtime.ready) {
                PrimaryPillButton("启动运行环境", enabled = runtime.bound && !runtime.busy, onClick = app.runtime::start)
            } else {
                AgentOptionChips("配置范围", listOf("global" to "全局", "project" to "项目"), scope) { next ->
                    if (next != null && next != scope) change { scope = next }
                }
                if (scope == "project") {
                    GaliaisTextField(
                        value = cwdDraft,
                        onValueChange = { cwdDraft = it },
                        label = { Text("项目绝对路径") },
                        singleLine = true,
                        enabled = !busy,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    SecondaryPillButton("读取项目配置", enabled = !busy && cwdDraft.isNotBlank(), onClick = { change { cwd = cwdDraft.trim() } })
                }
                SectionLabel("配置文件")
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 220.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(files, key = { it.optString("file") }, contentType = { "config-file" }) { entry ->
                        val name = entry.optString("file")
                        SecondaryPillButton((if (name == file) "✓ " else "") + name + if (entry.optBoolean("exists")) "" else "（新建）",
                            enabled = !busy, onClick = { openFile(name) }, modifier = Modifier.fillMaxWidth())
                    }
                }
                GaliaisTextField(
                    value = fileDraft,
                    onValueChange = { fileDraft = it },
                    label = { Text("配置文件相对路径") },
                    singleLine = true,
                    enabled = !busy,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("可新建规则、命令或子代理文件：$directories", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                SecondaryPillButton("打开／新建", enabled = !busy && fileDraft.isNotBlank(), onClick = { openFile(fileDraft.trim()) })
            }
            if (error.isNotEmpty()) Text(error, color = G.danger, style = MaterialTheme.typography.bodySmall)
            if (message.isNotEmpty()) Text(message, color = G.success, style = MaterialTheme.typography.bodySmall)
            document?.let { doc ->
                SectionLabel(file + if (dirty) " · 未保存" else "")
                if (doc.optString("format") != "text") {
                    AgentOptionChips("编辑方式", listOf("source" to "源码", "visual" to "可视化"), if (visual) "visual" else "source") { mode ->
                        if (mode == "visual") run {
                            val result = app.runtime.hubRequest("agentConfig/validate", params())
                            fields = result.arr("fields").objects(); visual = true
                        } else visual = false
                    }
                }
                if (visual && doc.optString("format") != "text") {
                    Text("表单修改会重排格式；保留注释请在源码模式编辑。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(fields, key = { it.optString("pointer") }, contentType = { "config-field" }) { field ->
                            CrispCard(onClick = { if (!busy) fieldEditor = field }) {
                                Text(field.optString("pointer"), style = MaterialTheme.typography.labelMedium, color = G.ink)
                                val sensitive = SENSITIVE_CONFIG_KEY_RE.containsMatchIn(field.optString("pointer"))
                                Text(if (sensitive) "••••••（点击编辑）" else field.optString("value").take(180),
                                    style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 3)
                            }
                        }
                    }
                    SecondaryPillButton("添加配置字段", enabled = !busy, onClick = { fieldEditor = jsonOf("pointer" to "/", "kind" to "string", "value" to "") })
                } else {
                    GaliaisTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        label = { Text("${doc.optString("format").uppercase()} 内容") },
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 260.dp, max = 500.dp),
                        textStyle = LocalTextStyle.current.copy(fontFamily = Mono),
                        enabled = !busy,
                    )
                }
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = "保存配置",
                        solid = true,
                        enabled = !busy && (dirty || !doc.optBoolean("exists")),
                        onClick = {
                            run { accept(app.runtime.hubRequest("agentConfig/write", params())); message = "已保存并备份旧版，新会话生效。" }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    SolActionStrip(spacing = 8.dp) {
                        SolButton(
                            text = "校验",
                            enabled = !busy,
                            onClick = {
                                run { app.runtime.hubRequest("agentConfig/validate", params()); message = "格式校验通过。" }
                            },
                            variant = SolButtonVariant.Tonal,
                            tone = SolTone.Neutral,
                            size = SolSize.Sm,
                        )
                        SolButton(
                            text = "重新读取",
                            enabled = !busy,
                            onClick = { openFile(file) },
                            variant = SolButtonVariant.Tonal,
                            tone = SolTone.Neutral,
                            size = SolSize.Sm,
                        )
                        SolButton(
                            text = "恢复备份",
                            enabled = !busy && doc.optBoolean("hasBackup"),
                            onClick = { restorePrompt = true },
                            variant = SolButtonVariant.Tonal,
                            tone = SolTone.Warning,
                            size = SolSize.Sm,
                        )
                    }
                    SecondaryPillButton(
                        text = "重新加载 Agent 使配置生效",
                        enabled = !busy && !dirty,
                        onClick = {
                            if (agentId == "antigravity") run {
                                app.runtime.hubRequest("agentConfig/reload", jsonOf("agentId" to agentId))
                                message = "已释放旧进程，下次发送消息读取新配置"
                            } else app.conversations.cliUpdates.reloadEngine(agentId)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
    if (pending != null) {
        GaliaisConfirmDialog(
            title = "放弃未保存的修改？",
            message = "当前草稿尚未写入配置文件。",
            confirmText = "放弃修改",
            danger = true,
            dismissText = "继续编辑",
            onConfirm = { val action = pending; pending = null; action?.invoke() },
            onDismiss = { pending = null },
        )
    }
    if (restorePrompt) {
        GaliaisConfirmDialog(
            title = "恢复上一个版本？",
            message = "将替换当前配置和未保存草稿，当前磁盘版本会备份。",
            confirmText = "恢复",
            onConfirm = {
                restorePrompt = false
                run { accept(app.runtime.hubRequest("agentConfig/restore", params())); message = "已恢复上一个版本" }
            },
            onDismiss = { restorePrompt = false },
        )
    }
    fieldEditor?.let { field ->
        ConfigFieldDialog(field, busy, error, onDismiss = { fieldEditor = null }) { pointer, kind, value, remove ->
            run {
                val result = app.runtime.hubRequest("agentConfig/editField", params().put("pointer", pointer).put("kind", kind).put("value", value).put("remove", remove))
                draft = result.optString("content"); fields = result.arr("fields").objects(); fieldEditor = null
            }
        }
    }
}

@Composable
private fun ConfigFieldDialog(field: JSONObject, busy: Boolean, error: String, onDismiss: () -> Unit, onApply: (String, String, String, Boolean) -> Unit) {
    var pointer by remember(field) { mutableStateOf(field.optString("pointer")) }
    var kind by remember(field) { mutableStateOf(field.optString("kind")) }
    var value by remember(field) { mutableStateOf(field.optString("value")) }
    GaliaisAlertDialog(
        title = "编辑配置字段",
        onDismissRequest = { if (!busy) onDismiss() },
        confirmButton = {
            CompactActionButton(text = "应用到草稿", primary = true, enabled = !busy, onClick = { onApply(pointer, kind, value, false) })
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                CompactActionButton(text = "删除字段", danger = true, enabled = !busy, onClick = { onApply(pointer, kind, value, true) })
                CompactActionButton(text = "取消", ghost = true, enabled = !busy, onClick = onDismiss)
            }
        },
    ) {
        if (error.isNotEmpty()) Text(error, color = G.danger, style = MaterialTheme.typography.bodySmall)
        GaliaisTextField(
            value = pointer,
            onValueChange = { pointer = it },
            label = { Text("字段路径，如 /permissions/allow") },
            enabled = !busy,
            singleLine = true,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        AgentOptionChips("类型", listOf("string" to "文本", "boolean" to "开关", "literal" to "数值／数组／对象"), kind) {
            if (it != null) {
                kind = it
                if (it == "boolean") value = "false"
            }
        }
        if (kind == "boolean") {
            GaliaisSwitch(checked = value == "true", onCheckedChange = { value = it.toString() }, enabled = !busy)
        } else {
            GaliaisTextField(
                value = value,
                onValueChange = { value = it },
                label = { Text(if (kind == "string") "值" else "原格式的值，如 1000 或 [\"read\"]") },
                enabled = !busy,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp),
            )
        }
    }
}
