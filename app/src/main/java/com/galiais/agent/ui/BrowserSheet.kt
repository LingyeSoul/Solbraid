package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import android.webkit.WebView
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.browser.BrowserApproval
import com.galiais.agent.engine.browser.BrowserSessionSummary
import com.galiais.agent.engine.browser.BrowserTabInfo
import com.galiais.agent.engine.browser.BrowserUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Full-screen browser panel: address bar, navigation, shared WebView, AI/user takeover and approvals. */
@Composable
fun BrowserSheet(
    app: GaliaisApplication,
    uiState: BrowserUiState,
    approval: BrowserApproval?,
    onDismiss: () -> Unit,
) {
    val sessionId = uiState.sessionId
    val scope = rememberCoroutineScope()
    val sessions by app.browserUse.sessionSummaries.collectAsState()
    var address by remember(sessionId) { mutableStateOf(uiState.url) }
    var webViewHolder by remember(sessionId) { mutableStateOf<WebView?>(null) }
    val overlayInteraction = remember { MutableInteractionSource() }

    LaunchedEffect(sessionId, uiState.url) {
        address = if (uiState.url == "about:blank") "" else uiState.url
    }

    LaunchedEffect(sessionId, uiState.activeTabId, uiState.viewGeneration) {
        val activeView = app.browserUse.webViewFor(sessionId)
        if (activeView != null && activeView !== webViewHolder) {
            webViewHolder = activeView
        }
    }

    fun runAction(action: String, params: JSONObject) {
        scope.launch {
            try {
                app.browserUse.execute(action, params)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                app.conversations.notify("浏览器操作失败：${error.message}")
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        SyncFullscreenDialogWindow()
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = G.canvas,
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
            ) {
                Surface(color = G.surface) {
                    Column {
                        // Single header row: close + navigation cluster on the left, title fills the rest.
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp)
                                .padding(start = 2.dp, end = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            IconButton(onClick = onDismiss, modifier = Modifier.size(40.dp)) {
                                Icon(
                                    GaliaisIcons.Close,
                                    contentDescription = "关闭浏览器",
                                    tint = G.ink,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            BrowserNavButton(
                                icon = GaliaisIcons.ArrowLeft,
                                label = "后退",
                                enabled = uiState.canGoBack,
                                onClick = { runAction("back", JSONObject().put("sessionId", sessionId)) },
                            )
                            BrowserNavButton(
                                icon = GaliaisIcons.Refresh,
                                label = "刷新",
                                enabled = true,
                                onClick = { runAction("reload", JSONObject().put("sessionId", sessionId)) },
                            )
                            BrowserNavButton(
                                icon = GaliaisIcons.ArrowForward,
                                label = "前进",
                                enabled = uiState.canGoForward,
                                onClick = { runAction("forward", JSONObject().put("sessionId", sessionId)) },
                            )
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(start = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(1.dp),
                            ) {
                                Text(
                                    uiState.title.ifBlank { "浏览器" },
                                    style = MaterialTheme.typography.titleSmall,
                                    color = G.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    browserHostLabel(uiState.url),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = Mono,
                                    color = G.inkMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (uiState.loading) {
                                Text(
                                    "加载中…",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = G.inkMuted,
                                )
                            } else if (uiState.userHasControl) {
                                Text(
                                    "用户接管中",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = G.success,
                                )
                            }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            GaliaisTextField(
                                value = address,
                                onValueChange = { address = it },
                                placeholder = { Text("输入网址") },
                                singleLine = true,
                                shape = D.fieldShape,
                                colors = galiaisTextFieldColors(),
                                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                                leadingIcon = {
                                    Icon(
                                        GaliaisIcons.Globe,
                                        contentDescription = null,
                                        tint = G.inkMuted,
                                        modifier = Modifier.size(16.dp),
                                    )
                                },
                                modifier = Modifier.weight(1f),
                            )
                            PrimaryPillButton(
                                text = "打开",
                                enabled = address.isNotBlank(),
                                onClick = {
                                    val target = address.trim()
                                    if (target.isNotEmpty()) {
                                        runAction(
                                            "open",
                                            JSONObject().put("url", target).put("sessionId", sessionId),
                                        )
                                    }
                                },
                            )
                        }
                        BrowserTabStrip(
                            tabs = uiState.tabs,
                            canAdd = uiState.tabs.size < app.settings.state.value.browserUse.maxTabsPerSession,
                            sessions = sessions,
                            currentSessionId = sessionId,
                            onSelect = { app.browserUse.selectTab(sessionId, it) },
                            onClose = { app.browserUse.closeTab(sessionId, it) },
                            onNew = { app.browserUse.newTab(sessionId) },
                            onSelectSession = { app.browserUse.showBrowser(it) },
                        )
                        HeaderProgressSlot(uiState.loading)
                    }
                }

                uiState.error?.let { message ->
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        shape = D.shape(10.dp),
                        color = G.dangerTint,
                    ) {
                        Text(
                            message,
                            style = MaterialTheme.typography.bodySmall,
                            color = G.danger,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }

                Box(Modifier.weight(1f).fillMaxWidth()) {
                    val webView = webViewHolder
                    if (webView == null) {
                        Column(
                            modifier = Modifier.align(Alignment.Center),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                if (uiState.loading) "正在加载网页…" else "浏览器引擎准备中…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = G.inkMuted,
                            )
                            GaliaisProgressBar(modifier = Modifier.width(150.dp), thin = false)
                        }
                    } else {
                        key(webView) {
                            AndroidView(
                                modifier = Modifier.fillMaxSize(),
                                factory = { webView },
                                onRelease = { view -> app.browserUse.detachWebView(sessionId, view) },
                            )
                        }
                        if (!uiState.userHasControl) {
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .zIndex(1f)
                                    .clickable(
                                        interactionSource = overlayInteraction,
                                        indication = null,
                                    ) {},
                            )
                        }
                        BrowserControlBanner(
                            controlling = uiState.userHasControl,
                            onToggle = { app.browserUse.setUserControl(sessionId, !uiState.userHasControl) },
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .zIndex(2f)
                                .padding(horizontal = 12.dp)
                                .padding(top = 10.dp),
                        )
                    }
                }

                approval?.let { request ->
                    CrispCard(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        background = G.warningTint,
                        borderColor = G.warning.copy(alpha = 0.50f),
                        padding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            Text(
                                "浏览器操作确认 · ${request.action}",
                                style = MaterialTheme.typography.titleSmall,
                                color = G.warning,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                request.host,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = Mono,
                                color = G.ink,
                            )
                            if (request.details.isNotBlank()) {
                                Text(
                                    request.details,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = G.inkMuted,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                PrimaryPillButton(
                                    text = "允许本次",
                                    modifier = Modifier.weight(1f),
                                    onClick = { app.browserUse.resolveApproval(request.id, true) },
                                )
                                SecondaryPillButton(
                                    text = "拒绝",
                                    danger = true,
                                    modifier = Modifier.weight(1f),
                                    onClick = { app.browserUse.resolveApproval(request.id, false) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Compact icon button for the header navigation cluster; the a11y label doubles as the stable handle. */
@Composable
private fun BrowserNavButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    IconButton(
        enabled = enabled,
        onClick = onClick,
        modifier = Modifier.size(38.dp),
    ) {
        Icon(
            icon,
            contentDescription = label,
            tint = if (enabled) G.ink else G.inkSubtle,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun BrowserControlBanner(
    controlling: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier,
) {
    Surface(
        modifier = modifier,
        shape = D.shape(12.dp),
        color = G.surfaceElevated.copy(alpha = 0.97f),
        border = BorderStroke(
            0.75.dp,
            if (controlling) G.success.copy(alpha = 0.55f) else G.accent.copy(alpha = 0.48f),
        ),
        shadowElevation = 0.dp,
        tonalElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (controlling) G.success else G.accent),
            )
            Text(
                if (controlling) "你正在控制" else "AI 正在浏览",
                style = MaterialTheme.typography.labelMedium,
                color = G.ink,
                fontWeight = FontWeight.Medium,
            )
            CompactActionButton(
                text = if (controlling) "交还 Agent" else "接管",
                primary = !controlling,
                onClick = onToggle,
            )
        }
    }
}

@Composable
private fun BrowserTabStrip(
    tabs: List<BrowserTabInfo>,
    canAdd: Boolean,
    sessions: List<BrowserSessionSummary>,
    currentSessionId: String,
    onSelect: (String) -> Unit,
    onClose: (String) -> Unit,
    onNew: () -> Unit,
    onSelectSession: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (sessions.size > 1) {
            BrowserSessionSwitcher(
                sessions = sessions,
                currentSessionId = currentSessionId,
                onSelect = onSelectSession,
            )
        }
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            tabs.forEach { tab ->
                BrowserTabChip(
                    tab = tab,
                    onSelect = { onSelect(tab.id) },
                    onClose = { onClose(tab.id) },
                )
            }
        }
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(D.shape(8.dp))
                .background(if (canAdd) G.surfaceSubtle else G.surface)
                .clickable(enabled = canAdd, onClick = onNew)
                .testTag("browser-new-tab"),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                GaliaisIcons.Add,
                contentDescription = "新建标签页",
                tint = if (canAdd) G.ink else G.inkSubtle,
                modifier = Modifier.size(13.dp),
            )
        }
    }
}

/** Session switcher shown only when the agent and the conversation opened separate sessions. */
@Composable
private fun BrowserSessionSwitcher(
    sessions: List<BrowserSessionSummary>,
    currentSessionId: String,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val index = sessions.indexOfFirst { it.sessionId == currentSessionId }
    Box {
        TagPill(
            text = if (index >= 0) "会话 ${index + 1}/${sessions.size}" else "会话 ${sessions.size}",
            fg = G.accent,
            bg = G.accentContainer,
            onClick = { expanded = true },
        )
        GaliaisAnchoredPopover(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            preferAbove = false,
            minWidth = 220.dp,
            maxWidth = 280.dp,
        ) {
            sessions.forEach { item ->
                GaliaisMenuRow(
                    title = item.title.ifBlank { browserHostLabel(item.url) },
                    subtitle = "标签 ${item.tabCount}" + if (item.userHasControl) " · 你正在控制" else "",
                    selected = item.sessionId == currentSessionId,
                    onClick = {
                        expanded = false
                        onSelect(item.sessionId)
                    },
                )
            }
        }
    }
}

@Composable
private fun BrowserTabChip(
    tab: BrowserTabInfo,
    onSelect: () -> Unit,
    onClose: () -> Unit,
) {
    Row(
        modifier = Modifier
            .clip(D.shape(8.dp))
            .background(if (tab.active) G.accentContainer else G.surfaceSubtle)
            .clickable(onClick = onSelect)
            .testTag("browser-tab-${tab.id}")
            .padding(start = 9.dp, end = 3.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            browserTabLabel(tab),
            style = MaterialTheme.typography.labelSmall,
            color = if (tab.active) G.accent else G.inkMuted,
            fontWeight = if (tab.active) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 132.dp),
        )
        Box(
            modifier = Modifier
                .size(18.dp)
                .clip(CircleShape)
                .clickable(onClick = onClose)
                .testTag("browser-tab-close-${tab.id}"),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                GaliaisIcons.Close,
                contentDescription = "关闭标签页",
                tint = if (tab.active) G.accent else G.inkMuted,
                modifier = Modifier.size(10.dp),
            )
        }
    }
}

private fun browserTabLabel(tab: BrowserTabInfo): String {
    val title = tab.title.trim()
    if (title.isNotEmpty()) return title
    val url = tab.url.trim()
    if (url.isEmpty() || url == "about:blank") return "新标签页"
    return browserHostLabel(url)
}

private fun browserHostLabel(url: String): String {
    val clean = url.trim()
    if (clean.isEmpty()) return "未打开网页"
    val withoutScheme = clean.substringAfter("://", clean)
    val host = withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#')
    return host.ifBlank { clean }
}
