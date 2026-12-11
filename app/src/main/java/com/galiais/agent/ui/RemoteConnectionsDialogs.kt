package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.engine.RemoteQrParser
import com.galiais.agent.engine.ParsedRemoteQr
import com.galiais.agent.engine.RemoteEndpointConfig
import com.galiais.agent.engine.RemoteEndpointKind
import com.galiais.agent.engine.SshHostConfig

@Composable
internal fun AddRemoteEndpointDialog(
    initial: RemoteEndpointConfig? = null,
    onDismiss: () -> Unit,
    onSave: (RemoteEndpointConfig, Boolean) -> Unit,
) {
    var selectedKind by remember(initial) { mutableStateOf(initial?.kind ?: RemoteEndpointKind.CODEX_WS) }
    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var url by remember(initial) {
        mutableStateOf(
            if (initial?.kind == RemoteEndpointKind.CODEX_DAEMON) initial.socketPath
            else initial?.url.orEmpty(),
        )
    }
    var sshHost by remember(initial) { mutableStateOf(initial?.sshHost.orEmpty()) }
    var sshUser by remember(initial) { mutableStateOf(initial?.sshUser.orEmpty()) }
    var sshPort by remember(initial) { mutableStateOf((initial?.sshPort ?: 22).toString()) }
    var remoteCwd by remember(initial) { mutableStateOf(initial?.remoteCwd.orEmpty()) }
    var sessionId by remember(initial) { mutableStateOf(initial?.sessionId.orEmpty()) }
    var bearerToken by remember(initial) { mutableStateOf(initial?.bearerToken.orEmpty()) }
    var pubKey by remember(initial) { mutableStateOf(initial?.desktopHostPubKey.orEmpty()) }

    GaliaisAlertDialog(
        title = if (initial != null) "确认桌面端连接" else "新增电脑桌面端连接",
        onDismissRequest = onDismiss,
        confirmButton = {
            PrimaryPillButton("保存并连入", onClick = {
                val cleanToken = bearerToken.trim()
                val ep = RemoteEndpointConfig(
                    id = initial?.id.orEmpty(),
                    engine = selectedKind.engine,
                    kind = selectedKind,
                    name = name.ifBlank { selectedKind.label },
                    url = if (selectedKind == RemoteEndpointKind.CODEX_DAEMON) "" else url.trim(),
                    socketPath = if (selectedKind == RemoteEndpointKind.CODEX_DAEMON) url.trim() else "",
                    sshHost = sshHost.trim(),
                    sshUser = sshUser.trim(),
                    sshPort = sshPort.toIntOrNull()?.takeIf { it in 1..65535 } ?: 22,
                    remoteCwd = remoteCwd.trim(),
                    sessionId = sessionId.trim(),
                    bearerToken = cleanToken,
                    accountAuth = selectedKind == RemoteEndpointKind.CLAUDE_CCR && cleanToken.isBlank(),
                    webUrl = initial?.webUrl.orEmpty(),
                    desktopHostPubKey = pubKey.trim(),
                )
                onSave(ep, true)
            })
        },
        dismissButton = {
            SecondaryPillButton("取消", onClick = onDismiss)
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                RemoteEndpointKind.entries.filter { it !in setOf(RemoteEndpointKind.ANTIGRAVITY_REMOTE_CONTROL, RemoteEndpointKind.ANTIGRAVITY_DESKTOP_HOST) }.forEach { k ->
                    SelectableChip(
                        text = k.label,
                        selected = k == selectedKind,
                        onClick = { selectedKind = k },
                    )
                }
            }
            Text(selectedKind.subtitle, style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
            GaliaisTextField(value = name, onValueChange = { name = it }, label = { Text("显示名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            when (selectedKind) {
                RemoteEndpointKind.CODEX_WS -> {
                    GaliaisTextField(value = url, onValueChange = { url = it }, label = { Text("WebSocket 地址 (ws://host:4500)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    GaliaisTextField(
                        value = bearerToken,
                        onValueChange = { bearerToken = it },
                        label = { Text("认证令牌（选填，配合 --ws-auth 使用）") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                RemoteEndpointKind.CODEX_DAEMON -> {
                    GaliaisTextField(value = url, onValueChange = { url = it }, label = { Text("Daemon Socket 路径（留空用默认）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
                RemoteEndpointKind.CLAUDE_CCR -> {
                    GaliaisTextField(value = sessionId, onValueChange = { sessionId = it }, label = { Text("桌面 CCR Session ID (cse_* / session_*)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    GaliaisTextField(value = url, onValueChange = { url = it }, label = { Text("API 基址（默认 https://api.anthropic.com）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    GaliaisTextField(
                        value = bearerToken,
                        onValueChange = { bearerToken = it },
                        label = { Text("OAuth / Session Token（留空自动复用已登录 Claude 账号）") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                RemoteEndpointKind.ANTIGRAVITY_DESKTOP_HOST -> {
                    GaliaisTextField(value = pubKey, onValueChange = { pubKey = it }, label = { Text("DesktopHost ECDSA P-256 公钥") }, modifier = Modifier.fillMaxWidth())
                }
                else -> {
                    GaliaisTextField(value = sshHost, onValueChange = { sshHost = it }, label = { Text("SSH 主机或 ~/.ssh/config 别名") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GaliaisTextField(value = sshUser, onValueChange = { sshUser = it }, label = { Text("用户名") }, singleLine = true, modifier = Modifier.weight(1f))
                        GaliaisTextField(value = sshPort, onValueChange = { sshPort = it.filter(Char::isDigit) }, label = { Text("端口") }, singleLine = true, modifier = Modifier.weight(0.6f))
                    }
                    GaliaisTextField(value = remoteCwd, onValueChange = { remoteCwd = it }, label = { Text("电脑端项目目录（选填）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
internal fun QuickSshDesktopDialog(
    hosts: List<SshHostConfig>,
    onDismiss: () -> Unit,
    onCreate: (RemoteEndpointConfig) -> Unit,
) {
    var selectedHostId by remember(hosts) { mutableStateOf(hosts.firstOrNull()?.id.orEmpty()) }
    var selectedEngine by remember { mutableStateOf("codex") }
    var remoteCwd by remember(selectedHostId) {
        mutableStateOf(hosts.firstOrNull { it.id == selectedHostId }?.defaultPath.orEmpty())
    }
    val chosenHost = hosts.firstOrNull { it.id == selectedHostId }

    GaliaisAlertDialog(
        title = "从已保存 SSH 主机快连桌面",
        onDismissRequest = onDismiss,
        confirmButton = {
            PrimaryPillButton("保存并连入", enabled = chosenHost != null, onClick = {
                val h = chosenHost ?: return@PrimaryPillButton
                val kind = when (selectedEngine) {
                    "claude" -> RemoteEndpointKind.CLAUDE_SSH
                    "antigravity" -> RemoteEndpointKind.ANTIGRAVITY_SSH
                    else -> RemoteEndpointKind.CODEX_SSH
                }
                val engTitle = when (selectedEngine) {
                    "claude" -> "Claude"
                    "antigravity" -> "Antigravity"
                    else -> "Codex"
                }
                val identityPath = h.keyName.trim().takeIf { h.authType == "key" && it.isNotBlank() }
                    ?.let { if (it.startsWith("/")) it else "~/.ssh/$it" }
                    .orEmpty()
                onCreate(
                    RemoteEndpointConfig(
                        engine = selectedEngine,
                        kind = kind,
                        name = "$engTitle · ${h.name.ifBlank { h.host }}",
                        sshHost = h.host,
                        sshUser = h.user,
                        sshPort = h.port,
                        sshIdentityFile = identityPath,
                        remoteCwd = remoteCwd.trim(),
                        localOnlyGuard = true,
                    ),
                )
            })
        },
        dismissButton = { SecondaryPillButton("取消", onClick = onDismiss) },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("选择电脑端 Agent 引擎", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium, color = G.ink)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("codex" to "Codex", "claude" to "Claude Code", "antigravity" to "Antigravity").forEach { (id, label) ->
                    SelectableChip(
                        text = label,
                        selected = selectedEngine == id,
                        onClick = { selectedEngine = id },
                    )
                }
            }
            Text("选择已保存的电脑 SSH 主机", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium, color = G.ink)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                hosts.forEach { h ->
                    val label = h.name.ifBlank { "${h.user}@${h.host}" }
                    SelectableChip(
                        text = label,
                        selected = selectedHostId == h.id,
                        onClick = { selectedHostId = h.id },
                    )
                }
            }
            chosenHost?.let { h ->
                Text(
                    "${h.user}@${h.host}:${h.port}",
                    fontFamily = Mono,
                    fontSize = 11.sp,
                    color = G.inkMuted,
                )
            }
            GaliaisTextField(
                value = remoteCwd,
                onValueChange = { remoteCwd = it },
                label = { Text("电脑端工作目录（选填）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
internal fun QrParsedActionDialog(
    parsed: ParsedRemoteQr.OpenWeb,
    onDismiss: () -> Unit,
    onOpenBrowser: (String) -> Unit,
) {
    GaliaisAlertDialog(
        title = parsed.label,
        onDismissRequest = onDismiss,
        confirmButton = {
            if (RemoteQrParser.officialWebService(parsed.webUrl) == parsed.engine) {
                PrimaryPillButton("打开官方远控页", onClick = {
                    if (RemoteQrParser.officialWebService(parsed.webUrl) == parsed.engine) onOpenBrowser(parsed.webUrl)
                })
            }
        },
        dismissButton = { SecondaryPillButton("关闭", onClick = onDismiss) },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(parsed.detail, style = MaterialTheme.typography.bodySmall, color = G.ink)
            Text(parsed.webUrl, fontFamily = Mono, fontSize = 11.sp, color = G.accent)
        }
    }
}
