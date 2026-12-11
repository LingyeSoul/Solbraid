package com.galiais.agent.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.SshHostConfig
import com.galiais.agent.engine.WorkspaceFiles
import com.galiais.agent.engine.fs.FileRef
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.engine.fs.normalizeVfsPath
import com.galiais.agent.engine.ssh.LiveTerminalSession
import com.galiais.agent.engine.ssh.StickyModifierManager
import com.galiais.agent.engine.ssh.TermSessionStatus
import com.galiais.agent.engine.terminal.PsReadLinePredictor
import com.galiais.agent.engine.terminal.TerminalChromePalette
import com.galiais.agent.engine.terminal.TerminalDangerWarning
import com.galiais.agent.engine.terminal.TerminalLayoutCalculator
import com.galiais.agent.engine.terminal.TerminalLayoutMode
import com.galiais.agent.engine.terminal.TerminalLinkSpan
import com.galiais.agent.engine.terminal.TerminalMediaRequest
import com.galiais.agent.engine.terminal.TerminalProgressState
import com.galiais.agent.engine.terminal.TerminalSafeGuard
import com.galiais.agent.engine.terminal.TerminalSearchMatch
import com.galiais.agent.engine.terminal.TerminalSearchOptions
import com.galiais.agent.ui.files.CodeEditorDialog
import com.galiais.agent.ui.files.UniversalFileViewerDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * Solbraid 100% 纯自研类 PowerShell / Windows Terminal 原生终端（零 WebView、零 JNI、零第三方终端库）：
 * - 自研 VT500/xterm-256color/TrueColor 状态机 + 微软开源 CascadiaMonoNF 字体 + 自绘 120fps Compose Canvas；
 * - 支持 5 套 PowerShell/Windows Terminal 主题、`|`/`█`/`_` 光标、语义命令块徽章与一键复制、
 *   10,000 行全文搜索高亮、右侧拖拽滚动槽、PSReadLine 历史幽灵预测、SGR 1006 鼠标与双窗格分屏。
 */
@Composable
fun TerminalSheet(
    app: GaliaisApplication,
    cwd: String,
    sshHost: SshHostConfig? = null,
    initialSessionId: String? = null,
    conversation: ConversationKey? = null,
    initialLinuxEnvId: String = com.galiais.agent.engine.DEFAULT_LINUX_ENV_ID,
    onDismiss: () -> Unit,
) {
    val manager = app.envSsh.nativeTerminals
    // 终端会话的弹窗/输入标志集中到状态持有者，避免把数十个局部量压进组合 lambda 的寄存器栈
    val ui = remember { TerminalSheetUiState() }
    val terminalScope = rememberCoroutineScope()
    val sessions by manager.sessions.collectAsState()
    val snippets by manager.snippets.collectAsState()
    val scheme by manager.theme.collectAsState()
    val cursorStyle by manager.cursorStyle.collectAsState()
    val boxDrawingEnabled by manager.boxDrawingEnabled.collectAsState()
    val minContrastEnabled by manager.minContrastEnabled.collectAsState()
    val semanticHighlightEnabled by manager.semanticHighlightEnabled.collectAsState()
    val layoutMode by manager.layoutMode.collectAsState()
    val preferredFontSizeSp by manager.preferredFontSizeSp.collectAsState()
    val secretRedactionMode by manager.secretRedactionMode.collectAsState()
    val safeGuardEnabled by manager.safeGuardEnabled.collectAsState()
    val bellHapticEnabled by manager.bellHapticEnabled.collectAsState()
    val visualBellEnabled by manager.visualBellEnabled.collectAsState()
    val history by manager.commandHistory.collectAsState()
    val sshHosts by app.envSsh.sshHosts.collectAsState()
    val sshKeys by app.envSsh.sshKeys.collectAsState()
    val appSettings by app.settings.state.collectAsState()
    val runtime by app.runtime.snapshot.collectAsState()
    val files = remember { WorkspaceFiles(app.runtime, app.envSsh) }
    val view = LocalView.current
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val isImeOpen = WindowInsets.ime.getBottom(density) > 0
    val appWasDark = G.dark
    val termPrefs = remember(app) { app.getSharedPreferences("galiais_terminal", Context.MODE_PRIVATE) }
    val chromePalette = remember(scheme) { TerminalChromePalette.from(scheme) }

    var selectedId by rememberSaveable(cwd, sshHost?.id, initialSessionId) { mutableStateOf(initialSessionId) }
    var splitSecondId by rememberSaveable { mutableStateOf<String?>(null) }
    var splitAxis by rememberSaveable {
        mutableStateOf(if (configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) "horizontal" else "vertical")
    }
    var splitRatio by rememberSaveable { mutableFloatStateOf(0.5f) }
    var focusedPaneIndex by rememberSaveable { mutableIntStateOf(0) }
    var zoomedPaneIndex by rememberSaveable { mutableIntStateOf(-1) }
    var broadcastInput by rememberSaveable { mutableStateOf(false) }
    var deckExpanded by rememberSaveable { mutableStateOf(termPrefs.getBoolean("extra_deck_expanded_v3", false)) }
    var keepScreenOn by rememberSaveable { mutableStateOf(termPrefs.getBoolean("keep_screen_on", true)) }
    var showCommandBar by rememberSaveable { mutableStateOf(false) }
    var showSearchBar by rememberSaveable { mutableStateOf(false) }
    var autoBootDone by remember(cwd, sshHost?.id, initialSessionId, conversation) { mutableStateOf(false) }
    val stickyModifiers = remember { StickyModifierManager() }
    val scrollOffsets = remember { mutableStateMapOf<String, Int>() }
    var unifiedImeView by remember { mutableStateOf<TerminalImeInputView?>(null) }

    val primarySession = sessions.firstOrNull { it.id == selectedId }
    val secondarySession = splitSecondId?.let { id -> sessions.firstOrNull { it.id == id && it.id != selectedId } }
    val isSplitActive = primarySession != null && secondarySession != null
    val focusedSession = if (focusedPaneIndex == 1 && secondarySession != null) secondarySession else primarySession

    val focusedStatus by (focusedSession?.status ?: remember { MutableStateFlow(TermSessionStatus.EXITED) }).collectAsState()
    val focusedExitCode by (focusedSession?.exitCode ?: remember { MutableStateFlow<Int?>(null) }).collectAsState()
    val focusedError by (focusedSession?.errorMessage ?: remember { MutableStateFlow<String?>(null) }).collectAsState()
    val focusedDims by (focusedSession?.dimensions ?: remember { MutableStateFlow(80 to 24) }).collectAsState()
    val focusedLiveDraft by (focusedSession?.liveInputDraft ?: remember { MutableStateFlow("") }).collectAsState()
    val focusedBellCount by (focusedSession?.bellCount ?: remember { MutableStateFlow(0) }).collectAsState()
    val focusedProgress by (focusedSession?.progressState ?: remember { MutableStateFlow(TerminalProgressState()) }).collectAsState()
    val focusedLiveCwd by (focusedSession?.liveCwd ?: remember { MutableStateFlow(cwd) }).collectAsState()
    val focusedTranscriptPath by (focusedSession?.transcriptPath ?: remember { MutableStateFlow<String?>(null) }).collectAsState()
    val focusedMediaReq by (focusedSession?.pendingMediaRequest ?: remember { MutableStateFlow<Pair<Long, TerminalMediaRequest>?>(null) }).collectAsState()
    val usable = focusedSession != null && focusedStatus == TermSessionStatus.RUNNING

    val latestPrimary by rememberUpdatedState(primarySession)
    val latestSecondary by rememberUpdatedState(secondarySession)
    val latestFocused by rememberUpdatedState(focusedSession)
    val latestBroadcast by rememberUpdatedState(broadcastInput)

    fun inputTargets(): List<LiveTerminalSession> {
        val p = latestPrimary
        val s = latestSecondary
        if (latestBroadcast && p != null && s != null) {
            return listOf(p, s).filter { it.status.value == TermSessionStatus.RUNNING }
        }
        return listOfNotNull(latestFocused?.takeIf { it.status.value == TermSessionStatus.RUNNING })
    }

    val prediction = remember(focusedLiveDraft, history, showCommandBar, ui.commandLine) {
        val src = if (showCommandBar && ui.commandLine.isNotBlank()) ui.commandLine else focusedLiveDraft
        PsReadLinePredictor.predict(src, history)
    }

    LaunchedEffect(showSearchBar, ui.searchQuery, ui.searchOptions, focusedSession) {
        val target = focusedSession
        ui.searchMatches = emptyList()
        ui.searchActiveIdx = 0
        if (!showSearchBar || ui.searchQuery.isBlank() || target == null) {
            return@LaunchedEffect
        }
        val query = ui.searchQuery
        val options = ui.searchOptions
        var positionAtLastMatch = true
        delay(90L)
        // StateFlow 合并搜索期间到达的帧，持续输出不会反复取消当前搜索。
        target.engine.frameVersion.collect {
            val found = withContext(Dispatchers.Default) { target.engine.search(query, options) }
            ui.searchMatches = found
            if (found.isEmpty()) {
                ui.searchActiveIdx = 0
                positionAtLastMatch = true
            } else if (positionAtLastMatch || ui.searchActiveIdx !in found.indices) {
                positionAtLastMatch = false
                ui.searchActiveIdx = found.lastIndex
                val sb = target.engine.scrollbackSize
                scrollOffsets[target.id] = (sb - found.last().absRow + target.engine.rows / 2).coerceIn(0, sb)
            }
            delay(200L)
        }
    }

    fun jumpToSearchMatch(idx: Int) {
        val target = focusedSession ?: return
        val match = ui.searchMatches.getOrNull(idx) ?: return
        ui.searchActiveIdx = idx
        val sb = target.engine.scrollbackSize
        val targetOffset = (sb - match.absRow + target.engine.rows / 2).coerceIn(0, sb)
        scrollOffsets[target.id] = targetOffset
    }

    // 切换聚焦会话时清理未上屏拼音与粘滞修饰键，防止串台
    LaunchedEffect(focusedSession?.id) {
        unifiedImeView?.clearComposingBuffer(restartIme = true)
        ui.composingText = ""
        stickyModifiers.resetAll()
    }

    // 打开搜索栏时让出原生 IME 焦点，关闭时平滑归还焦点
    LaunchedEffect(showSearchBar) {
        if (showSearchBar) {
            unifiedImeView?.clearFocus()
        } else if (focusedSession != null) {
            delay(40L)
            unifiedImeView?.requestFocus()
        }
    }

    // 远端 BEL 触觉与视觉响铃反馈
    var lastObservedBell by remember(focusedSession?.id) { mutableIntStateOf(focusedBellCount) }
    LaunchedEffect(focusedBellCount, bellHapticEnabled, visualBellEnabled) {
        if (focusedBellCount > lastObservedBell) {
            if (bellHapticEnabled) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            if (visualBellEnabled) ui.visualBellPulse++
        }
        lastObservedBell = focusedBellCount
    }

    // 退出分屏时自动关闭广播模式与放大态
    LaunchedEffect(isSplitActive) {
        if (!isSplitActive) {
            zoomedPaneIndex = -1
            broadcastInput = false
        }
    }

    DisposableEffect(view, appWasDark, keepScreenOn, scheme.isLight) {
        val window = view.context.findActivity()?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        controller?.isAppearanceLightStatusBars = scheme.isLight
        controller?.isAppearanceLightNavigationBars = scheme.isLight
        val prevKeep = view.keepScreenOn
        view.keepScreenOn = keepScreenOn
        onDispose {
            view.keepScreenOn = prevKeep
            controller?.isAppearanceLightStatusBars = !appWasDark
            controller?.isAppearanceLightNavigationBars = !appWasDark
        }
    }

    fun returnToChatOrDismiss() {
        val owner = if (conversation?.engine?.id == "codex") {
            manager.sessions.value.lastOrNull { it.conversation == conversation && it.isActive }
        } else null
        if (owner == null) onDismiss() else {
            ui.returnAfterClose = true
            ui.confirmEndTarget = owner
        }
    }

    BackHandler(enabled = !ui.showSnippets && !ui.showQuickConnect && !ui.showAppearance && !ui.showHistorySheet && !ui.showMediaUrlDialog && ui.sftpHost == null && ui.detectedUrls == null && ui.openingEditorFile == null && ui.openingRichViewerFile == null && ui.activeVideo == null && ui.confirmEndTarget == null) {
        if (showSearchBar) { showSearchBar = false; ui.searchQuery = "" }
        else returnToChatOrDismiss()
    }

    fun reconnectSession(id: String) {
        terminalScope.launch {
            try {
                val next = manager.reconnect(id) ?: return@launch
                if (focusedPaneIndex == 1 && splitSecondId == id) splitSecondId = next.id else selectedId = next.id
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (error: Exception) {
                ui.errorBanner = error.message
            }
        }
    }

    fun initialPtyDims(): Pair<Int, Int> {
        val estW = with(density) { configuration.screenWidthDp.dp.toPx() }
        val estH = with(density) { (configuration.screenHeightDp - 110).coerceAtLeast(240).dp.toPx() }
        return TerminalLayoutCalculator.estimateInitialDimensions(
            viewportWidthPx = estW,
            viewportHeightPx = estH,
            density = density.density,
            fontScale = density.fontScale,
            preferredFontSizeSp = preferredFontSizeSp,
            mode = layoutMode,
        )
    }

    fun openNewLocal(targetCwd: String, attachToSplit: Boolean = false) {
        ui.errorBanner = null
        try {
            val (initCols, initRows) = initialPtyDims()
            val s = manager.openLocal(targetCwd, cols = initCols, rows = initRows)
            if (attachToSplit && primarySession != null) {
                splitSecondId = s.id
                focusedPaneIndex = 1
            } else {
                selectedId = s.id
                focusedPaneIndex = 0
            }
        } catch (e: Exception) {
            ui.errorBanner = e.message ?: "启动本地终端失败"
        }
    }

    fun openNewLinuxEnv(envId: String, targetCwd: String, attachToSplit: Boolean = false) {
        if (envId == com.galiais.agent.engine.DEFAULT_LINUX_ENV_ID) {
            openNewLocal(targetCwd, attachToSplit)
            return
        }
        ui.errorBanner = null
        terminalScope.launch {
            try {
                val (initCols, initRows) = initialPtyDims()
                val envCfg = app.linuxEnvs.getEnv(envId)
                val (port, token) = app.linuxEnvs.spawnEnvTerminalBridge(envId, targetCwd, initCols, initRows)
                val s = manager.openLocalEnv(targetCwd, envId, envCfg.distroLabel.ifBlank { envCfg.name }, port, token, initCols, initRows, app.linuxEnvs::spawnEnvTerminalBridge)
                if (attachToSplit && primarySession != null) {
                    splitSecondId = s.id
                    focusedPaneIndex = 1
                } else {
                    selectedId = s.id
                    focusedPaneIndex = 0
                }
            } catch (e: Exception) {
                ui.errorBanner = e.message ?: "启动目标 Linux 终端失败"
            }
        }
    }

    fun openNewSsh(host: SshHostConfig, attachToSplit: Boolean = false) {
        ui.errorBanner = null
        try {
            val (initCols, initRows) = initialPtyDims()
            val s = manager.openSsh(host, cwd, cols = initCols, rows = initRows)
            if (attachToSplit && primarySession != null) {
                splitSecondId = s.id
                focusedPaneIndex = 1
            } else {
                selectedId = s.id
                focusedPaneIndex = 0
            }
        } catch (e: Exception) {
            ui.errorBanner = e.message ?: "连接 SSH 失败"
        }
    }

    LaunchedEffect(runtime.ready, cwd, initialSessionId, sshHost?.id, conversation) {
        if (autoBootDone) return@LaunchedEffect
        val list = manager.sessions.value
        val (initCols, initRows) = initialPtyDims()
        if (conversation != null) {
            if (!runtime.ready) return@LaunchedEffect
            val fresh = runCatching { manager.openConversation(cwd, conversation, cols = initCols, rows = initRows) }
                .onFailure { ui.errorBanner = it.message }.getOrNull()
            if (fresh != null) {
                selectedId = fresh.id
                autoBootDone = true
            }
            return@LaunchedEffect
        }
        if (initialSessionId != null && list.any { it.id == initialSessionId }) {
            selectedId = initialSessionId
            autoBootDone = true
            return@LaunchedEffect
        }
        if (sshHost != null) {
            val existing = manager.findReusableSession(cwd, sshHost)
            selectedId = existing?.id ?: runCatching { manager.openSsh(sshHost, cwd, cols = initCols, rows = initRows).id }
                .onFailure { ui.errorBanner = it.message }.getOrNull()
            autoBootDone = true
            return@LaunchedEffect
        }
        if (initialLinuxEnvId != com.galiais.agent.engine.DEFAULT_LINUX_ENV_ID) {
            if (runtime.ready) {
                openNewLinuxEnv(initialLinuxEnvId, cwd)
                autoBootDone = true
            }
            return@LaunchedEffect
        }
        val existingLocal = manager.findReusableSession(cwd, null)
        if (existingLocal != null) {
            selectedId = existingLocal.id
            autoBootDone = true
            return@LaunchedEffect
        }
        if (runtime.ready) {
            selectedId = runCatching { manager.openLocal(cwd, cols = initCols, rows = initRows).id }
                .onFailure { ui.errorBanner = it.message }.getOrNull()
            autoBootDone = true
        } else if (list.isNotEmpty()) {
            selectedId = list.last().id
            autoBootDone = true
        }
    }

    fun closeSession(targetId: String) {
        val before = manager.sessions.value
        val idx = before.indexOfFirst { it.id == targetId }.coerceAtLeast(0)
        scrollOffsets.remove(targetId)
        manager.closeSession(targetId)
        val remaining = manager.sessions.value
        if (splitSecondId == targetId) {
            splitSecondId = null
            focusedPaneIndex = 0
            zoomedPaneIndex = -1
        }
        if (selectedId == targetId) {
            val nextPrimary = remaining.getOrNull(idx.coerceAtMost(remaining.lastIndex))?.id
            selectedId = nextPrimary
            if (nextPrimary != null && nextPrimary == splitSecondId) {
                splitSecondId = null
                focusedPaneIndex = 0
                zoomedPaneIndex = -1
            }
        }
    }

    fun requestCloseSession(session: LiveTerminalSession) {
        if (session.isActive) ui.confirmEndTarget = session else closeSession(session.id)
    }

    val maskCopies = secretRedactionMode != com.galiais.agent.engine.terminal.SecretRedactionMode.OFF

    fun copyToClipboard(text: String, notice: String = "已复制到剪贴板") {
        app.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Solbraid Terminal", text))
        app.conversations.notify(notice)
    }

    fun runWithSafeGuard(cmd: String, isRemote: Boolean, action: () -> Unit) {
        if (safeGuardEnabled) {
            val warn = TerminalSafeGuard.inspect(cmd, isRemote)
            if (warn != null) {
                ui.pendingDangerAction = warn to action
                return
            }
        }
        action()
    }

    fun triggerPaste() {
        val target = focusedSession ?: return
        val text = app.getSystemService(ClipboardManager::class.java)?.primaryClip
            ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(app)?.toString().orEmpty()
        when {
            text.isEmpty() -> app.conversations.notify("剪贴板为空")
            text.length > 128 * 1024 -> ui.errorBanner = "粘贴内容过长，请分段输入"
            text.contains('\n') || text.contains('\r') -> ui.pasteDraft = text
            else -> runWithSafeGuard(text, target.isSsh) { target.engine.sendPaste(text) }
        }
    }

    fun resolveLocalTerminalRef(rawPath: String, baseDir: String): FileRef {
        val trimmed = rawPath.trim()
        val resolved = when {
            trimmed.startsWith("~/") -> normalizeVfsPath("/home/agent/${trimmed.removePrefix("~/")}")
            trimmed.startsWith("/") -> normalizeVfsPath(trimmed)
            else -> normalizeVfsPath("${baseDir.trimEnd('/')}/$trimmed")
        }
        val scope = when {
            resolved.startsWith("/storage/emulated/") || resolved.startsWith("/sdcard/") -> FileScope.ANDROID_STORAGE
            resolved.startsWith("/home/agent") -> FileScope.LINUX_WORKSPACE
            else -> FileScope.LINUX_ROOT
        }
        return FileRef(scope, resolved)
    }

    fun openExternalUrl(url: String) {
        val trimmed = url.trim()
        if (isTerminalVideoSource(trimmed)) {
            val title = trimmed.substringAfterLast('/').substringBefore('?').ifBlank { "在线视频" }
            ui.activeVideo = TerminalVideoSource(title = title, remoteUrl = trimmed)
            return
        }
        runCatching {
            app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { app.conversations.notify("无法打开链接：$trimmed") }
    }

    fun openTerminalMediaInput(raw: String, action: String = "auto", kind: String = "auto", titleOverride: String = "") {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            val title = titleOverride.ifBlank { trimmed.substringAfterLast('/').substringBefore('?').ifBlank { "在线媒体" } }
            if (action == "play" || kind == "video" || isTerminalVideoSource(trimmed)) {
                ui.activeVideo = TerminalVideoSource(title = title, remoteUrl = trimmed)
            } else {
                openExternalUrl(trimmed)
            }
            return
        }
        val ref = resolveLocalTerminalRef(trimmed, focusedLiveCwd)
        if (action == "play" || kind == "video" || isTerminalVideoSource(ref.path)) {
            ui.activeVideo = TerminalVideoSource(title = titleOverride.ifBlank { ref.name }, localFileRef = ref)
        } else {
            ui.openingRichViewerFile = ref
        }
    }

    LaunchedEffect(focusedMediaReq) {
        val (_, req) = focusedMediaReq ?: return@LaunchedEffect
        focusedSession?.pendingMediaRequest?.value = null
        openTerminalMediaInput(
            raw = req.source,
            action = req.action,
            kind = req.kind,
            titleOverride = req.title,
        )
    }

    fun openSmartFileLink(span: TerminalLinkSpan) {
        val sess = focusedSession
        val raw = span.url.trim()
        val baseDir = (sess?.liveCwd?.value ?: cwd).trimEnd('/')
        val ref = resolveLocalTerminalRef(raw, baseDir)
        if (sess != null && sess.isSsh) {
            val copyStr = if (span.fileLine != null) "${ref.path}:${span.fileLine}" else ref.path
            copyToClipboard(copyStr, "已复制远端路径：$copyStr")
            return
        }
        when {
            isTerminalVideoSource(ref.path) -> ui.activeVideo = TerminalVideoSource(title = ref.name, localFileRef = ref)
            span.fileLine == null && isTerminalRichMediaPath(ref.path) -> ui.openingRichViewerFile = ref
            else -> ui.openingEditorFile = ref to span.fileLine
        }
    }

    fun jumpPrompt(previous: Boolean) {
        val target = focusedSession ?: return
        val sb = target.engine.scrollbackSize
        val curTopAbs = (sb - (scrollOffsets[target.id] ?: 0)).coerceAtLeast(0)
        val destAbs = if (previous) target.engine.findPreviousPromptRow(curTopAbs) else target.engine.findNextPromptRow(curTopAbs)
        if (destAbs == null) {
            app.conversations.notify(if (previous) "已到达最早一条命令" else "已到达最新命令")
            return
        }
        scrollOffsets[target.id] = (sb - destAbs).coerceIn(0, sb)
    }

    fun submitCommandLine() {
        val targets = inputTargets()
        val line = ui.commandLine
        if (targets.isEmpty() || line.isEmpty()) return
        runWithSafeGuard(line, targets.any { it.isSsh }) {
            ui.commandLine = ""
            ui.historyCursor = -1
            targets.forEach { t ->
                scrollOffsets[t.id] = 0
                t.sendUserRaw(line + "\r")
            }
        }
    }

    fun updateFontSize(nextVal: Float, fromPinch: Boolean = false) {
        val snapped = (Math.round(nextVal * 2f) / 2f)
            .coerceIn(TerminalLayoutCalculator.MIN_FONT_SIZE_SP, TerminalLayoutCalculator.MAX_FONT_SIZE_SP)
        if (fromPinch && layoutMode == TerminalLayoutMode.AUTO_FIT) {
            manager.setLayoutMode(TerminalLayoutMode.MANUAL)
        }
        manager.setPreferredFontSizeSp(snapped)
    }

    val sheetColors = remember(scheme.id, scheme.isLight, scheme.accent) {
        galiaisColors(
            com.galiais.agent.engine.ThemeConfig(
                darkTone = "obsidian",
                accent = scheme.accent.toLong() and 0xFFFFFFFFL,
            ),
            dark = !scheme.isLight,
        )
    }

    CompositionLocalProvider(LocalGaliaisColors provides sheetColors) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(scheme.chromeColor)
                .statusBarsPadding()
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
        ) {
            // 1. 42dp 极简自适应标签顶栏（单会话铺满不裁切、多会话横向切换、图标色系统一克制）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(42.dp)
                    .background(scheme.chromeColor)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                IconButton(onClick = ::returnToChatOrDismiss, modifier = Modifier.size(34.dp)) {
                    Icon(GaliaisIcons.ArrowBack, contentDescription = "返回", tint = chromePalette.iconFg, modifier = Modifier.size(17.dp))
                }

                val tabListState = rememberLazyListState()
                val activeIdx = remember(sessions, selectedId) { sessions.indexOfFirst { it.id == selectedId } }
                LaunchedEffect(activeIdx, sessions.size) {
                    if (activeIdx >= 0) tabListState.animateScrollToItem((activeIdx - 1).coerceAtLeast(0))
                }
                if (sessions.isEmpty()) {
                    Text(
                        "Solbraid 终端",
                        style = MaterialTheme.typography.titleSmall,
                        color = scheme.fgColor,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
                    )
                } else if (sessions.size == 1) {
                    val session = sessions.first()
                    val sStatus by session.status.collectAsState()
                    val dynTitle by session.dynamicTitle.collectAsState()
                    val dotColor = when (sStatus) {
                        TermSessionStatus.CONNECTING -> chromePalette.warning
                        TermSessionStatus.RUNNING -> chromePalette.success
                        else -> chromePalette.danger
                    }
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .height(30.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(scheme.keyColor)
                            .border(0.6.dp, chromePalette.divider, RoundedCornerShape(8.dp))
                            .padding(start = 8.dp, end = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(dotColor))
                        if (session.isSsh) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(chromePalette.accentSurface)
                                    .padding(horizontal = 4.dp, vertical = 1.dp),
                            ) {
                                Text("SSH", fontFamily = Mono, fontSize = 9.sp, fontWeight = FontWeight.Bold, color = chromePalette.accentFgOnSurface)
                            }
                        }
                        Text(
                            dynTitle.ifBlank { session.title },
                            fontFamily = Mono,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = scheme.fgColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .background(scheme.barColor)
                                .clickable { manager.setLayoutMode(layoutMode.next()) }
                                .padding(horizontal = 5.dp, vertical = 2.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                "${focusedDims.first}×${focusedDims.second}",
                                fontFamily = Mono,
                                fontSize = 9.5.sp,
                                color = chromePalette.mutedFg,
                            )
                        }
                        Box(
                            modifier = Modifier.size(24.dp).clip(CircleShape).clickable { requestCloseSession(session) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(GaliaisIcons.Close, contentDescription = "关闭会话", tint = chromePalette.mutedFg, modifier = Modifier.size(12.dp))
                        }
                    }
                } else {
                    LazyRow(
                        state = tabListState,
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        items(sessions, key = { it.id }, contentType = { "term-tab" }) { session ->
                            val sStatus by session.status.collectAsState()
                            val dynTitle by session.dynamicTitle.collectAsState()
                            val active = session.id == focusedSession?.id
                            val inSplit = session.id == splitSecondId
                            val dotColor = when (sStatus) {
                                TermSessionStatus.CONNECTING -> chromePalette.warning
                                TermSessionStatus.RUNNING -> chromePalette.success
                                else -> chromePalette.danger
                            }
                            Row(
                                modifier = Modifier
                                    .height(30.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (active) scheme.keyColor else scheme.barColor)
                                    .border(
                                        if (active) 0.85.dp else 0.6.dp,
                                        if (active) scheme.accentColor.copy(alpha = 0.52f) else chromePalette.divider,
                                        RoundedCornerShape(8.dp),
                                    )
                                    .selectable(selected = active, role = Role.Tab) {
                                        if (inSplit) {
                                            focusedPaneIndex = 1
                                        } else {
                                            selectedId = session.id
                                            focusedPaneIndex = 0
                                        }
                                        if (zoomedPaneIndex >= 0) zoomedPaneIndex = focusedPaneIndex
                                        ui.errorBanner = null
                                        stickyModifiers.resetAll()
                                    }
                                    .padding(start = 7.dp, end = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Box(Modifier.size(6.5.dp).clip(CircleShape).background(dotColor))
                                if (session.isSsh) {
                                    Text("SSH", fontFamily = Mono, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, color = chromePalette.accentFgOnSurface)
                                }
                                Text(
                                    dynTitle.ifBlank { session.title },
                                    fontFamily = Mono,
                                    fontSize = 11.sp,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (active) scheme.fgColor else chromePalette.mutedFg,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.widthIn(max = 98.dp),
                                )
                                Box(
                                    modifier = Modifier.size(22.dp).clip(CircleShape).clickable { requestCloseSession(session) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(GaliaisIcons.Close, contentDescription = "关闭会话", tint = chromePalette.mutedFg, modifier = Modifier.size(12.dp))
                                }
                            }
                        }
                    }
                }

                PluginSlotActionBar(
                    app = app,
                    slotName = "terminal.toolbar",
                    cwd = focusedSession?.cwd ?: cwd,
                    darkStyle = !scheme.isLight,
                    onOpenSurface = { pid, sid -> ui.openingPluginSurface = pid to sid },
                    onOpenPanel = { pid, art -> ui.openingPluginPanel = pid to art },
                )

                // PowerShell Transcript 录制中红色 REC 胶囊（点击立即停止）
                if (focusedTranscriptPath != null && focusedSession != null) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(chromePalette.dangerSurface)
                            .border(0.75.dp, chromePalette.danger.copy(alpha = 0.65f), RoundedCornerShape(6.dp))
                            .clickable {
                                val saved = focusedSession.stopTranscript()
                                if (saved != null) app.conversations.notify("会话日志已保存：${saved.substringAfterLast('/')}")
                            }
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text("REC", fontFamily = Mono, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = chromePalette.danger)
                    }
                }

                // PowerShell OSC 9;4 实时进度百分比徽标
                if (focusedProgress.mode in listOf(1, 2, 4)) {
                    val pctColor = when (focusedProgress.mode) {
                        2 -> chromePalette.danger
                        4 -> chromePalette.warning
                        else -> scheme.accentColor
                    }
                    Text(
                        "${focusedProgress.percent}%",
                        fontFamily = Mono,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = pctColor,
                        modifier = Modifier.padding(horizontal = 3.dp),
                    )
                }

                // 全文搜索快捷按钮（全顶栏操作统一 32dp / 17dp 克制前景图标）
                IconButton(
                    enabled = focusedSession != null,
                    onClick = { showSearchBar = !showSearchBar; if (!showSearchBar) ui.searchQuery = "" },
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(GaliaisIcons.Search, contentDescription = "搜索输出", tint = if (showSearchBar) scheme.accentColor else chromePalette.iconFg, modifier = Modifier.size(17.dp))
                }

                // 当前为 SSH 会话时提供一键同主机 SFTP 按钮（与其余顶栏图标统一色阶，不再突兀亮蓝）
                focusedSession?.sshHost?.let { activeSshHost ->
                    IconButton(
                        onClick = {
                            val dir = focusedLiveCwd.takeIf { it.startsWith("/") } ?: activeSshHost.defaultPath
                            ui.sftpHost = activeSshHost.copy(defaultPath = dir)
                        },
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(GaliaisIcons.Folder, contentDescription = "打开 SFTP", tint = chromePalette.iconFg, modifier = Modifier.size(17.dp))
                    }
                }

                // 新建终端菜单（本地终端自动继承 OSC 7 / 9;9 实时工作目录）
                val activeLocalDir = focusedLiveCwd.takeIf { focusedSession != null && !focusedSession.isSsh && it.startsWith("/") } ?: cwd
                val extraProjects = remember(appSettings.projects, cwd) { appSettings.projects.filter { it != cwd } }
                Box {
                    IconButton(enabled = sessions.size < 8, onClick = { ui.showNewMenu = true }, modifier = Modifier.size(32.dp)) {
                        Icon(GaliaisIcons.Add, contentDescription = "新建终端", tint = if (sessions.size < 8) chromePalette.iconFg else chromePalette.disabledFg, modifier = Modifier.size(17.dp))
                    }
                    GaliaisDropdownMenu(expanded = ui.showNewMenu, onDismissRequest = { ui.showNewMenu = false }) {
                        Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            GaliaisMenuRow(
                                title = "新建本地终端",
                                subtitle = if (runtime.ready) activeLocalDir.replace("/home/agent", "~") else "需先启动本地运行环境",
                                icon = GaliaisIcons.Terminal,
                                enabled = runtime.ready,
                                onClick = { ui.showNewMenu = false; openNewLocal(activeLocalDir) },
                            )
                            appSettings.linuxEnvs.filterNot { it.isPrimaryDefault }.forEach { extraEnv ->
                                GaliaisMenuRow(
                                    title = "${extraEnv.name} 终端",
                                    subtitle = "${extraEnv.distroLabel} · ${if (extraEnv.backend == com.galiais.agent.engine.RUNTIME_MODE_PROOT) "PRoot" else "Root"}",
                                    icon = GaliaisIcons.Server,
                                    enabled = runtime.ready,
                                    onClick = {
                                        ui.showNewMenu = false
                                        openNewLinuxEnv(extraEnv.id, "/home/${extraEnv.tuning.defaultUser}/workspace")
                                    },
                                )
                            }
                            GaliaisMenuRow(
                                title = "快捷连接 SSH…",
                                subtitle = "user@host:port 原生直连",
                                icon = GaliaisIcons.Server,
                                onClick = { ui.showNewMenu = false; ui.showQuickConnect = true },
                            )
                            if (primarySession != null && runtime.ready && sessions.size < 8) {
                                GaliaisMenuRow(
                                    title = "分屏新建本地终端",
                                    subtitle = "双窗格独立滚动与并行监控",
                                    icon = if (splitAxis == "horizontal") GaliaisIcons.SplitHorizontal else GaliaisIcons.SplitVertical,
                                    onClick = { ui.showNewMenu = false; openNewLocal(activeLocalDir, attachToSplit = true) },
                                )
                            }
                            if (runtime.ready && extraProjects.isNotEmpty()) {
                                MenuDivider()
                                Text("项目目录", style = MaterialTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp))
                                extraProjects.take(4).forEach { dir ->
                                    GaliaisMenuRow(
                                        title = projectDisplayName(dir),
                                        subtitle = dir.replace("/home/agent", "~"),
                                        icon = GaliaisIcons.Folder,
                                        onClick = { ui.showNewMenu = false; openNewLocal(dir) },
                                    )
                                }
                            }
                            if (sshHosts.isNotEmpty()) {
                                MenuDivider()
                                Text("SSH 主机簿", style = MaterialTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp))
                                sshHosts.take(6).forEach { host ->
                                    GaliaisMenuRow(
                                        title = host.name,
                                        subtitle = "${host.user}@${host.host}:${host.port}",
                                        icon = GaliaisIcons.Server,
                                        onClick = { ui.showNewMenu = false; openNewSsh(host) },
                                    )
                                }
                            }
                        }
                    }
                }

                // 更多选项菜单（主题/排版、分屏控制、广播输入、导出日志、复制粘贴、URL、清屏与重置）
                Box {
                    IconButton(onClick = { ui.showMoreMenu = true }, modifier = Modifier.size(32.dp)) {
                        Icon(GaliaisIcons.MoreHoriz, contentDescription = "终端选项", tint = chromePalette.iconFg, modifier = Modifier.size(17.dp))
                    }
                    GaliaisDropdownMenu(expanded = ui.showMoreMenu, onDismissRequest = { ui.showMoreMenu = false }) {
                        Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            GaliaisMenuRow("外观、配色与自适应排版", subtitle = "${scheme.label} · ${layoutMode.label}", icon = GaliaisIcons.Palette, onClick = { ui.showMoreMenu = false; ui.showAppearance = true })
                            GaliaisMenuRow(
                                title = "切换排版模式：${layoutMode.label}",
                                subtitle = "点击切换「自适应 80 列 / 宽屏横滑 / 自由字号」",
                                icon = GaliaisIcons.Code,
                                onClick = { ui.showMoreMenu = false; manager.setLayoutMode(layoutMode.next()) },
                            )
                            GaliaisMenuRow("播放视频 / 渲染媒体…", subtitle = "支持本地或网络 MP4/HLS、PDF、MD、图片与 Sixel/动图", icon = GaliaisIcons.Play, onClick = { ui.showMoreMenu = false; ui.showMediaUrlDialog = true })
                            GaliaisMenuRow("命令历史模糊检索", subtitle = "支持通配符 * / ? 与智能大小写", icon = GaliaisIcons.History, enabled = usable, onClick = { ui.showMoreMenu = false; ui.showHistorySheet = true })
                            if (focusedSession != null) {
                                val recording = focusedTranscriptPath != null
                                GaliaisMenuRow(
                                    title = if (recording) "停止录制会话日志 (REC)" else "录制会话日志 (Transcript)",
                                    subtitle = if (recording) "正在记录纯文本日志" else "将后续终端输出保存为 .log 文件",
                                    icon = if (recording) GaliaisIcons.Stop else GaliaisIcons.Play,
                                    selected = recording,
                                    onClick = {
                                        ui.showMoreMenu = false
                                        if (recording) {
                                            val path = focusedSession.stopTranscript()
                                            if (path != null) app.conversations.notify("已保存会话日志：${path.substringAfterLast('/')}")
                                        } else {
                                            val path = focusedSession.startTranscript(manager.transcriptOutputDir())
                                            app.conversations.notify("开始录制日志：${path.substringAfterLast('/')}")
                                        }
                                    },
                                )
                                GaliaisMenuRow("跳至上一条命令", icon = GaliaisIcons.ArrowUp, onClick = { ui.showMoreMenu = false; jumpPrompt(previous = true) })
                                GaliaisMenuRow("跳至下一条命令", icon = GaliaisIcons.ArrowDown, onClick = { ui.showMoreMenu = false; jumpPrompt(previous = false) })
                            }
                            if (isSplitActive) {
                                GaliaisMenuRow(
                                    title = if (splitAxis == "horizontal") "切为上下分屏" else "切为左右分屏",
                                    icon = if (splitAxis == "horizontal") GaliaisIcons.SplitVertical else GaliaisIcons.SplitHorizontal,
                                    onClick = { ui.showMoreMenu = false; splitAxis = if (splitAxis == "horizontal") "vertical" else "horizontal" },
                                )
                                GaliaisMenuRow(
                                    title = if (broadcastInput) "关闭双窗格广播输入" else "开启双窗格广播输入",
                                    subtitle = "键入命令同时发送至两个分屏会话",
                                    icon = GaliaisIcons.SwapHoriz,
                                    selected = broadcastInput,
                                    onClick = { ui.showMoreMenu = false; broadcastInput = !broadcastInput },
                                )
                                GaliaisMenuRow("关闭分屏", icon = GaliaisIcons.Close, onClick = { ui.showMoreMenu = false; splitSecondId = null; focusedPaneIndex = 0; zoomedPaneIndex = -1; broadcastInput = false })
                            } else if (sessions.size >= 2) {
                                val other = sessions.firstOrNull { it.id != selectedId }
                                if (other != null) {
                                    GaliaisMenuRow("与「${other.title}」分屏", icon = GaliaisIcons.SplitVertical, onClick = { ui.showMoreMenu = false; splitSecondId = other.id })
                                }
                            }
                            MenuDivider()
                            GaliaisMenuRow("复制当前屏输出", icon = GaliaisIcons.Copy, enabled = focusedSession != null, onClick = {
                                ui.showMoreMenu = false
                                focusedSession?.let { s ->
                                    val txt = s.engine.extractAllVisible(scrollOffsets[s.id] ?: 0, manager.secretRedactionMode.value != com.galiais.agent.engine.terminal.SecretRedactionMode.OFF)
                                    if (txt.isNotEmpty()) copyToClipboard(txt, "已复制当前终端屏幕内容")
                                    else app.conversations.notify("当前屏幕没有可复制的内容")
                                }
                            })
                            GaliaisMenuRow("复制全部回滚日志", icon = GaliaisIcons.Download, enabled = focusedSession != null, onClick = {
                                ui.showMoreMenu = false
                                focusedSession?.let { s ->
                                    val full = s.engine.exportFullTranscript(maskCopies)
                                    if (full.isNotEmpty()) copyToClipboard(full, "已复制全部回滚输出（${full.length} 字符）")
                                    else app.conversations.notify("当前会话尚无输出记录")
                                }
                            })
                            if (maskCopies) {
                                GaliaisMenuRow("复制当前屏原文", icon = GaliaisIcons.Copy, enabled = focusedSession != null, onClick = {
                                    ui.showMoreMenu = false
                                    focusedSession?.let { copyToClipboard(it.engine.extractAllVisible(scrollOffsets[it.id] ?: 0)) }
                                })
                                GaliaisMenuRow("复制全部回滚原文", icon = GaliaisIcons.Download, enabled = focusedSession != null, onClick = {
                                    ui.showMoreMenu = false
                                    focusedSession?.let { copyToClipboard(it.engine.exportFullTranscript()) }
                                })
                            }
                            GaliaisMenuRow("粘贴剪贴板", icon = GaliaisIcons.ClipboardPaste, enabled = usable, onClick = { ui.showMoreMenu = false; triggerPaste() })
                            GaliaisMenuRow("提取终端链接 (URL)", icon = GaliaisIcons.Link, enabled = focusedSession != null, onClick = {
                                ui.showMoreMenu = false
                                val urls = focusedSession?.let { s -> s.engine.detectVisibleUrls(scrollOffsets[s.id] ?: 0).map { it.url }.distinct() }.orEmpty()
                                if (urls.isEmpty()) app.conversations.notify("当前输出中未检测到 URL") else ui.detectedUrls = urls
                            })
                            GaliaisMenuRow("清屏 (Ctrl+L)", icon = GaliaisIcons.Eraser, enabled = usable, onClick = {
                                ui.showMoreMenu = false
                                focusedSession?.let { s -> scrollOffsets[s.id] = 0; s.sendUserRaw("\u000c") }
                            })
                            GaliaisMenuRow("重置终端状态 (RIS)", icon = GaliaisIcons.Refresh, enabled = focusedSession != null, onClick = {
                                ui.showMoreMenu = false
                                focusedSession?.let { s ->
                                    scrollOffsets[s.id] = 0
                                    s.clearInputDraft()
                                    s.progressState.value = TerminalProgressState()
                                    s.engine.fullReset()
                                    app.conversations.notify("已重置终端画布与解析状态")
                                }
                            })
                            MenuDivider()
                            GaliaisMenuRow(if (showCommandBar) "隐藏命令输入栏" else "显示命令输入栏", icon = GaliaisIcons.Edit, onClick = { ui.showMoreMenu = false; showCommandBar = !showCommandBar })
                            GaliaisMenuRow(if (deckExpanded) "收起底部扩展副栏" else "展开符号 / F1–F12 扩展副栏", icon = GaliaisIcons.Keyboard, onClick = {
                                ui.showMoreMenu = false
                                deckExpanded = !deckExpanded
                                termPrefs.edit().putBoolean("extra_deck_expanded_v3", deckExpanded).apply()
                            })
                            GaliaisMenuRow(if (keepScreenOn) "关闭屏幕常亮" else "开启屏幕常亮", icon = GaliaisIcons.Sun, onClick = {
                                ui.showMoreMenu = false
                                keepScreenOn = !keepScreenOn
                                termPrefs.edit().putBoolean("keep_screen_on", keepScreenOn).apply()
                            })
                            if (focusedSession != null) {
                                GaliaisMenuRow("原位重连 (${focusedDims.first}×${focusedDims.second})", icon = GaliaisIcons.Refresh, onClick = {
                                    ui.showMoreMenu = false
                                    reconnectSession(focusedSession.id)
                                })
                            }
                            if (sessions.isNotEmpty()) {
                                MenuDivider()
                                GaliaisMenuRow("结束全部终端 (${sessions.size})", icon = GaliaisIcons.Trash, danger = true, onClick = { ui.showMoreMenu = false; ui.confirmEndAll = true })
                            }
                        }
                    }
                }
            }

            Box(Modifier.fillMaxWidth().height(0.5.dp).background(chromePalette.divider))

            if (showSearchBar) {
                TerminalSearchBar(
                    scheme = scheme,
                    query = ui.searchQuery,
                    options = ui.searchOptions,
                    matchCount = ui.searchMatches.size,
                    activeIndex = ui.searchActiveIdx,
                    onQueryChange = { ui.searchQuery = it },
                    onOptionsChange = { ui.searchOptions = it },
                    onPrev = { if (ui.searchMatches.isNotEmpty()) jumpToSearchMatch((ui.searchActiveIdx - 1 + ui.searchMatches.size) % ui.searchMatches.size) },
                    onNext = { if (ui.searchMatches.isNotEmpty()) jumpToSearchMatch((ui.searchActiveIdx + 1) % ui.searchMatches.size) },
                    onClose = { showSearchBar = false; ui.searchQuery = "" },
                )
            }

            // PowerShell 7 / Windows Terminal OSC 9;4 原生进度指示条（兼连接态不确定进度）
            if (focusedStatus == TermSessionStatus.CONNECTING || focusedProgress.mode in 1..4) {
                Box(Modifier.fillMaxWidth().height(2.dp).background(scheme.bgColor)) {
                    when {
                        focusedStatus == TermSessionStatus.CONNECTING || focusedProgress.mode == 3 -> {
                            GaliaisProgressBar(modifier = Modifier.fillMaxSize())
                        }
                        focusedProgress.mode in 1..4 -> {
                            val barColor = when (focusedProgress.mode) {
                                2 -> chromePalette.danger
                                4 -> chromePalette.warning
                                else -> scheme.accentColor
                            }
                            Box(
                                Modifier
                                    .fillMaxHeight()
                                    .fillMaxWidth((focusedProgress.percent.coerceIn(0, 100) / 100f).coerceAtLeast(0.02f))
                                    .background(barColor),
                            )
                        }
                    }
                }
            }

            ui.errorBanner?.let { msg ->
                Row(
                    Modifier.fillMaxWidth().background(chromePalette.dangerSurface).padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(msg, Modifier.weight(1f), color = chromePalette.danger, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    CompactActionButton(text = "关闭", ghost = true, onClick = { ui.errorBanner = null })
                }
            }

            if (focusedSession != null && (focusedStatus == TermSessionStatus.EXITED || focusedStatus == TermSessionStatus.ERROR)) {
                Row(
                    Modifier.fillMaxWidth().background(scheme.barColor).padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        focusedError ?: "会话已退出（退出码 ${focusedExitCode ?: 0}）",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (focusedStatus == TermSessionStatus.ERROR) chromePalette.danger else chromePalette.mutedFg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Surface(
                        onClick = { reconnectSession(focusedSession.id) },
                        shape = RoundedCornerShape(6.dp),
                        color = scheme.accentColor,
                    ) {
                        Text("重连", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = scheme.bgColor, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
                    }
                }
            }

            // 2. 纯 Compose PowerShell 终端画布区（显式稳定分屏轴向 + 可拖拽分割线 + 单一全局 IME 视图 + 悬浮预测条）
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(scheme.bgColor),
            ) {
                val containerPxW = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
                val containerPxH = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
                val isHorizontalSplit = splitAxis == "horizontal"

                // 全终端唯一共享 IME 桥接视图（位于分屏分支外部，切换单/分屏、纵/横分屏与窗格永不断连、永不抢焦点）
                AndroidView(
                    factory = { ctx ->
                        TerminalImeInputView(ctx).also { v -> unifiedImeView = v }
                    },
                    update = { v ->
                        unifiedImeView = v
                        v.modifiers = stickyModifiers
                        v.inputEnabled = usable && !showSearchBar
                        v.onComposingChanged = { ui.composingText = it }
                        v.onDispatchKey = { key, ctrl, alt, shift ->
                            inputTargets().map { t ->
                                scrollOffsets[t.id] = 0
                                t.engine.sendKey(key, ctrl = ctrl, alt = alt, shift = shift)
                            }.let { results -> results.isNotEmpty() && results.all { it } }
                        }
                        v.onDispatchChar = { cp, ctrl, alt ->
                            inputTargets().map { t ->
                                scrollOffsets[t.id] = 0
                                t.engine.sendChar(cp, ctrl = ctrl, alt = alt)
                            }.let { results -> results.isNotEmpty() && results.all { it } }
                        }
                        v.onDispatchText = { txt ->
                            inputTargets().map { t ->
                                scrollOffsets[t.id] = 0
                                t.engine.sendText(txt)
                            }.let { results -> results.isNotEmpty() && results.all { it } }
                        }
                        v.onInputSent = {
                            latestFocused?.let { s -> if ((scrollOffsets[s.id] ?: 0) != 0) scrollOffsets[s.id] = 0 }
                        }
                        v.onShortcut = { action ->
                            when (action) {
                                "copy" -> latestFocused?.let { s ->
                                    val txt = s.engine.extractAllVisible(scrollOffsets[s.id] ?: 0, manager.secretRedactionMode.value != com.galiais.agent.engine.terminal.SecretRedactionMode.OFF)
                                    if (txt.isNotEmpty()) copyToClipboard(txt, "已复制当前屏幕内容")
                                }
                                "paste" -> triggerPaste()
                                "search" -> { showSearchBar = !showSearchBar; if (!showSearchBar) ui.searchQuery = "" }
                                "history" -> ui.showHistorySheet = true
                                "zoom_in" -> updateFontSize(preferredFontSizeSp + 0.5f, fromPinch = true)
                                "zoom_out" -> updateFontSize(preferredFontSizeSp - 0.5f, fromPinch = true)
                                "zoom_reset" -> {
                                    manager.setLayoutMode(TerminalLayoutMode.AUTO_FIT)
                                    manager.setPreferredFontSizeSp(TerminalLayoutCalculator.DEFAULT_FONT_SIZE_SP)
                                }
                            }
                        }
                    },
                    modifier = Modifier.size(1.dp).alpha(0f),
                )

                val renderSplitPane: @Composable (LiveTerminalSession, Int, Boolean, Modifier) -> Unit = { sess, idx, showMiniHeader, mod ->
                    val isFocused = focusedPaneIndex == idx || !isSplitActive
                    val st by sess.status.collectAsState()
                    val pTitle by sess.dynamicTitle.collectAsState()
                    val pDims by sess.dimensions.collectAsState()
                    key(sess.id) {
                        Column(
                            modifier = mod.let { m ->
                                if (showMiniHeader) {
                                    m.border(if (isFocused) 1.25.dp else 0.5.dp, if (isFocused) scheme.accentColor else scheme.borderColor)
                                } else m
                            },
                        ) {
                            if (showMiniHeader) {
                                TerminalSplitPaneHeader(
                                    title = pTitle.ifBlank { sess.title },
                                    dims = pDims,
                                    scheme = scheme,
                                    focused = isFocused,
                                    isHorizontalSplit = isHorizontalSplit,
                                    isZoomed = zoomedPaneIndex == idx,
                                    broadcastActive = broadcastInput,
                                    onFocus = {
                                        focusedPaneIndex = idx
                                        unifiedImeView?.focusAndShowIme()
                                    },
                                    onToggleAxis = { splitAxis = if (isHorizontalSplit) "vertical" else "horizontal" },
                                    onToggleZoom = {
                                        zoomedPaneIndex = if (zoomedPaneIndex == idx) -1 else idx
                                        focusedPaneIndex = idx
                                    },
                                    onClosePane = { requestCloseSession(sess) },
                                )
                            }
                            PowerShellTerminalCanvas(
                                engine = sess.engine,
                                fonts = manager.fonts,
                                scheme = scheme,
                                cursorStyle = cursorStyle,
                                fontSizeSp = preferredFontSizeSp,
                                layoutMode = layoutMode,
                                boxDrawingEnabled = boxDrawingEnabled,
                                minContrastEnabled = minContrastEnabled,
                                semanticHighlightEnabled = semanticHighlightEnabled,
                                secretRedactionMode = secretRedactionMode,
                                visualBellPulse = if (isFocused) ui.visualBellPulse else 0,
                                inputEnabled = st == TermSessionStatus.RUNNING,
                                focusedPane = isFocused,
                                searchMatches = if (isFocused) ui.searchMatches else emptyList(),
                                activeSearchIndex = if (isFocused) ui.searchActiveIdx else 0,
                                scrollOffsetLines = scrollOffsets[sess.id] ?: 0,
                                composingText = if (isFocused) ui.composingText else "",
                                onScrollOffsetChange = { scrollOffsets[sess.id] = it },
                                onFontSizePinch = { nextSp -> updateFontSize(nextSp, fromPinch = true) },
                                onCopyText = { copyToClipboard(it) },
                                onOpenUrl = ::openExternalUrl,
                                onOpenFileLink = ::openSmartFileLink,
                                onFocusPane = { focusedPaneIndex = idx },
                                onRequestImeFocus = {
                                    focusedPaneIndex = idx
                                    unifiedImeView?.focusAndShowIme()
                                },
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                            )
                        }
                    }
                }

                when {
                    primarySession != null && secondarySession != null && zoomedPaneIndex == 0 -> {
                        renderSplitPane(primarySession, 0, true, Modifier.fillMaxSize())
                    }
                    primarySession != null && secondarySession != null && zoomedPaneIndex == 1 -> {
                        renderSplitPane(secondarySession, 1, true, Modifier.fillMaxSize())
                    }
                    primarySession != null && secondarySession != null -> {
                        val w1 = splitRatio.coerceIn(0.25f, 0.75f)
                        val w2 = (1f - w1).coerceIn(0.25f, 0.75f)
                        if (isHorizontalSplit) {
                            Row(Modifier.fillMaxSize()) {
                                renderSplitPane(primarySession, 0, true, Modifier.weight(w1).fillMaxHeight())
                                Box(
                                    modifier = Modifier
                                        .width(10.dp)
                                        .fillMaxHeight()
                                        .background(scheme.chromeColor)
                                        .pointerInput(containerPxW) {
                                            detectTapGestures(onDoubleTap = { splitRatio = 0.5f })
                                        }
                                        .pointerInput(containerPxW) {
                                            detectDragGestures { change, drag ->
                                                change.consume()
                                                splitRatio = (splitRatio + drag.x / containerPxW).coerceIn(0.25f, 0.75f)
                                            }
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(Modifier.width(3.dp).height(28.dp).clip(CircleShape).background(scheme.borderColor))
                                }
                                renderSplitPane(secondarySession, 1, true, Modifier.weight(w2).fillMaxHeight())
                            }
                        } else {
                            Column(Modifier.fillMaxSize()) {
                                renderSplitPane(primarySession, 0, true, Modifier.weight(w1).fillMaxWidth())
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(10.dp)
                                        .background(scheme.chromeColor)
                                        .pointerInput(containerPxH) {
                                            detectTapGestures(onDoubleTap = { splitRatio = 0.5f })
                                        }
                                        .pointerInput(containerPxH) {
                                            detectDragGestures { change, drag ->
                                                change.consume()
                                                splitRatio = (splitRatio + drag.y / containerPxH).coerceIn(0.25f, 0.75f)
                                            }
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(Modifier.width(28.dp).height(3.dp).clip(CircleShape).background(scheme.borderColor))
                                }
                                renderSplitPane(secondarySession, 1, true, Modifier.weight(w2).fillMaxWidth())
                            }
                        }
                    }
                    primarySession != null -> {
                        renderSplitPane(primarySession, 0, false, Modifier.fillMaxSize())
                    }
                    else -> {
                        Column(
                            modifier = Modifier.fillMaxSize().padding(24.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("当前无活跃终端会话", style = MaterialTheme.typography.titleMedium, color = scheme.fgColor)
                            Spacer(Modifier.height(6.dp))
                            Text(
                                if (runtime.ready) "可新建本地 Linux 终端，或原生直连任意 SSH 主机。"
                                else "本地 Linux 运行环境未启动，你仍可直接原生连接 SSH 主机，或先启动本地环境。",
                                style = MaterialTheme.typography.bodySmall,
                                color = chromePalette.mutedFg,
                            )
                            Spacer(Modifier.height(14.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (runtime.ready) PrimaryPillButton("新建本地终端", onClick = { openNewLocal(cwd) })
                                else SecondaryPillButton("启动本地环境", enabled = runtime.bound && !runtime.busy, onClick = app.runtime::start)
                                PrimaryPillButton("快捷连 SSH", onClick = { ui.showQuickConnect = true })
                            }
                        }
                    }
                }

                // 零高度抖动 PSReadLine 悬浮预测建议胶囊（位于视口内部底部，绝不改变终端行列尺寸）
                val activeDraft = if (showCommandBar && ui.commandLine.isNotBlank()) ui.commandLine else focusedLiveDraft
                if (usable && prediction != null && prediction.length > activeDraft.trimStart().length) {
                    PsReadLineOverlayPill(
                        scheme = scheme,
                        liveDraft = activeDraft,
                        prediction = prediction,
                        onAccept = { full ->
                            if (showCommandBar && ui.commandLine.isNotBlank()) ui.commandLine = full
                            else inputTargets().forEach { it.acceptPrediction(full) }
                        },
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }

                // 终端内置硬件加速悬浮画中画 / 全屏视频播放器（支持边看边输入，兼容 OSC 1338 / 点击链接 / 手动输入）
                ui.activeVideo?.let { src ->
                    TerminalVideoPlayerOverlay(
                        app = app,
                        source = src,
                        scheme = scheme,
                        onDismiss = { ui.activeVideo = null },
                    )
                }
            }

            // 3. 紧凑单排优先 + 可折叠单层扩展副栏底座
            TerminalExtraKeysDock(
                scheme = scheme,
                usable = usable,
                imeOpen = isImeOpen,
                deckExpanded = deckExpanded,
                deckSubPage = ui.deckSubPage,
                showCommandBar = showCommandBar,
                commandLine = ui.commandLine,
                onCommandLineChange = { ui.commandLine = it },
                onSubmitCommandLine = ::submitCommandLine,
                onHistoryPrev = {
                    if (history.isNotEmpty()) {
                        ui.historyCursor = (ui.historyCursor + 1).coerceAtMost(history.lastIndex)
                        ui.commandLine = history[ui.historyCursor]
                    }
                },
                onHistoryNext = {
                    if (ui.historyCursor > 0) {
                        ui.historyCursor -= 1
                        ui.commandLine = history[ui.historyCursor]
                    } else {
                        ui.historyCursor = -1
                        ui.commandLine = ""
                    }
                },
                modifiers = stickyModifiers,
                onToggleDeck = {
                    deckExpanded = !deckExpanded
                    termPrefs.edit().putBoolean("extra_deck_expanded_v3", deckExpanded).apply()
                },
                onSelectSubPage = { ui.deckSubPage = it },
                onDispatchKey = { key ->
                    val targets = inputTargets()
                    if (targets.isEmpty()) return@TerminalExtraKeysDock
                    val ctrl = stickyModifiers.isCtrlActive()
                    val alt = stickyModifiers.isAltActive()
                    val shift = stickyModifiers.isShiftActive()
                    targets.forEach { t ->
                        scrollOffsets[t.id] = 0
                        t.engine.sendKey(key = key, ctrl = ctrl, alt = alt, shift = shift)
                    }
                    stickyModifiers.clearTransients()
                },
                onSendRaw = { raw ->
                    val targets = inputTargets()
                    if (targets.isEmpty()) return@TerminalExtraKeysDock
                    val ctrl = stickyModifiers.isCtrlActive()
                    val alt = stickyModifiers.isAltActive()
                    targets.forEach { t ->
                        scrollOffsets[t.id] = 0
                        if ((ctrl || alt) && raw.length == 1 && raw[0].code >= 0x20) {
                            t.engine.sendChar(raw[0].code, ctrl = ctrl, alt = alt)
                        } else {
                            t.sendUserRaw(raw)
                        }
                    }
                    stickyModifiers.clearTransients()
                },
                onToggleIme = {
                    if (isImeOpen) {
                        unifiedImeView?.hideIme()
                    } else {
                        unifiedImeView?.focusAndShowIme()
                    }
                },
                onOpenSnippets = { ui.showSnippets = true },
                onOpenHistory = { ui.showHistorySheet = true },
            )
        }

        // 浮层与确认弹窗
        if (ui.showAppearance) {
            TerminalAppearanceSheet(
                currentTheme = scheme,
                currentCursor = cursorStyle,
                layoutMode = layoutMode,
                currentDims = focusedDims,
                boxDrawingEnabled = boxDrawingEnabled,
                minContrastEnabled = minContrastEnabled,
                semanticHighlightEnabled = semanticHighlightEnabled,
                secretRedactionMode = secretRedactionMode,
                safeGuardEnabled = safeGuardEnabled,
                bellHapticEnabled = bellHapticEnabled,
                visualBellEnabled = visualBellEnabled,
                fontSizeSp = preferredFontSizeSp,
                onSelectTheme = manager::setTheme,
                onSelectCursor = manager::setCursorStyle,
                onSelectLayoutMode = manager::setLayoutMode,
                onToggleBoxDrawing = manager::setBoxDrawingEnabled,
                onToggleMinContrast = manager::setMinContrastEnabled,
                onToggleSemanticHighlight = manager::setSemanticHighlightEnabled,
                onSelectSecretMode = manager::setSecretRedactionMode,
                onToggleSafeGuard = manager::setSafeGuardEnabled,
                onToggleBellHaptic = manager::setBellHapticEnabled,
                onToggleVisualBell = manager::setVisualBellEnabled,
                onFontDelta = { d -> updateFontSize(preferredFontSizeSp + d) },
                onFontReset = { manager.setPreferredFontSizeSp(TerminalLayoutCalculator.DEFAULT_FONT_SIZE_SP) },
                onDismiss = { ui.showAppearance = false },
            )
        }
        if (ui.showHistorySheet) {
            TerminalHistorySearchSheet(
                scheme = scheme,
                history = history,
                onFill = { cmd ->
                    ui.showHistorySheet = false
                    inputTargets().forEach { t ->
                        scrollOffsets[t.id] = 0
                        t.engine.sendText(cmd)
                    }
                },
                onRun = { cmd ->
                    ui.showHistorySheet = false
                    val targets = inputTargets()
                    if (targets.isNotEmpty()) {
                        runWithSafeGuard(cmd, targets.any { it.isSsh }) {
                            targets.forEach { t ->
                                scrollOffsets[t.id] = 0
                                t.sendUserRaw(cmd + "\r")
                            }
                        }
                    }
                },
                onDismiss = { ui.showHistorySheet = false },
            )
        }
        ui.pendingDangerAction?.let { (warn, proceed) ->
            GaliaisConfirmDialog(
                title = "高危命令拦截：${warn.title}",
                message = "${warn.reason}\n\n确认仍要在当前终端执行吗？",
                confirmText = "确认执行",
                danger = true,
                onConfirm = { ui.pendingDangerAction = null; proceed() },
                onDismiss = { ui.pendingDangerAction = null },
            )
        }
        ui.openingEditorFile?.let { (ref, line) ->
            CodeEditorDialog(
                app = app,
                fileRef = ref,
                initialLine = line,
                onDismiss = { ui.openingEditorFile = null },
            )
        }
        ui.openingRichViewerFile?.let { ref ->
            UniversalFileViewerDialog(
                app = app,
                fileRef = ref,
                siblingImages = listOf(ref),
                onOpenInEditor = { r -> ui.openingRichViewerFile = null; ui.openingEditorFile = r to null },
                onSaveExternal = { app.conversations.notify("请在文件页导出：${it.name}") },
                onExtracted = { app.conversations.notify("解压完成") },
                onDismiss = { ui.openingRichViewerFile = null },
            )
        }
        if (ui.showMediaUrlDialog) {
            var mediaInput by remember { mutableStateOf("") }
            GaliaisAlertDialog(
                onDismissRequest = { ui.showMediaUrlDialog = false },
                title = "播放视频或渲染媒体",
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "输入本地/Linux 文件路径（如 /sdcard/demo.mp4、README.md、report.pdf）或在线视频流 URL（MP4/WebM/HLS .m3u8）。命令行也可直接输出 OSC 1338;play=<路径> 自动唤起。",
                            style = MaterialTheme.typography.bodySmall,
                            color = G.inkMuted,
                        )
                        GaliaisTextField(
                            value = mediaInput,
                            onValueChange = { mediaInput = it },
                            label = { Text("文件路径或视频 URL") },
                            placeholder = { Text("https://... 或 /home/agent/demo.mp4") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                },
                confirmButton = {
                    CompactActionButton(text = "立即播放/渲染", ghost = true, enabled = mediaInput.isNotBlank(), onClick = {
                            val src = mediaInput.trim()
                            ui.showMediaUrlDialog = false
                            openTerminalMediaInput(src)
                        })
                },
                dismissButton = { CompactActionButton(text = "取消", ghost = true, onClick = { ui.showMediaUrlDialog = false }) },
            )
        }
        ui.pasteDraft?.let { draft ->
            GaliaisConfirmDialog(
                title = "粘贴多行内容？",
                message = "包含换行符（共 ${draft.length} 字），将在终端中逐行执行：\n\n${draft.take(260)}",
                confirmText = "粘贴",
                onConfirm = {
                    val targets = inputTargets()
                    ui.pasteDraft = null
                    runWithSafeGuard(draft, targets.any { it.isSsh }) {
                        targets.forEach { it.engine.sendPaste(draft) }
                    }
                },
                onDismiss = { ui.pasteDraft = null },
            )
        }
        ui.confirmEndTarget?.let { target ->
            GaliaisConfirmDialog(
                title = if (ui.returnAfterClose) "返回聊天？" else "结束终端「${target.title}」？",
                message = if (ui.returnAfterClose) "继续在聊天页编辑需要结束此 Codex 终端。终端中正在执行的任务会中断。" else "该会话正在运行，关闭后将断开当前连接。",
                confirmText = if (ui.returnAfterClose) "结束并返回" else "结束",
                danger = true,
                onConfirm = {
                    ui.confirmEndTarget = null
                    if (ui.returnAfterClose) {
                        ui.returnAfterClose = false
                        terminalScope.launch {
                            try {
                                manager.finishConversationTerminal(target)
                                onDismiss()
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (error: Exception) {
                                ui.errorBanner = error.message
                            }
                        }
                    } else closeSession(target.id)
                },
                onDismiss = { ui.confirmEndTarget = null; ui.returnAfterClose = false },
            )
        }
        if (ui.confirmEndAll) {
            GaliaisConfirmDialog(
                title = "结束全部 ${sessions.size} 个终端？",
                message = "将断开所有本地及 SSH 终端会话。",
                confirmText = "全部结束",
                danger = true,
                onConfirm = {
                    ui.confirmEndAll = false
                    manager.closeAllSessions()
                    scrollOffsets.clear()
                    selectedId = null
                    splitSecondId = null
                    focusedPaneIndex = 0
                    zoomedPaneIndex = -1
                    broadcastInput = false
                },
                onDismiss = { ui.confirmEndAll = false },
            )
        }
        if (ui.showQuickConnect) {
            QuickConnectSshDialog(
                availableKeys = sshKeys,
                onDismiss = { ui.showQuickConnect = false },
                onConnect = { host, save, pwd ->
                    ui.showQuickConnect = false
                    if (save) runCatching { app.envSsh.upsertSshHost(host, pwd) }
                    openNewSsh(host)
                },
            )
        }
        if (ui.showSnippets) {
            TerminalSnippetsSheet(
                snippets = snippets,
                onSend = { sn ->
                    ui.showSnippets = false
                    val payload = if (sn.autoEnter) sn.command + "\r" else sn.command
                    val targets = inputTargets()
                    if (targets.isNotEmpty()) {
                        runWithSafeGuard(sn.command, targets.any { it.isSsh }) {
                            targets.forEach { t ->
                                scrollOffsets[t.id] = 0
                                t.sendUserRaw(payload)
                            }
                        }
                    }
                },
                onSave = manager::saveSnippet,
                onDelete = manager::deleteSnippet,
                onDismiss = { ui.showSnippets = false },
            )
        }
        ui.sftpHost?.let { host ->
            SftpBrowserSheet(
                app = app,
                host = host,
                files = files,
                localDefaultDir = appSettings.defaultCwd,
                onOpenTerminalAt = { remotePath ->
                    ui.sftpHost = null
                    openNewSsh(host.copy(defaultPath = remotePath))
                },
                onDismiss = { ui.sftpHost = null },
            )
        }
        ui.detectedUrls?.let { urls ->
            GaliaisAlertDialog(
                onDismissRequest = { ui.detectedUrls = null },
                title = "终端中的链接 (${urls.size})",
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        urls.take(10).forEach { u ->
                            Text(
                                u,
                                fontFamily = Mono,
                                fontSize = 12.sp,
                                color = scheme.accentColor,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth().clickable { ui.detectedUrls = null; openExternalUrl(u) }.padding(vertical = 4.dp),
                            )
                        }
                    }
                },
                confirmButton = { CompactActionButton(text = "关闭", ghost = true, onClick = { ui.detectedUrls = null }) },
            )
        }
        PluginSlotOverlayHost(
            app = app,
            cwd = focusedSession?.cwd ?: cwd,
            openingSurface = ui.openingPluginSurface,
            openingPanel = ui.openingPluginPanel,
            onOpenSurface = { ui.openingPluginSurface = it },
            onOpenPanel = { ui.openingPluginPanel = it },
        )
    }
}

/** 终端浮层的纯 UI 状态：独立于组合 lambda 的捕获列表，避免单个方法寄存器超限。 */
private class TerminalSheetUiState {
    var deckSubPage by mutableStateOf(ExtraKeysSubPage.SYMBOLS_NAV)
    var searchQuery by mutableStateOf("")
    var searchOptions by mutableStateOf(TerminalSearchOptions())
    var searchMatches by mutableStateOf(emptyList<TerminalSearchMatch>())
    var searchActiveIdx by mutableIntStateOf(0)
    var commandLine by mutableStateOf("")
    var composingText by mutableStateOf("")
    var historyCursor by mutableIntStateOf(-1)
    var showNewMenu by mutableStateOf(false)
    var showMoreMenu by mutableStateOf(false)
    var showAppearance by mutableStateOf(false)
    var showHistorySheet by mutableStateOf(false)
    var showQuickConnect by mutableStateOf(false)
    var showSnippets by mutableStateOf(false)
    var sftpHost by mutableStateOf(null as SshHostConfig?)
    var detectedUrls by mutableStateOf(null as List<String>?)
    var confirmEndTarget by mutableStateOf(null as LiveTerminalSession?)
    var returnAfterClose by mutableStateOf(false)
    var confirmEndAll by mutableStateOf(false)
    var pasteDraft by mutableStateOf(null as String?)
    var pendingDangerAction by mutableStateOf(null as Pair<TerminalDangerWarning, () -> Unit>?)
    var openingEditorFile by mutableStateOf(null as Pair<FileRef, Int?>?)
    var activeVideo by mutableStateOf(null as TerminalVideoSource?)
    var openingRichViewerFile by mutableStateOf(null as FileRef?)
    var showMediaUrlDialog by mutableStateOf(false)
    var visualBellPulse by mutableIntStateOf(0)
    var errorBanner by mutableStateOf(null as String?)
    var openingPluginSurface by mutableStateOf(null as Pair<String, String>?)
    var openingPluginPanel by mutableStateOf(null as Pair<String, com.galiais.agent.engine.ChatArtifact>?)
}
