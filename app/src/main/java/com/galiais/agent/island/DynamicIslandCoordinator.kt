package com.galiais.agent.island

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Build
import android.view.Display
import com.galiais.agent.MainActivity
import com.galiais.agent.engine.AppSettings
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationRepository
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.PendingRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

internal class IslandCapabilityRefresh {
    private val requests = Channel<Unit>(Channel.CONFLATED)

    fun request() {
        requests.trySend(Unit)
    }

    suspend fun collect(probeAndPublish: suspend () -> Unit) {
        for (request in requests) {
            delay(100L)
            requests.tryReceive() // Coalesce resumes during the delay. Requests during the probe trigger one more pass.
            probeAndPublish()
        }
    }
}

internal data class IslandActivityVisibility(
    val mainForegroundCount: Int = 0,
    val bubbleActivityCount: Int = 0,
    private val otherActivityCount: Int = 0,
) {
    val anyVisible: Boolean get() = mainForegroundCount > 0 || bubbleActivityCount > 0 || otherActivityCount > 0

    fun changed(activityClass: Class<out Activity>, started: Boolean): IslandActivityVisibility {
        val delta = if (started) 1 else -1
        return when (activityClass) {
            MainActivity::class.java -> copy(mainForegroundCount = (mainForegroundCount + delta).coerceAtLeast(0))
            AgentBubbleActivity::class.java -> copy(bubbleActivityCount = (bubbleActivityCount + delta).coerceAtLeast(0))
            else -> copy(otherActivityCount = (otherActivityCount + delta).coerceAtLeast(0))
        }
    }

    fun shouldShowBubble(config: DynamicIslandConfig, state: DynamicIslandState): Boolean =
        mainForegroundCount == 0 && config.enabled && config.bubblesEnabled && (state.isOngoing || state.isUrgent)
}

/**
 * Solbraid 灵动岛统一协调器：
 * - 订阅会话运行态、待审批/提问队列、设置变更与前后台切换；
 * - 智能节流系统通知频率（状态切换零延迟，流式内容 ~750ms 合并防系统限流）；
 * - 按设备能力自动路由 Android 16 Live Updates / 小米超级岛 / Flyme 实况胶囊 / 悬浮灵动岛。
 */
class DynamicIslandCoordinator(
    private val app: Application,
    private val settings: AppSettings,
    private val conversations: ConversationRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val capabilitiesFlow = MutableStateFlow(
        DynamicIslandCapabilities(Build.VERSION.SDK_INT, IslandRomFlavor.ANDROID_NATIVE, notificationsEnabled = false),
    )
    private val capabilityRefresh = IslandCapabilityRefresh()
    private var targetDisplayId = Display.DEFAULT_DISPLAY
    val capabilities: StateFlow<DynamicIslandCapabilities> = capabilitiesFlow.asStateFlow()

    private val stateFlow = MutableStateFlow(DynamicIslandState())
    val state: StateFlow<DynamicIslandState> = stateFlow.asStateFlow()

    private val foregroundFlow = MutableStateFlow(false)
    val isAppForeground: StateFlow<Boolean> = foregroundFlow.asStateFlow()
    private val previewFlow = MutableStateFlow<DynamicIslandState?>(null)
    private val completionFlow = MutableStateFlow<IslandCompletionBanner?>(null)
    private val activeConvFlow = MutableStateFlow<ConversationKey?>(null)

    private val visibilityFlow = MutableStateFlow(IslandActivityVisibility())
    private val previouslyRunning = LinkedHashMap<ConversationKey, Long>()
    private val observedQuestions = IslandObservedQuestions()
    private var suppressedOverlayTurnTag: String? = null

    private var previewTimeoutJob: Job? = null
    private var completionTimeoutJob: Job? = null
    private var throttledNotifyJob: Job? = null
    private var throttledBubbleJob: Job? = null
    private var throttledOverlayJob: Job? = null
    private var lastNotifiedAtMs: Long = 0L
    private var lastNotifiedSignature: String? = null
    private var lastNotifiedPhase: IslandPhase = IslandPhase.IDLE
    private var lastUrgentAlertKey: String? = null
    private var nativeNotifActive: Boolean = false
    private var bubbleActive: Boolean = false
    private var lastBubbleSignature: String? = null
    private var lastBubbleAtMs: Long = 0L
    private var overlayShown: Boolean = false
    private var lastOverlaySignature: String? = null
    private var lastOverlayAtMs: Long = 0L
    private var lastCueRequestKey: String? = null
    private val cuePlayer = ApprovalCuePlayer(app)

    private val overlay = DynamicIslandOverlayController(
        app = app,
        onOpenConversation = { st -> openConversationFromIsland(st) },
        onApprove = { act ->
            if (act.requestId == "preview" || stateFlow.value.isPreview) stopPreview()
            else conversations.resolveFromNotification(act.engineId, act.requestId, allow = true)
        },
        onDeny = { act ->
            if (act.requestId == "preview" || stateFlow.value.isPreview) stopPreview()
            else conversations.resolveFromNotification(act.engineId, act.requestId, allow = false)
        },
        onInterrupt = { st ->
            st.conversationKey?.let { key -> conversations.interrupt(key) }
        },
        onDismiss = { dismissCurrentIsland() },
    )

    init {
        scope.launch {
            capabilityRefresh.collect {
                capabilitiesFlow.value = withContext(Dispatchers.IO) { DynamicIslandRomSupport.probe(app) }
                renderCurrent(forceImmediateNotification = true)
            }
        }
        refreshCapabilities()
        registerActivityLifecycle()
        observeStateSources()
        conversations.attachDynamicIslandHooks(
            handlesApprovalNotifications = ::handlesApprovalNotifications,
            onActiveConversationChanged = ::setActiveConversation,
        )
    }

    /** 当灵动岛开启且接管审批/提问提醒时，由本协调器统一发出（避免与旧审批通知重复弹窗）。 */
    fun handlesApprovalNotifications(): Boolean {
        val cfg = settings.state.value.dynamicIsland
        val caps = capabilitiesFlow.value
        return cfg.enabled && cfg.showApprovalsAndQuestions && (caps.notificationsEnabled || caps.canDrawOverlays)
    }

    fun setActiveConversation(key: ConversationKey?) {
        activeConvFlow.value = key
    }

    fun refreshCapabilities() = capabilityRefresh.request()

    fun startPreview(approvalPreview: Boolean) {
        previewTimeoutJob?.cancel()
        val now = System.currentTimeMillis()
        val previewState = if (approvalPreview) {
            DynamicIslandState(
                phase = IslandPhase.APPROVAL,
                engineLabel = "Codex",
                conversationTitle = "灵动岛审批预览",
                chipText = "待审批",
                title = "允许执行终端命令？",
                subtitle = "./gradlew :app:testDebugUnitTest",
                startedAtMs = now,
                pendingRequestCount = 1,
                approvalAction = IslandApprovalAction(
                    engineId = "codex",
                    requestId = "preview",
                    allowOnceSupported = true,
                ),
                updatedAtMs = now,
                isPreview = true,
            )
        } else {
            DynamicIslandState(
                phase = IslandPhase.TOOL_RUNNING,
                engineLabel = "Claude Code",
                conversationTitle = "重构灵动岛",
                chipText = "3/5",
                title = "重构灵动岛",
                subtitle = "正在运行单元测试与构建校验",
                startedAtMs = now - 18_000L,
                progressPercent = 64,
                stepSummary = "3/5 步",
                activeTaskCount = 1,
                updatedAtMs = now,
                isPreview = true,
            )
        }
        suppressedOverlayTurnTag = null
        previewFlow.value = previewState
        previewTimeoutJob = scope.launch {
            delay(10_000L)
            if (previewFlow.value == previewState) {
                previewFlow.value = null
            }
        }
    }

    fun stopPreview() {
        previewTimeoutJob?.cancel()
        previewTimeoutJob = null
        previewFlow.value = null
    }

    fun launchBubblePreview(): Boolean =
        AgentBubbleManager.launchPreviewBubble(app, activeConvFlow.value)

    fun canDisplayBubbles(): Boolean = AgentBubbleManager.canPostBubbles(app)

    fun dismissCurrentIsland() {
        val cur = stateFlow.value
        if (cur.isPreview) {
            stopPreview()
            return
        }
        if (!cur.isOngoing) {
            completionTimeoutJob?.cancel()
            completionFlow.value = null
            if (nativeNotifActive) {
                DynamicIslandNotificationAdapter.cancel(app)
                nativeNotifActive = false
            }
            if (overlayShown) {
                overlay.hide()
                overlayShown = false
                lastOverlaySignature = null
            }
            return
        }
        suppressedOverlayTurnTag = "${cur.conversationKey?.route}:${cur.startedAtMs}"
        if (overlayShown) {
            overlay.hide()
            overlayShown = false
            lastOverlaySignature = null
        }
    }

    private fun openConversationFromIsland(st: DynamicIslandState) {
        if (st.isPreview) {
            stopPreview()
            return
        }
        st.conversationKey?.let { key -> conversations.requestOpenConversation(key) }
        runCatching {
            app.startActivity(DynamicIslandNotificationAdapter.buildOpenConversationIntent(app, st))
        }
    }

    private fun registerActivityLifecycle() {
        fun updateVisibility(activity: Activity, started: Boolean) {
            val next = visibilityFlow.value.changed(activity.javaClass, started)
            visibilityFlow.value = next
            foregroundFlow.value = next.anyVisible
        }
        app.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) {
                    updateVisibility(activity, started = true)
                }

                override fun onActivityResumed(activity: Activity) {
                    @Suppress("DEPRECATION")
                    val displayId = activity.windowManager.defaultDisplay.displayId
                    if (targetDisplayId != displayId) {
                        targetDisplayId = displayId
                        if (overlayShown) overlay.update(stateFlow.value, settings.state.value.dynamicIsland.overlayOffsetYDp, displayId)
                    }
                    refreshCapabilities()
                }

                override fun onActivityStopped(activity: Activity) {
                    updateVisibility(activity, started = false)
                }

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            },
        )
    }

    private fun observeStateSources() {
        scope.launch {
            conversations.conversations.collect { convMap ->
                trackRunningTransitions(convMap)
            }
        }
        scope.launch {
            conversations.requests.collect { reqs ->
                val head = reqs.firstOrNull()
                if (head == null) {
                    lastCueRequestKey = null
                } else {
                    val cueKey = "${head.conversation?.route ?: head.engine.id}:${head.requestId}"
                    if (cueKey != lastCueRequestKey) {
                        lastCueRequestKey = cueKey
                        if (settings.state.value.approvalSoundEnabled) {
                            val kind = if (head is PendingRequest.UserInput || head is PendingRequest.Elicitation) {
                                ApprovalCuePlayer.CueKind.QUESTION
                            } else {
                                ApprovalCuePlayer.CueKind.APPROVAL
                            }
                            cuePlayer.play(kind)
                        }
                    }
                }
            }
        }
        scope.launch {
            combine(
                conversations.conversations,
                conversations.requests,
                settings.state,
                capabilitiesFlow,
                visibilityFlow,
                previewFlow,
                completionFlow,
                activeConvFlow,
            ) { values ->
                @Suppress("UNCHECKED_CAST")
                val convs = values[0] as Map<ConversationKey, ConversationState>
                @Suppress("UNCHECKED_CAST")
                val reqs = values[1] as List<PendingRequest>
                val stSettings = values[2] as com.galiais.agent.engine.SettingsState
                val caps = values[3] as DynamicIslandCapabilities
                val visibility = values[4] as IslandActivityVisibility
                val preview = values[5] as DynamicIslandState?
                val completion = values[6] as IslandCompletionBanner?
                val activeKey = values[7] as ConversationKey?
                SnapshotInputs(convs, reqs, stSettings.dynamicIsland, caps, visibility, preview, completion, activeKey)
            }.collect { input ->
                val pendingKeys = observedQuestions.update(input.conversations, input.activeKey)
                val nextState = input.preview ?: DynamicIslandStateProjector.project(
                    conversations = input.conversations,
                    requests = input.requests,
                    config = input.config,
                    activeConversationKey = input.activeKey,
                    sessionObservedKeys = pendingKeys,
                    pendingQuestion = observedQuestions::pendingText,
                    completionBanner = input.completion,
                )
                stateFlow.value = nextState
                applyDelivery(nextState, input.config, input.capabilities, input.visibility, forceImmediate = false)
            }
        }
    }

    private fun trackRunningTransitions(convMap: Map<ConversationKey, ConversationState>) {
        val now = System.currentTimeMillis()
        val currentlyRunning = convMap.values.filter { it.running }
        for (c in currentlyRunning) {
            observedQuestions.observe(c.summary.key)
            if (c.summary.key !in previouslyRunning) {
                previouslyRunning[c.summary.key] = c.turnStartedAt ?: now
                // 新任务开始时清掉上一轮完成横幅
                if (completionFlow.value != null) {
                    completionTimeoutJob?.cancel()
                    completionFlow.value = null
                }
            }
        }
        val finishedKeys = previouslyRunning.keys.filter { k -> convMap[k]?.running != true }
        if (finishedKeys.isNotEmpty()) {
            var latestFinished: IslandCompletionBanner? = null
            for (k in finishedKeys) {
                val startedAt = previouslyRunning.remove(k) ?: now
                val conv = convMap[k] ?: continue
                val (failed, summary) = DynamicIslandStateProjector.buildCompletionSummary(conv)
                val ttlMs = if (failed) 6500L else 5500L
                latestFinished = IslandCompletionBanner(
                    conversationKey = k,
                    engineLabel = conv.summary.key.engine.label,
                    conversationTitle = conv.summary.title.ifBlank { "会话" },
                    failed = failed,
                    summary = summary,
                    elapsedMs = (now - startedAt).coerceAtLeast(0L),
                    expiresAtMs = now + ttlMs,
                )
            }
            if (latestFinished != null && currentlyRunning.isEmpty() && settings.state.value.dynamicIsland.showCompletionToast) {
                completionTimeoutJob?.cancel()
                completionFlow.value = latestFinished
                val delayMs = (latestFinished.expiresAtMs - System.currentTimeMillis()).coerceAtLeast(1000L)
                completionTimeoutJob = scope.launch {
                    delay(delayMs)
                    if (completionFlow.value == latestFinished) {
                        completionFlow.value = null
                    }
                }
            }
        }
    }

    private fun renderCurrent(forceImmediateNotification: Boolean) {
        val cfg = settings.state.value.dynamicIsland
        val caps = capabilitiesFlow.value
        val cur = stateFlow.value
        applyDelivery(cur, cfg, caps, visibilityFlow.value, forceImmediate = forceImmediateNotification)
    }

    private fun buildDeliverySignature(state: DynamicIslandState): String =
        "${state.phase}|${state.chipText}|${state.title}|${state.subtitle}|${state.progressPercent}|${state.pendingRequestCount}|${state.approvalAction?.requestId}"

    private fun cancelNativeNotificationIfShown() {
        throttledNotifyJob?.cancel()
        throttledNotifyJob = null
        if (nativeNotifActive) {
            DynamicIslandNotificationAdapter.cancel(app)
            nativeNotifActive = false
        }
        lastNotifiedSignature = null
        lastNotifiedPhase = IslandPhase.IDLE
    }

    private fun cancelBubbleIfShown() {
        throttledBubbleJob?.cancel()
        throttledBubbleJob = null
        if (bubbleActive) {
            AgentBubbleManager.cancel(app)
            bubbleActive = false
        }
        lastBubbleSignature = null
    }

    private fun hideOverlayIfShown() {
        throttledOverlayJob?.cancel()
        throttledOverlayJob = null
        if (overlayShown) {
            overlay.hide()
            overlayShown = false
        }
        lastOverlaySignature = null
    }

    private fun applyDelivery(
        state: DynamicIslandState,
        config: DynamicIslandConfig,
        caps: DynamicIslandCapabilities,
        visibility: IslandActivityVisibility,
        forceImmediate: Boolean,
    ) {
        if (!config.enabled || !state.isActive) {
            lastUrgentAlertKey = null
            suppressedOverlayTurnTag = null
            cancelNativeNotificationIfShown()
            if (!config.bubblesEnabled || !state.isActive) {
                cancelBubbleIfShown()
            }
            hideOverlayIfShown()
            return
        }

        val sig = buildDeliverySignature(state)
        val urgentKey = if (state.isUrgent) "${state.phase}:${state.approvalAction?.requestId ?: state.title}:${state.pendingRequestCount}" else null
        val alertNow = urgentKey != null && urgentKey != lastUrgentAlertKey
        val phaseChanged = state.phase != lastNotifiedPhase
        val now = System.currentTimeMillis()

        // 0. Android 11+ 系统悬浮气泡：先校验已显示状态与内容签名，再 1500ms 流式节流（阶段/审批/完成 0ms 直通），禁用态零 Binder cancel 抖动
        val shouldShowBubble = visibility.shouldShowBubble(config, state)
        if (shouldShowBubble) {
            val bubbleSig = "$sig|${state.conversationKey?.route}|${state.conversationTitle}"
            if (forceImmediate || !bubbleActive || alertNow || bubbleSig != lastBubbleSignature) {
                val elapsed = now - lastBubbleAtMs
                val immediateBubble = forceImmediate || !bubbleActive || phaseChanged || alertNow || state.isPreview || elapsed >= 1500L
                if (immediateBubble) {
                    throttledBubbleJob?.cancel()
                    throttledBubbleJob = null
                    if (AgentBubbleManager.postOrUpdate(app, state, autoExpand = false)) {
                        bubbleActive = true
                        lastBubbleSignature = bubbleSig
                        lastBubbleAtMs = now
                    }
                } else {
                    throttledBubbleJob?.cancel()
                    val waitMs = (1500L - elapsed).coerceIn(100L, 1500L)
                    throttledBubbleJob = scope.launch {
                        delay(waitMs)
                        val latest = stateFlow.value
                        val latestCfg = settings.state.value.dynamicIsland
                        if (visibilityFlow.value.shouldShowBubble(latestCfg, latest)) {
                            val latestSig = "${buildDeliverySignature(latest)}|${latest.conversationKey?.route}|${latest.conversationTitle}"
                            if (AgentBubbleManager.postOrUpdate(app, latest, autoExpand = false)) {
                                bubbleActive = true
                                lastBubbleSignature = latestSig
                                lastBubbleAtMs = System.currentTimeMillis()
                            }
                        }
                    }
                }
            }
        } else {
            cancelBubbleIfShown()
        }

        // 1. 悬浮灵动岛：同样先签名去重 + 1500ms 流式节流（阶段切换/审批 0ms 直通），降低主线程重绑与系统合成器唤醒
        val turnTag = "${state.conversationKey?.route}:${state.startedAtMs}"
        val suppressed = !state.isUrgent && !state.isPreview && suppressedOverlayTurnTag == turnTag
        val shouldShowOverlay = !suppressed && caps.shouldShowOverlay(config, visibility.anyVisible, state.isPreview)
        if (shouldShowOverlay) {
            val overlaySig = "$sig|${config.overlayOffsetYDp}|${state.stepSummary}|${state.activeTaskCount}"
            if (forceImmediate || !overlayShown || alertNow || overlaySig != lastOverlaySignature) {
                val elapsed = now - lastOverlayAtMs
                val immediateOverlay = forceImmediate || !overlayShown || phaseChanged || alertNow || state.isPreview || elapsed >= 1500L
                if (immediateOverlay) {
                    throttledOverlayJob?.cancel()
                    throttledOverlayJob = null
                    overlay.update(state, config.overlayOffsetYDp, targetDisplayId)
                    overlayShown = true
                    lastOverlaySignature = overlaySig
                    lastOverlayAtMs = now
                } else {
                    throttledOverlayJob?.cancel()
                    val waitMs = (1500L - elapsed).coerceIn(100L, 1500L)
                    throttledOverlayJob = scope.launch {
                        delay(waitMs)
                        val latest = stateFlow.value
                        val latestCfg = settings.state.value.dynamicIsland
                        val latestCaps = capabilitiesFlow.value
                        val latestTurnTag = "${latest.conversationKey?.route}:${latest.startedAtMs}"
                        val latestSuppressed = !latest.isUrgent && !latest.isPreview && suppressedOverlayTurnTag == latestTurnTag
                        if (latest.isActive && latestCfg.enabled && !latestSuppressed && latestCaps.shouldShowOverlay(latestCfg, foregroundFlow.value, latest.isPreview)) {
                            overlay.update(latest, latestCfg.overlayOffsetYDp, targetDisplayId)
                            overlayShown = true
                            lastOverlaySignature = "${buildDeliverySignature(latest)}|${latestCfg.overlayOffsetYDp}|${latest.stepSummary}|${latest.activeTaskCount}"
                            lastOverlayAtMs = System.currentTimeMillis()
                        }
                    }
                }
            }
        } else {
            hideOverlayIfShown()
        }

        // 2. 系统原生灵动岛 / 实时更新通知
        if (!caps.shouldPostNativeNotification(config)) {
            cancelNativeNotificationIfShown()
            return
        }

        if (urgentKey == null) lastUrgentAlertKey = null
        if (!forceImmediate && nativeNotifActive && sig == lastNotifiedSignature && !alertNow) return

        val elapsedSinceLast = now - lastNotifiedAtMs
        val immediate = forceImmediate || !nativeNotifActive || phaseChanged || alertNow || state.isPreview || elapsedSinceLast >= 1500L

        if (immediate) {
            throttledNotifyJob?.cancel()
            throttledNotifyJob = null
            if (alertNow) lastUrgentAlertKey = urgentKey
            lastNotifiedAtMs = now
            lastNotifiedSignature = sig
            lastNotifiedPhase = state.phase
            nativeNotifActive = true
            DynamicIslandNotificationAdapter.post(app, state, caps, alertNow = alertNow)
        } else {
            throttledNotifyJob?.cancel()
            val waitMs = (1500L - elapsedSinceLast).coerceIn(100L, 1500L)
            throttledNotifyJob = scope.launch {
                delay(waitMs)
                val latest = stateFlow.value
                val latestCfg = settings.state.value.dynamicIsland
                val latestCaps = capabilitiesFlow.value
                if (latest.isActive && latestCfg.enabled && latestCaps.shouldPostNativeNotification(latestCfg)) {
                    lastNotifiedAtMs = System.currentTimeMillis()
                    lastNotifiedSignature = buildDeliverySignature(latest)
                    lastNotifiedPhase = latest.phase
                    nativeNotifActive = true
                    DynamicIslandNotificationAdapter.post(app, latest, latestCaps, alertNow = false)
                }
            }
        }
    }

    private data class SnapshotInputs(
        val conversations: Map<ConversationKey, ConversationState>,
        val requests: List<PendingRequest>,
        val config: DynamicIslandConfig,
        val capabilities: DynamicIslandCapabilities,
        val visibility: IslandActivityVisibility,
        val preview: DynamicIslandState?,
        val completion: IslandCompletionBanner?,
        val activeKey: ConversationKey?,
    )
}
