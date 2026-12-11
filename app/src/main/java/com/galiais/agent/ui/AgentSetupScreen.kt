package com.galiais.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.engine.AgentManifest
import kotlinx.coroutines.launch

/** 首次启动引导：先确认下载镜像与代理，再让用户选择要安装的 Agent。 */
@Composable
fun AgentSetupScreen(app: GaliaisApplication) {
    val runtime by app.runtime.snapshot.collectAsState()
    val statuses by app.conversations.hub.statuses.collectAsState()
    val cliStates by app.conversations.cliUpdates.states.collectAsState()
    val scope = rememberCoroutineScope()
    var busyAgent by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(runtime.ready) {
        if (!runtime.ready) return@LaunchedEffect
        if (statuses.isEmpty()) {
            runCatching { app.conversations.hub.configureAndProbe() }
                .onFailure { error = "Agent 状态初始化失败：${it.message ?: "请重试"}" }
        }
        runCatching { app.conversations.cliUpdates.refresh() }
            .onFailure { if (error == null) error = "CLI 版本状态读取失败：${it.message ?: "请重试"}" }
    }

    fun finish() {
        app.settings.setAgentSetupCompleted(true)
    }

    val installing = busyAgent != null || statuses.values.any { it.installing } || cliStates.values.any { it.working }

    Surface(color = G.canvas, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("选择你的 Agent", style = MaterialTheme.typography.headlineSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                    Text(
                        "先确认下载来源，再按需安装。Codex 已随包内置，可跳过本页稍后配置。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = G.inkMuted,
                    )
                }

                CrispCard(padding = androidx.compose.foundation.layout.PaddingValues(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                if (runtime.ready) "本地运行环境已就绪" else "正在准备本地运行环境",
                                style = MaterialTheme.typography.titleSmall,
                                color = G.ink,
                            )
                            Text(
                                if (runtime.ready) "可以安装 Agent；国内网络建议使用镜像并确认代理。" else "环境准备完成后即可安装；也可以先配置网络并稍后设置。",
                                style = MaterialTheme.typography.bodySmall,
                                color = G.inkMuted,
                            )
                        }
                        if (!runtime.ready) {
                            PrimaryPillButton("启动", enabled = runtime.bound && !runtime.busy, onClick = app.runtime::start)
                        }
                    }
                }

                DownloadAccelerationCard(app = app)

                SectionHeader(title = "支持的 Agent")

                AgentCatalog.baseOnly().forEach { agent ->
                    AgentSetupCard(
                        app = app,
                        agent = agent,
                        runtimeReady = runtime.ready,
                        status = statuses[agent.id],
                        cliInstalled = cliStates[agent.id]?.installedVersion?.isNotBlank() == true || cliStates[agent.id]?.bundled == true,
                        cliWorking = cliStates[agent.id]?.working == true,
                        busyAgent = busyAgent,
                        onInstall = { manifest ->
                            scope.launch {
                                busyAgent = manifest.id
                                error = null
                                try {
                                    app.conversations.hub.install(manifest)
                                    app.conversations.hub.refreshStatuses(manifest.id)
                                    app.conversations.notify("${manifest.name} 安装完成")
                                } catch (cancel: kotlinx.coroutines.CancellationException) {
                                    throw cancel
                                } catch (failure: Exception) {
                                    error = "${manifest.name} 安装失败：${failure.message ?: "请重试"}"
                                } finally {
                                    busyAgent = null
                                }
                            }
                        },
                    )
                }

                Text(
                    "OMP 需要先安装 Bun 运行时，再安装 OMP npm 包；首次安装下载与解包时间较长。",
                    style = MaterialTheme.typography.labelSmall,
                    color = G.inkMuted,
                )
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = G.danger)
                }
                Spacer(Modifier.height(8.dp))
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .background(G.surface)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (installing) {
                    Text("安装进行中，完成后即可进入 Solbraid。", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                }
                PrimaryPillButton("完成，进入 Solbraid", onClick = ::finish, enabled = !installing, modifier = Modifier.fillMaxWidth())
                SecondaryPillButton("稍后设置", onClick = ::finish, enabled = !installing, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun AgentSetupCard(
    app: GaliaisApplication,
    agent: AgentManifest,
    runtimeReady: Boolean,
    status: com.galiais.agent.engine.AgentRuntimeStatus?,
    cliInstalled: Boolean,
    cliWorking: Boolean,
    busyAgent: String?,
    onInstall: (AgentManifest) -> Unit,
) {
    val hubInstallable = agent.id in setOf("opencode2", "pi", "omp")
    val installed = when (agent.id) {
        "codex" -> true
        "claude", "antigravity" -> cliInstalled
        else -> status?.installed == true
    }
    val installing = status?.installing == true || cliWorking || busyAgent == agent.id
    val sizeLabel = when (agent.id) {
        "codex" -> "随包内置 · 更新约 159 MB"
        "claude" -> "约 157 MB"
        "antigravity" -> "约 102 MB（需要代理）"
        "opencode2" -> "约 131 MB"
        "pi" -> "约 28 MB"
        "omp" -> "下载约 100 MB · 落盘约 436 MB（含 Bun）"
        else -> ""
    }

    CrispCard(padding = androidx.compose.foundation.layout.PaddingValues(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AgentAppIcon(engine = agent.engineKind, size = 38.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(agent.name, style = MaterialTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                    TagPill(agent.vendor, fg = G.inkMuted, bg = G.surfaceSubtle)
                }
                Text(sizeLabel, style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
            }
            when {
                installing -> TagPill("安装中…", fg = G.warning, bg = G.warningTint)
                installed -> TagPill("已就绪", fg = G.success, bg = G.successTint)
                hubInstallable -> PrimaryPillButton(
                    text = "安装",
                    enabled = runtimeReady && busyAgent == null,
                    onClick = { onInstall(agent) },
                )
                else -> TagPill("在下方安装", fg = G.inkMuted, bg = G.surfaceSubtle)
            }
        }
        if (agent.id in setOf("codex", "claude", "antigravity")) {
            Spacer(Modifier.height(8.dp))
            if (runtimeReady) {
                CliUpdateControls(app = app, agentId = agent.id, showCheck = true, showVersionLine = true)
            } else {
                Text("启动运行环境后可检查并安装", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
            }
        }
        status?.installError?.takeIf { it.isNotBlank() }?.let {
            Spacer(Modifier.height(6.dp))
            Text(it, style = MaterialTheme.typography.bodySmall, color = G.danger)
        }
    }
}
