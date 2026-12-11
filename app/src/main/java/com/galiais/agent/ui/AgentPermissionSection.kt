package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AgentPermissionState
import com.galiais.agent.engine.PERMISSION_CAPABLE_AGENTS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private fun permissionAgentLabel(agentId: String): String = when (agentId) {
    "pi" -> "Pi"
    "omp" -> "OMP"
    "opencode2", "opencode" -> "OpenCode"
    else -> agentId
}

private fun permissionConfigHint(agentId: String): String = when (agentId) {
    "pi" -> "写入 ~/.pi/agent/settings.json 的 defaultTools，新会话生效。"
    "omp" -> "写入 OMP config.yml 的 tools.approvalMode，新会话生效。"
    else -> "写入 opencode.json 的 permissions；完全访问模式仍会按会话临时覆盖。"
}

/**
 * Default permission policy of the external agents that have no Solbraid
 * settings editor. The runtime owns the preset -> native config mapping;
 * this card only renders it and asks for a change.
 */
@Composable
fun AgentPermissionSection(app: GaliaisApplication, agentId: String) {
    if (agentId !in PERMISSION_CAPABLE_AGENTS) return
    val runtime by app.runtime.snapshot.collectAsState()
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<AgentPermissionState?>(null) }
    var loading by remember { mutableStateOf(false) }
    var busyPreset by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf("") }
    var refreshTick by remember { mutableStateOf(0) }

    LaunchedEffect(runtime.ready, agentId, refreshTick) {
        if (!runtime.ready) {
            state = null
            return@LaunchedEffect
        }
        loading = true
        error = ""
        try {
            state = app.extensions.getAgentPermissions(agentId)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            error = e.message ?: "读取默认权限失败"
        } finally {
            loading = false
        }
    }

    SectionLabel("默认权限")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(GaliaisIcons.ShieldCheck, contentDescription = null, tint = G.accent, modifier = Modifier.size(18.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "${permissionAgentLabel(agentId)} 默认权限",
                        style = MaterialTheme.typography.titleSmall,
                        color = G.ink,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(permissionConfigHint(agentId), style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                }
                TagPill(
                    if (loading) "读取中…" else state?.currentLabel ?: "未配置",
                    fg = if (state?.preset == "full") G.warning else G.accent,
                    bg = if (state?.preset == "full") G.warningTint else G.accentContainer,
                )
            }

            if (!runtime.ready) {
                Text("启动本地运行环境后可读取和修改权限。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
            } else if (state != null) {
                val current = state!!
                if (current.detail.isNotBlank()) {
                    Text(current.detail, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    current.options.forEach { option ->
                        SelectableChip(
                            text = option.label,
                            selected = current.preset == option.id,
                            enabled = busyPreset == null,
                            onClick = {
                                busyPreset = option.id
                                error = ""
                                scope.launch {
                                    try {
                                        state = app.extensions.setAgentPermissions(agentId, option.id)
                                        app.conversations.notify("已更新 ${permissionAgentLabel(agentId)} 默认权限：${option.label}")
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (e: Exception) {
                                        error = e.message ?: "更新权限失败"
                                        app.conversations.notify("更新权限失败：${e.message ?: "请稍后重试"}")
                                    } finally {
                                        busyPreset = null
                                    }
                                }
                            },
                        )
                    }
                }
                if (current.effective.isNotBlank()) {
                    Text(
                        "当前写入：${current.effective}",
                        fontFamily = Mono,
                        fontSize = 11.sp,
                        color = G.inkSubtle,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (current.managed) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CompactActionButton(
                            text = if (busyPreset == "reset") "恢复中…" else "恢复原配置",
                            danger = true,
                            enabled = busyPreset == null,
                            onClick = {
                                busyPreset = "reset"
                                error = ""
                                scope.launch {
                                    try {
                                        state = app.extensions.resetAgentPermissions(agentId)
                                        app.conversations.notify("已恢复 ${permissionAgentLabel(agentId)} 原权限配置")
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (e: Exception) {
                                        error = e.message ?: "恢复权限失败"
                                        app.conversations.notify("恢复权限失败：${e.message ?: "请稍后重试"}")
                                    } finally {
                                        busyPreset = null
                                    }
                                }
                            },
                        )
                        Text("恢复首次接管前的值，其他设置保持不变。", style = MaterialTheme.typography.bodySmall, color = G.inkSubtle)
                    }
                }
            } else if (!loading) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("读取失败", style = MaterialTheme.typography.bodySmall, color = G.danger, modifier = Modifier.weight(1f))
                    CompactActionButton(text = "重试", tonal = true, onClick = { refreshTick++ })
                }
            }

            if (error.isNotBlank()) {
                Text(error, style = MaterialTheme.typography.bodySmall, color = G.danger)
            }
        }
    }
}
