package com.galiais.agent.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.galiais.agent.BuildConfig
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.R
import com.galiais.agent.engine.DEFAULT_WORKSPACE
import com.galiais.agent.engine.delegationDefaults
import com.galiais.agent.engine.formatDelegationRouteSummary

/** 工作区与会话设置子页面。 */
@Composable
fun WorkspaceSettingsScreen(app: GaliaisApplication, snackbar: SnackbarHostState, onBack: () -> Unit) {
    val settings by app.settings.state.collectAsState()
    var cwdDraft by remember(settings.defaultCwd) { mutableStateOf(settings.defaultCwd) }
    var showDelegationConfig by remember { mutableStateOf(false) }
    if (showDelegationConfig) DelegationConfigSheet(
        app, "默认子代理配置", settings.delegationDefaults(),
        onDismiss = { showDelegationConfig = false },
        onSave = { override, _ ->
            app.settings.setDelegationDefaults(override.agentId, override.providerId, override.model, override.effort, override.serviceTier)
            showDelegationConfig = false
        },
    )

    SubPageScaffold(title = "工作区与会话", onBack = onBack, snackbar = snackbar) {
        SectionLabel("默认工作区")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                GaliaisTextField(
                    value = cwdDraft,
                    onValueChange = { cwdDraft = it },
                    label = { Text("默认工作目录（Linux 路径）") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = "保存目录",
                        enabled = cwdDraft.trim().startsWith("/") && cwdDraft.trim() != settings.defaultCwd,
                        onClick = {
                            val normalized = cwdDraft.trim().trimEnd('/').ifEmpty { "/" }
                            app.settings.setDefaultCwd(normalized)
                            app.conversations.notify("已更新默认工作目录：$normalized")
                        },
                    )
                    if (settings.defaultCwd != DEFAULT_WORKSPACE) {
                        SecondaryPillButton("恢复默认", onClick = {
                            app.settings.setDefaultCwd(DEFAULT_WORKSPACE)
                            cwdDraft = DEFAULT_WORKSPACE
                        })
                    }
                }
            }
        }

        SectionLabel("Agent 协作")
        CrispCard(padding = PaddingValues(0.dp)) {
            androidx.compose.foundation.layout.Box(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                SettingsToggleRow(
                    title = "允许跨 Agent 委派",
                    subtitle = "允许创建独立子会话，遵循会话权限与目录信任",
                    checked = settings.delegationEnabled,
                    onCheckedChange = app.settings::setDelegationEnabled,
                )
            }
            Hairline(Modifier.padding(horizontal = 14.dp))
            SettingsNavRow(
                icon = GaliaisIcons.GitBranch,
                title = "默认子代理 Agent / 模型",
                subtitle = formatDelegationRouteSummary(null, settings),
                onClick = { showDelegationConfig = true },
            )
        }

        SectionLabel("引擎推理摘要显示")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Codex 推理摘要", style = MaterialTheme.typography.titleSmall, color = G.ink)
                    SegmentedPillBar(
                        options = listOf("auto" to "自动", "concise" to "简明", "detailed" to "详细", "none" to "关闭"),
                        selected = settings.reasoningSummary,
                        onSelect = app.settings::setReasoningSummary,
                    )
                }
                Hairline()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Claude Code 推理摘要", style = MaterialTheme.typography.titleSmall, color = G.ink)
                    SegmentedPillBar(
                        options = listOf("summarized" to "显示", "omitted" to "隐藏"),
                        selected = settings.claudeThinkingDisplay,
                        onSelect = app.settings::setClaudeThinkingDisplay,
                    )
                }
            }
        }
    }
}

@Composable
fun AboutSettingsScreen(
    snackbar: SnackbarHostState,
    onNavigate: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    SubPageScaffold(title = "关于 Solbraid", onBack = onBack, snackbar = snackbar) {
        CrispCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Image(
                    painter = painterResource(R.drawable.ic_solbraid_brand),
                    contentDescription = null,
                    modifier = Modifier.size(48.dp),
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Solbraid", style = MaterialTheme.typography.headlineSmall, color = G.ink, fontWeight = FontWeight.Bold)
                    Text("Android 上的 AI 编程与终端工具", style = MaterialTheme.typography.bodyMedium, color = G.inkMuted)
                    Text("版本 ${BuildConfig.VERSION_NAME} · 构建 ${BuildConfig.VERSION_CODE}", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    Text("Fork ${BuildConfig.FORK_VERSION_NAME} (${BuildConfig.FORK_VERSION_CODE})", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                }
            }
        }

        SectionLabel("Agent 参考版本（Codex 随包内置，其余应用内下载）")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AgentVersionRow("Codex", BuildConfig.BUNDLED_CODEX_VERSION)
                AgentVersionRow("Claude Code", BuildConfig.BUNDLED_CLAUDE_VERSION)
                AgentVersionRow("Antigravity CLI", BuildConfig.BUNDLED_ANTIGRAVITY_VERSION)
                SecondaryPillButton("管理 Agent", onClick = { onNavigate("settings/agents") })
            }
        }

        CrispCard(padding = PaddingValues(0.dp)) {
            SettingsNavRow(
                icon = GaliaisIcons.Globe,
                title = "GitHub 仓库",
                subtitle = SOLBRAID_REPO_URL.removePrefix("https://"),
                iconTint = G.accent,
                iconBg = G.accentContainer,
                onClick = { openExternalBrowserUrl(context, SOLBRAID_REPO_URL) },
            )
            Hairline(Modifier.padding(start = 66.dp))
            SettingsNavRow(
                icon = GaliaisIcons.FileLines,
                title = "用户协议",
                subtitle = "服务条款与数据使用",
                iconTint = G.inkMuted,
                iconBg = G.surfaceSubtle,
                onClick = { onNavigate("settings/about/agreement") },
            )
            Hairline(Modifier.padding(start = 66.dp))
            SettingsNavRow(
                icon = GaliaisIcons.BookOpen,
                title = "开源许可",
                subtitle = "项目与第三方组件许可证",
                iconTint = G.inkMuted,
                iconBg = G.surfaceSubtle,
                onClick = { onNavigate("settings/about/licenses") },
            )
        }
    }
}

@Composable
private fun AgentVersionRow(name: String, version: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(name, style = MaterialTheme.typography.bodyMedium, color = G.ink, modifier = Modifier.weight(1f))
        Text(version, fontFamily = Mono, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, modifier = Modifier.weight(1f), textAlign = TextAlign.End)
    }
}
