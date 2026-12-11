package com.galiais.agent.ui

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.cleanStr
import kotlinx.coroutines.launch

internal fun accountAuthModeLabel(rawMode: String?): String = when (rawMode?.trim()?.lowercase()) {
    "consumer", "oauth-personal" -> "Google 个人"
    "enterprise", "business", "oauth-business" -> "Enterprise"
    "gemini-api-key" -> "Gemini Key"
    "agent-platform" -> "Agent Platform"
    "claude.ai" -> "Claude.ai"
    "chatgpt" -> "ChatGPT"
    "apikey", "api_key" -> "API Key"
    "oauth" -> "OAuth"
    else -> rawMode?.trim().orEmpty().takeIf { it.isNotEmpty() && !it.equals("none", true) && !it.equals("null", true) }.orEmpty()
}

internal enum class AccountTierTone { PREMIUM, PAID, STANDARD }

internal fun accountTierLabel(rawTier: String?): String {
    val clean = rawTier?.trim().orEmpty()
    if (clean.isEmpty() || clean.equals("null", true) || clean.equals("undefined", true) || clean.equals("none", true)) return ""
    val lower = clean.lowercase()
    return when {
        Regex("""(?:^|[\s_-])g1[-_]?ultra|\bultra\b""").containsMatchIn(lower) -> "Ultra"
        Regex("""\bmax\b|_max_""").containsMatchIn(lower) -> when {
            lower.contains("20x") -> "Max 20x"
            lower.contains("5x") -> "Max 5x"
            else -> "Max"
        }
        Regex("""(?:^|[\s_-])g1[-_]?pro|google\s*ai\s*pro|\bpro\b""").containsMatchIn(lower) -> "Pro"
        Regex("""\bplus\b""").containsMatchIn(lower) -> "Plus"
        Regex("""\bteam\b""").containsMatchIn(lower) -> "Team"
        Regex("""\benterprise\b""").containsMatchIn(lower) -> "Enterprise"
        Regex("""\bstandard\b""").containsMatchIn(lower) -> "Standard"
        Regex("""\bedu\b""").containsMatchIn(lower) -> "Edu"
        Regex("""\bfree(?:[-_\s]?tier)?\b|\blegacy[-_\s]?tier\b""").containsMatchIn(lower) -> "Free"
        lower == "antigravity" || lower == "gemini" || lower == "default" || lower == "unknown" -> ""
        else -> clean
    }
}

internal fun accountTierTone(tierLabel: String): AccountTierTone = when {
    tierLabel.equals("Ultra", true) || tierLabel.startsWith("Max", true) -> AccountTierTone.PREMIUM
    tierLabel.equals("Pro", true) || tierLabel.equals("Plus", true) ||
        tierLabel.equals("Team", true) || tierLabel.equals("Enterprise", true) -> AccountTierTone.PAID
    else -> AccountTierTone.STANDARD
}

@Composable
internal fun AccountPoolSaveCurrentSheet(
    app: GaliaisApplication,
    agentId: String,
    initialAlias: String,
    initialNote: String,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var alias by remember { mutableStateOf(initialAlias) }
    var note by remember { mutableStateOf(initialNote) }
    var busy by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    GaliaisSheetScaffold(
        title = "保存当前凭据",
        subtitle = "将当前生效的登录凭据完整落盘到多账号保险库",
        onDismiss = { if (!busy) onDismiss() },
        footer = {
            SecondaryPillButton("取消", enabled = !busy, onClick = onDismiss)
            PrimaryPillButton(
                text = if (busy) "正在保存…" else "保存凭据",
                enabled = !busy,
                modifier = Modifier.weight(1f),
                onClick = {
                    busy = true
                    errorText = null
                    scope.launch {
                        runCatching { app.conversations.hub.saveCurrentAccount(agentId, alias, note) }
                            .onSuccess { res ->
                                busy = false
                                if (res.optBoolean("ok")) {
                                    app.conversations.notify("已保存当前账号凭据")
                                    onSaved()
                                } else {
                                    errorText = res.cleanStr("error") ?: "未检测到有效登录凭据"
                                }
                            }
                            .onFailure { err ->
                                busy = false
                                errorText = err.message ?: "保存失败"
                            }
                    }
                },
            )
        },
    ) {
        GaliaisTextField(
            value = alias,
            onValueChange = { alias = it },
            label = { Text("账号别名") },
            placeholder = { Text("留空默认使用邮箱或账号标识") },
            singleLine = true,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        GaliaisTextField(
            value = note,
            onValueChange = { note = it },
            label = { Text("备注") },
            placeholder = { Text("可选，如：主力号、团队号、备用额度") },
            singleLine = true,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        if (!errorText.isNullOrBlank()) {
            Text(errorText!!, style = MaterialTheme.typography.bodySmall, color = G.danger)
        }
    }
}

@Composable
internal fun AccountPoolAddSheet(
    app: GaliaisApplication,
    agentId: String,
    onDismiss: () -> Unit,
    onPrepared: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var alias by remember { mutableStateOf("") }
    var expectedEmail by remember { mutableStateOf("") }
    var clearLive by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    GaliaisSheetScaffold(
        title = "新增隔离账号",
        subtitle = "自动备份当前账号并准备录入新账号，支持防串号校验",
        onDismiss = { if (!busy) onDismiss() },
        footer = {
            SecondaryPillButton("取消", enabled = !busy, onClick = onDismiss)
            PrimaryPillButton(
                text = if (busy) "准备中…" else "开始录入",
                enabled = !busy,
                modifier = Modifier.weight(1f),
                onClick = {
                    busy = true
                    errorText = null
                    scope.launch {
                        runCatching {
                            app.conversations.hub.prepareAccountAdd(
                                agentId = agentId,
                                alias = alias.trim().takeIf { it.isNotEmpty() },
                                expectedEmail = expectedEmail.trim().takeIf { it.isNotEmpty() },
                                clearLive = clearLive,
                            )
                        }.onSuccess {
                            busy = false
                            app.conversations.notify("已备份原账号，请在上方完成新账号登录")
                            onPrepared()
                        }.onFailure { err ->
                            busy = false
                            errorText = err.message ?: "准备新增失败"
                        }
                    }
                },
            )
        },
    ) {
        GaliaisTextField(
            value = alias,
            onValueChange = { alias = it },
            label = { Text("新账号别名") },
            placeholder = { Text("可选，如：工作号、备用号") },
            singleLine = true,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        GaliaisTextField(
            value = expectedEmail,
            onValueChange = { expectedEmail = it.trim() },
            label = { Text("预期邮箱") },
            placeholder = { Text("可选，填写后若登录了其他邮箱将自动拦截防串号") },
            singleLine = true,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        CrispCard(padding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
            SettingsToggleRow(
                title = "先清空当前实时凭据",
                subtitle = "确保 OAuth 流程重新拉起账号选择页，原账号已自动备份可随时回滚",
                checked = clearLive,
                onCheckedChange = { clearLive = it },
            )
        }
        if (!errorText.isNullOrBlank()) {
            Text(errorText!!, style = MaterialTheme.typography.bodySmall, color = G.danger)
        }
    }
}

@Composable
internal fun AccountPoolEditSheet(
    app: GaliaisApplication,
    agentId: String,
    slotKey: String,
    initialAlias: String,
    initialNote: String,
    initialDisabled: Boolean,
    initialPriority: Int,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var alias by remember { mutableStateOf(initialAlias) }
    var note by remember { mutableStateOf(initialNote) }
    var disabled by remember { mutableStateOf(initialDisabled) }
    var pinned by remember { mutableStateOf(initialPriority > 0) }
    var busy by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    GaliaisSheetScaffold(
        title = "编辑账号槽位",
        subtitle = slotKey,
        onDismiss = { if (!busy) onDismiss() },
        footer = {
            SecondaryPillButton("取消", enabled = !busy, onClick = onDismiss)
            PrimaryPillButton(
                text = if (busy) "正在保存…" else "保存修改",
                enabled = !busy,
                modifier = Modifier.weight(1f),
                onClick = {
                    busy = true
                    errorText = null
                    scope.launch {
                        runCatching {
                            app.conversations.hub.updateAccount(
                                agentId = agentId,
                                key = slotKey,
                                alias = alias.trim(),
                                note = note.trim(),
                                disabled = disabled,
                                priority = if (pinned) 10 else 0,
                            )
                        }.onSuccess {
                            busy = false
                            app.conversations.notify("已更新账号信息")
                            onSaved()
                        }.onFailure { err ->
                            busy = false
                            errorText = err.message ?: "更新失败"
                        }
                    }
                },
            )
        },
    ) {
        GaliaisTextField(
            value = alias,
            onValueChange = { alias = it },
            label = { Text("显示别名") },
            singleLine = true,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        GaliaisTextField(
            value = note,
            onValueChange = { note = it },
            label = { Text("备注") },
            placeholder = { Text("如：主力开发、团队订阅、仅备用") },
            singleLine = true,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        CrispCard(padding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsToggleRow(
                    title = "置顶优先轮换",
                    subtitle = "在账号列表中靠前展示并在一键轮换时优先选中",
                    checked = pinned,
                    onCheckedChange = { pinned = it },
                )
                Hairline()
                SettingsToggleRow(
                    title = "停用此账号",
                    subtitle = "保留凭据但跳过自动轮换与快捷切换",
                    checked = disabled,
                    onCheckedChange = { disabled = it },
                )
            }
        }
        if (!errorText.isNullOrBlank()) {
            Text(errorText!!, style = MaterialTheme.typography.bodySmall, color = G.danger)
        }
    }
}

@Composable
internal fun AccountPoolBackupImportSheet(
    app: GaliaisApplication,
    agentId: String,
    onDismiss: () -> Unit,
    onImported: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    var tab by remember { mutableIntStateOf(0) }
    var exportAllAgents by remember { mutableStateOf(false) }
    var exportJson by remember { mutableStateOf("") }
    var exportSlotCount by remember { mutableIntStateOf(0) }
    var loadingExport by remember { mutableStateOf(false) }

    var importRaw by remember { mutableStateOf("") }
    var importAlias by remember { mutableStateOf("") }
    var importNote by remember { mutableStateOf("") }
    var activateAfterImport by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(tab, exportAllAgents) {
        if (tab != 0) return@LaunchedEffect
        loadingExport = true
        errorText = null
        runCatching {
            app.conversations.hub.exportAccountBackup(if (exportAllAgents) null else agentId)
        }.onSuccess { res ->
            exportJson = res.cleanStr("json").orEmpty()
            exportSlotCount = res.optJSONObject("backup")?.optInt("totalSlots", 0) ?: 0
            loadingExport = false
        }.onFailure { err ->
            loadingExport = false
            errorText = err.message ?: "生成备份失败"
        }
    }

    GaliaisSheetScaffold(
        title = "凭据备份与导入",
        subtitle = "支持完整多账号备份迁移及原始凭据 JSON 直接入池",
        onDismiss = { if (!busy) onDismiss() },
        footer = {
            SecondaryPillButton("关闭", enabled = !busy, onClick = onDismiss)
            if (tab == 0) {
                PrimaryPillButton(
                    text = "复制备份 JSON",
                    enabled = exportJson.isNotBlank() && !loadingExport,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        scope.launch {
                            clipboard.setClipEntry(ClipData.newPlainText("solbraid-account-backup", exportJson).toClipEntry())
                            app.conversations.notify("已复制 $exportSlotCount 个账号凭据备份，请妥善保管")
                        }
                    },
                )
            } else {
                PrimaryPillButton(
                    text = if (busy) "正在导入…" else "导入到账号池",
                    enabled = !busy && importRaw.isNotBlank(),
                    modifier = Modifier.weight(1f),
                    onClick = {
                        busy = true
                        errorText = null
                        scope.launch {
                            runCatching {
                                app.conversations.hub.importAccountBackup(
                                    rawJson = importRaw,
                                    agentId = agentId,
                                    alias = importAlias,
                                    note = importNote,
                                    overwrite = true,
                                    activate = activateAfterImport,
                                )
                            }.onSuccess { res ->
                                busy = false
                                val n = res.optInt("imported", 1)
                                app.conversations.notify("已成功导入 $n 个账号凭据")
                                onImported()
                            }.onFailure { err ->
                                busy = false
                                errorText = err.message ?: "导入失败"
                            }
                        }
                    },
                )
            }
        },
    ) {
        SegmentedPillBar(
            options = listOf(0 to "导出备份", 1 to "导入凭据"),
            selected = tab,
            onSelect = { tab = it; errorText = null },
            enabled = !busy,
        )
        if (tab == 0) {
            CrispCard(padding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                SettingsToggleRow(
                    title = "包含全部三 Agent 账号池",
                    subtitle = "开启后同时打包 Antigravity、Claude 与 Codex 全部已保存槽位",
                    checked = exportAllAgents,
                    onCheckedChange = { exportAllAgents = it },
                )
            }
            Text(
                if (loadingExport) "正在打包已保存的账号凭据…"
                else "共打包 $exportSlotCount 个账号槽位。备份包含登录令牌，请仅在可信设备间保存或传输。",
                style = MaterialTheme.typography.bodySmall,
                color = G.inkMuted,
            )
            if (exportJson.isNotBlank()) {
                CrispCard(background = G.codeBg, borderColor = G.codeBorder, padding = PaddingValues(10.dp)) {
                    Text(
                        exportJson.take(1200) + if (exportJson.length > 1200) "\n…" else "",
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                        color = G.codeInk,
                    )
                }
            }
        } else {
            GaliaisTextField(
                value = importRaw,
                onValueChange = { importRaw = it },
                label = { Text("备份或凭据内容") },
                placeholder = { Text("粘贴账号池备份 JSON、原始 oauth/auth.json 或 Codex API Key") },
                minLines = 5,
                maxLines = 10,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GaliaisTextField(
                    value = importAlias,
                    onValueChange = { importAlias = it },
                    label = { Text("别名") },
                    placeholder = { Text("可选") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    modifier = Modifier.weight(1f),
                )
                GaliaisTextField(
                    value = importNote,
                    onValueChange = { importNote = it },
                    label = { Text("备注") },
                    placeholder = { Text("可选") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    modifier = Modifier.weight(1f),
                )
            }
            CrispCard(padding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                SettingsToggleRow(
                    title = "导入后立即切换启用",
                    subtitle = "仅导入单个原始凭据时生效，立即写回为当前生效账号",
                    checked = activateAfterImport,
                    onCheckedChange = { activateAfterImport = it },
                )
            }
        }
        if (!errorText.isNullOrBlank()) {
            Text(errorText!!, style = MaterialTheme.typography.bodySmall, color = G.danger)
        }
    }
}
