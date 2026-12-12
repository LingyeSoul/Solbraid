package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.browser.BROWSER_OPEN_MODE_AUTO
import com.galiais.agent.engine.browser.BROWSER_OPEN_MODE_BACKGROUND
import com.galiais.agent.engine.browser.BROWSER_SCREENSHOT_MODE_BACKGROUND
import com.galiais.agent.engine.browser.BROWSER_SCREENSHOT_MODE_OFF
import com.galiais.agent.engine.browser.BROWSER_SCREENSHOT_MODE_VISIBLE
import com.galiais.agent.engine.browser.BrowserUseConfig

/** Browser-use settings: panel behavior, screenshot mode, concurrency limits, UA and privacy guardrails. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsBrowserScreen(app: GaliaisApplication, snackbar: SnackbarHostState, onBack: () -> Unit) {
    val settings by app.settings.state.collectAsState()
    val browserUi by app.browserUse.uiState.collectAsState()
    val cfg = settings.browserUse
    var confirmClear by remember { mutableStateOf(false) }

    fun updateCfg(next: BrowserUseConfig, toast: String) {
        runCatching {
            app.settings.setBrowserUseConfig(next.validated())
            app.conversations.notify(toast)
        }.onFailure {
            app.conversations.notify("保存失败：${it.message}")
        }
    }

    SubPageScaffold(title = "浏览器使用", onBack = onBack, snackbar = snackbar) {
        CrispCard(
            background = if (cfg.enabled) G.accentContainer.copy(alpha = 0.22f) else G.surface,
            borderColor = if (cfg.enabled) G.accent.copy(alpha = 0.45f) else G.border,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    TagPill(
                        text = if (cfg.enabled) "已启用" else "已关闭",
                        fg = if (cfg.enabled) G.success else G.inkMuted,
                        bg = if (cfg.enabled) G.successTint else G.surfaceSubtle,
                    )
                    if (cfg.enabled) {
                        TagPill(
                            text = if (cfg.openMode == BROWSER_OPEN_MODE_BACKGROUND) "后台静默" else "自动打开",
                            fg = G.accent,
                            bg = G.accentContainer,
                        )
                        TagPill(
                            text = "截图：${screenshotModeLabel(cfg.screenshotMode)}",
                            fg = G.artifact,
                            bg = G.artifactTint,
                        )
                    }
                }
                SettingsToggleRow(
                    title = "允许 AI 使用浏览器",
                    subtitle = "Agent 可打开网页、读取内容、点击控件与填写表单",
                    checked = cfg.enabled,
                    onCheckedChange = { enabled ->
                        updateCfg(
                            cfg.copy(enabled = enabled),
                            if (enabled) "已开启 AI 浏览器使用" else "已关闭 AI 浏览器使用",
                        )
                    },
                    icon = GaliaisIcons.Globe,
                )
            }
        }

        SectionLabel("运行状态")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                val statusText = when {
                    !cfg.enabled -> "已关闭"
                    browserUi.visible && browserUi.loading -> "加载中"
                    browserUi.visible -> "面板已打开"
                    else -> "待命"
                }
                val statusFg = when {
                    !cfg.enabled -> G.inkMuted
                    browserUi.error != null -> G.danger
                    browserUi.visible -> G.accent
                    else -> G.success
                }
                val statusBg = when {
                    !cfg.enabled -> G.surfaceSubtle
                    browserUi.error != null -> G.dangerTint
                    browserUi.visible -> G.accentContainer
                    else -> G.successTint
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    TagPill(text = statusText, fg = statusFg, bg = statusBg)
                    TagPill(text = "会话 ${browserUi.sessionId}", fg = G.inkMuted, bg = G.surfaceSubtle)
                    TagPill(
                        text = "标签 ${browserUi.tabCount}/${cfg.maxTabsPerSession}",
                        fg = G.inkMuted,
                        bg = G.surfaceSubtle,
                    )
                    if (browserUi.userHasControl) {
                        TagPill(text = "你正在控制", fg = G.accent, bg = G.accentContainer)
                    }
                }
                Text(
                    browserUi.title.ifBlank { "暂无打开的网页" },
                    style = MaterialTheme.typography.titleSmall,
                    color = G.ink,
                    fontWeight = FontWeight.Medium,
                )
                if (browserUi.url.isNotBlank()) {
                    Text(
                        browserUi.url,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = Mono,
                        color = G.inkMuted,
                    )
                }
                browserUi.error?.let { message ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = D.shape(8.dp),
                        color = G.dangerTint,
                    ) {
                        Text(
                            message,
                            style = MaterialTheme.typography.labelSmall,
                            color = G.danger,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }
                Text(
                    "并发上限 ${cfg.maxSessions} 个会话 · 每个会话 ${cfg.maxTabsPerSession} 个标签",
                    style = MaterialTheme.typography.labelSmall,
                    color = G.inkMuted,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = if (browserUi.visible) "收起浏览器面板" else "打开浏览器面板",
                        enabled = cfg.enabled,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            if (browserUi.visible) {
                                app.browserUse.hideBrowser()
                            } else {
                                app.browserUse.showBrowser(browserUi.sessionId)
                            }
                        },
                    )
                }
            }
        }

        SectionLabel("打开与截图")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Agent 开始浏览时", style = MaterialTheme.typography.labelMedium, color = G.ink)
                SegmentedPillBar(
                    options = listOf(
                        BROWSER_OPEN_MODE_AUTO to "自动打开面板",
                        BROWSER_OPEN_MODE_BACKGROUND to "后台静默",
                    ),
                    selected = cfg.openMode,
                    onSelect = { mode ->
                        updateCfg(
                            cfg.copy(openMode = mode),
                            if (mode == BROWSER_OPEN_MODE_BACKGROUND) "浏览器将在后台静默运行" else "AI 开始浏览时将自动打开面板",
                        )
                    },
                )
                Text(
                    if (cfg.openMode == BROWSER_OPEN_MODE_BACKGROUND) {
                        "不主动弹出浏览器面板，可在状态卡中随时手动打开。"
                    } else {
                        "Agent 首次访问网页时自动展开全屏浏览器面板。"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = G.inkMuted,
                )
                Hairline()
                Text("页面截图", style = MaterialTheme.typography.labelMedium, color = G.ink)
                SegmentedPillBar(
                    options = listOf(
                        BROWSER_SCREENSHOT_MODE_VISIBLE to "可见",
                        BROWSER_SCREENSHOT_MODE_BACKGROUND to "后台",
                        BROWSER_SCREENSHOT_MODE_OFF to "关闭",
                    ),
                    selected = cfg.screenshotMode,
                    onSelect = { mode ->
                        updateCfg(
                            cfg.copy(screenshotMode = mode),
                            "截图模式已切换为${screenshotModeLabel(mode)}",
                        )
                    },
                )
                Text(
                    when (cfg.screenshotMode) {
                        BROWSER_SCREENSHOT_MODE_BACKGROUND -> "实验性：尝试在后台绘制 WebView；部分机型或后台状态会返回明确错误。"
                        BROWSER_SCREENSHOT_MODE_OFF -> "禁止截图，仅通过快照与文本读取页面。"
                        else -> "优先使用当前可见的浏览器面板截图，最直观。"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = G.inkMuted,
                )
                if (cfg.openMode == BROWSER_OPEN_MODE_BACKGROUND && cfg.screenshotMode == BROWSER_SCREENSHOT_MODE_VISIBLE) {
                    Text(
                        "当前是「后台静默 + 可见截图」：Agent 截图时会提示面板未打开。建议切换为后台截图，或改为自动打开面板。",
                        style = MaterialTheme.typography.labelSmall,
                        color = G.warning,
                    )
                }
            }
        }

        SectionLabel("并发与兼容")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("最大同时会话数", style = MaterialTheme.typography.labelMedium, color = G.ink)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1, 2, 3, 4, 6, 8).forEach { count ->
                        SelectableChip(
                            text = "$count",
                            selected = cfg.maxSessions == count,
                            onClick = {
                                updateCfg(cfg.copy(maxSessions = count), "最多同时保留 $count 个浏览器会话")
                            },
                        )
                    }
                }
                Text(
                    "超出上限时自动回收最久未使用的会话。",
                    style = MaterialTheme.typography.labelSmall,
                    color = G.inkMuted,
                )
                Hairline()
                Text("每个会话最多标签页", style = MaterialTheme.typography.labelMedium, color = G.ink)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1, 2, 3, 4).forEach { count ->
                        SelectableChip(
                            text = "$count",
                            selected = cfg.maxTabsPerSession == count,
                            onClick = {
                                updateCfg(cfg.copy(maxTabsPerSession = count), "每个会话最多 $count 个标签页")
                            },
                        )
                    }
                }
                Text(
                    "同一会话的多个标签共享 Cookie；不同浏览器会话也共享全局 WebView Cookie/登录态。",
                    style = MaterialTheme.typography.labelSmall,
                    color = G.inkMuted,
                )
                Hairline()
                Text("网页 User-Agent", style = MaterialTheme.typography.labelMedium, color = G.ink)
                SegmentedPillBar(
                    options = listOf("mobile" to "移动端", "desktop" to "桌面端"),
                    selected = cfg.userAgentMode,
                    onSelect = { mode ->
                        updateCfg(
                            cfg.copy(userAgentMode = mode),
                            if (mode == "desktop") "浏览器将使用桌面端 User-Agent" else "浏览器将使用移动端 User-Agent",
                        )
                    },
                )
                Text(
                    if (cfg.userAgentMode == "desktop") {
                        "请求桌面版页面，适合需要完整布局的站点。"
                    } else {
                        "默认移动端标识，更贴近手机浏览器体验。"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = G.inkMuted,
                )
            }
        }

        SectionLabel("安全与隐私")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsToggleRow(
                    title = "允许访问内网与私有地址",
                    subtitle = "默认关闭；关闭时仅允许公网 HTTPS 与 localhost 隧道目标",
                    checked = cfg.allowPrivateHosts,
                    onCheckedChange = { allowed ->
                        updateCfg(
                            cfg.copy(allowPrivateHosts = allowed),
                            if (allowed) "已允许访问内网地址，请谨慎使用" else "已禁止访问内网地址",
                        )
                    },
                    icon = GaliaisIcons.ShieldCheck,
                )
                if (cfg.allowPrivateHosts) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = D.shape(8.dp),
                        color = G.warningTint,
                    ) {
                        Text(
                            "开启后 AI 可访问解析到私有 IP 的 HTTPS 地址（明文 HTTP 仍会被 Android 网络安全配置拦截），可能触达内网敏感服务。仅在信任当前网络与任务时启用。",
                            style = MaterialTheme.typography.labelSmall,
                            color = G.warning,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }
                Hairline()
                Text("浏览数据", style = MaterialTheme.typography.titleSmall, color = G.ink)
                Text(
                    "清除本 App 所有 WebView 的 Cookie、缓存、LocalStorage 与页面会话（包括产物预览与实时预览），无法只清浏览器面板。",
                    style = MaterialTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
                SecondaryPillButton(
                    text = "清除浏览数据",
                    danger = true,
                    onClick = { confirmClear = true },
                )
            }
        }
    }

    if (confirmClear) {
        GaliaisConfirmDialog(
            title = "清除浏览数据",
            message = "将清除浏览器 Cookie、缓存、LocalStorage 与当前全部会话，AI 的浏览上下文会一并重置。",
            confirmText = "清除",
            danger = true,
            onConfirm = {
                confirmClear = false
                runCatching { app.browserUse.clearAllData() }
                    .onFailure { app.conversations.notify("清除浏览数据失败：${it.message}") }
            },
            onDismiss = { confirmClear = false },
        )
    }
}

private fun screenshotModeLabel(mode: String): String = when (mode) {
    BROWSER_SCREENSHOT_MODE_BACKGROUND -> "后台"
    BROWSER_SCREENSHOT_MODE_OFF -> "关闭"
    else -> "可见"
}
