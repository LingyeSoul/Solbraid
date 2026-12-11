package com.galiais.agent.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.util.Log
import com.galiais.agent.MainActivity
import com.galiais.agent.VmRuntimeService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal class TurnFailedAfterDeliveryException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

data class CreateOptions(
    /** null 表示使用该引擎在设置中配置的默认服务商；传 "" 表示强制使用官方内置服务商；其他值指向 CustomProvider.id。 */
    val providerId: String? = null,
    val model: String? = null,
    /** 可选：覆盖新建会话的默认推理强度（用于子代理继承父会话或用户显式覆盖）。 */
    val effort: String? = null,
    /** 可选：覆盖新建会话的权限/审批模式（Codex 为 approvalPolicy，Claude / Antigravity 为 permissionMode）。 */
    val permissionMode: String? = null,
    /** 外部 ACP Agent 的完全访问开关；不改变其 build/plan 会话模式。 */
    val bypassPermissions: Boolean = false,
    /** 可选：Codex 审批审校者（user / auto_review）。 */
    val approvalsReviewer: String? = null,
    /** 可选：Codex / Claude 推理摘要显示档位。 */
    val reasoningSummary: String? = null,
    /** 可选：Codex 服务档位（serviceTier）。 */
    val serviceTier: String? = null,
    /** 可选：Claude Fast Mode。 */
    val fastMode: Boolean? = null,
    val collaborationMode: String? = null,
    val webSearch: String? = null,
    /** 子代理已解析完整配置：null 也应保留，不能再次回落到全局模型选项。 */
    val inheritConfiguration: Boolean = false,
    val parent: ConversationKey? = null,
    val parentKind: ConversationParentKind? = null,
    /** 子会话不再注册委派工具，避免两个引擎互相递归委派。 */
    val allowDelegation: Boolean = true,
    /** 可选：Codex 沙箱策略（如总控规划/审校使用 "read-only"）。 */
    val sandboxMode: String? = null,
)

/** 单个官方引擎的协议适配器。所有方法都在主线程调用，状态只通过仓库修改。 */
interface EngineAdapter {
    val kind: EngineKind
    suspend fun list(): List<ConversationSummary>
    suspend fun load(key: ConversationKey)
    suspend fun loadEarlier(key: ConversationKey, cursor: String): ConversationHistoryPage
    suspend fun create(cwd: String, options: CreateOptions): ConversationKey
    suspend fun send(key: ConversationKey, text: String, attachments: List<ImageAttachment> = emptyList())
    suspend fun runTask(key: ConversationKey, text: String): String
    suspend fun interrupt(key: ConversationKey)
    suspend fun rename(key: ConversationKey, title: String)
    suspend fun delete(key: ConversationKey)
    suspend fun compact(key: ConversationKey)
    suspend fun fork(key: ConversationKey): ConversationKey? = null
    suspend fun startReview(key: ConversationKey, instructions: String? = null)
    suspend fun commands(key: ConversationKey): List<SlashCommand> = emptyList()
    suspend fun models(key: ConversationKey?): List<ModelOption>
    suspend fun setProvider(key: ConversationKey, providerId: String?, model: String?): ConversationKey
    suspend fun setModel(key: ConversationKey, model: String?)
    suspend fun setEffort(key: ConversationKey, effort: String?)
    suspend fun setBypassPermissions(key: ConversationKey, enabled: Boolean) {}
    fun onEvent(event: EngineEvent)
    fun resolve(request: PendingRequest, decision: Decision)
    fun reset()
}

/**
 * 两个引擎共用的会话仓库：统一列表、时间线、待处理请求都在这里，界面只订阅 StateFlow。
 * 只在主线程修改，避免锁。
 */
class ConversationRepository(val runtime: RuntimeClient, val settings: AppSettings) {
    internal val messageImages = MessageImageStore(java.io.File(runtime.app.filesDir, "conversation-images"))
    private val executionPlans = ExecutionPlanStore(java.io.File(runtime.app.filesDir, "execution-plans"))
    private val executionPlanWrites = kotlinx.coroutines.sync.Mutex()
    internal val snapshotCache = ConversationSnapshotCache(java.io.File(runtime.app.filesDir, "conversation-snapshots"))
    private val snapshotSaveJobs = mutableMapOf<ConversationKey, Job>()

    internal suspend fun retainSentImages(key: ConversationKey, id: String, text: String, attachments: List<ImageAttachment>): TimelineItem.UserMessage =
        withContext(Dispatchers.IO) {
            messageImages.retain(key, TimelineItem.UserMessage(id, text, attachments.size, images = attachments.map { it.messageImage() }))
        }

    internal suspend fun loadMessageImageAttachments(key: ConversationKey, message: TimelineItem.UserMessage): RestoredImageAttachments =
        withContext(Dispatchers.IO) { messageImages.loadAttachments(key, message) }

    internal suspend fun copyMappedConversationMetadata(source: ConversationKey, target: ConversationKey, idMap: Map<String, String>) {
        if (idMap.isEmpty()) return
        withContext(Dispatchers.IO) {
            messageImages.copyMappedConversationImages(source, target, idMap)
            executionPlans.copyMappedPlans(source, target, idMap)
        }
    }

    internal fun invalidateSnapshot(key: ConversationKey) {
        snapshotSaveJobs.remove(key)?.cancel()
        scope.launch(Dispatchers.IO) { snapshotCache.delete(key) }
    }

    internal fun restoreMessageMetadata(key: ConversationKey, item: TimelineItem): TimelineItem =
        if (item is TimelineItem.UserMessage) executionPlans.restore(key, messageImages.retain(key, item)) else item

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val conversationsFlow = MutableStateFlow<Map<ConversationKey, ConversationState>>(emptyMap())
    val conversations: StateFlow<Map<ConversationKey, ConversationState>> = conversationsFlow.asStateFlow()
    private val anyAgentRunningFlow = MutableStateFlow(false)
    /** 任一会话正在执行回合或存在待处理交互审批时为 true，供自更新延迟安装判断空闲时机。 */
    val anyAgentRunning: StateFlow<Boolean> = anyAgentRunningFlow.asStateFlow()
    private val summariesFlow = MutableStateFlow<List<ConversationSummary>>(emptyList())
    val summaries: StateFlow<List<ConversationSummary>> = summariesFlow.asStateFlow()
    private val loadingJobs = mutableMapOf<ConversationKey, Job>()
    private val loadedOrder = LinkedHashSet<ConversationKey>()
    @Volatile private var activeConversationKey: ConversationKey? = null
    @Volatile private var externalApprovalNotificationHandler: (() -> Boolean)? = null
    @Volatile private var activeConversationObserver: ((ConversationKey?) -> Unit)? = null
    private val pendingOpenConversationFlow = MutableStateFlow<ConversationKey?>(null)
    /** 从灵动岛或系统通知深链点击打开指定会话时触发的一次性导航请求。 */
    val pendingOpenConversation: StateFlow<ConversationKey?> = pendingOpenConversationFlow.asStateFlow()
    private val pendingProviderImportFlow = MutableStateFlow<ParsedProviderDraft?>(null)
    /** 从 solbraid://provider/import 深链触发的一次性导入确认请求（绝不静默保存）。 */
    val pendingProviderImport: StateFlow<ParsedProviderDraft?> = pendingProviderImportFlow.asStateFlow()

    fun requestImportProviderDraft(draft: ParsedProviderDraft) {
        pendingProviderImportFlow.value = draft
    }

    fun consumePendingProviderImport(draft: ParsedProviderDraft? = null) {
        if (draft == null || pendingProviderImportFlow.value == draft) {
            pendingProviderImportFlow.value = null
        }
    }

    /**
     * 由 DynamicIslandCoordinator 在初始化完成后反向挂载回调，严格保持
     * `ConversationRepository -> (无反向依赖)` 与 `DynamicIslandCoordinator -> ConversationRepository` 的单向 DAG，
     * 彻底杜绝冷启动时 `conversations <-> dynamicIsland` 惰性重入导致的双仓库僵尸实例。
     */
    internal fun attachDynamicIslandHooks(
        handlesApprovalNotifications: () -> Boolean,
        onActiveConversationChanged: (ConversationKey?) -> Unit,
    ) {
        externalApprovalNotificationHandler = handlesApprovalNotifications
        activeConversationObserver = onActiveConversationChanged
        onActiveConversationChanged(activeConversationKey)
        syncApprovalNotification(requestsFlow.value)
    }

    fun requestOpenConversation(key: ConversationKey) {
        pendingOpenConversationFlow.value = key
    }

    fun consumePendingOpenConversation(key: ConversationKey) {
        if (pendingOpenConversationFlow.value == key) pendingOpenConversationFlow.value = null
    }

    /** 将短链前缀（如 `sb://s/agy/df39370c`）解析为本地已知完整 ConversationKey；无匹配时保留原 Key。 */
    fun resolveSessionLinkTarget(target: ConversationKey): ConversationKey {
        if (conversationsFlow.value.containsKey(target)) return target
        summariesFlow.value.firstOrNull { it.key == target }?.let { return it.key }
        val prefix = target.id.trim().lowercase()
        if (prefix.length < 6) return target
        val fromSummary = summariesFlow.value
            .filter { it.key.engine == target.engine && it.key.id.lowercase().startsWith(prefix) }
            .maxByOrNull { it.updatedAt }
        if (fromSummary != null) return fromSummary.key
        val fromState = conversationsFlow.value.keys.firstOrNull {
            it.engine == target.engine && it.id.lowercase().startsWith(prefix)
        }
        return fromState ?: target
    }

    /** 查找被引用会话的标题（支持短链前缀匹配），供消息气泡内的精简会话芯片显示。 */
    fun findSessionTitleForLink(target: ConversationKey): String? {
        val resolved = resolveSessionLinkTarget(target)
        val fromState = conversationsFlow.value[resolved]?.summary?.title?.takeIf { it.isNotBlank() }
        if (fromState != null) return fromState
        return summariesFlow.value.firstOrNull { it.key == resolved }?.title?.takeIf { it.isNotBlank() }
    }

    private fun refreshAnyAgentRunning() {
        anyAgentRunningFlow.value =
            conversationsFlow.value.values.any { it.running } || requestsFlow.value.isNotEmpty()
    }

    private fun publishConversations(next: Map<ConversationKey, ConversationState>, syncSummaryList: Boolean = true) {
        conversationsFlow.value = next
        if (syncSummaryList) {
            refreshAnyAgentRunning()
            val sorted = next.values.map { it.summary.copy(running = it.running) }.sortedByDescending { it.updatedAt }
            if (sorted != summariesFlow.value) summariesFlow.value = sorted
        }
    }

    fun setActiveConversation(key: ConversationKey) {
        activeConversationKey = key
        loadedOrder.remove(key)
        loadedOrder.add(key)
        activeConversationObserver?.invoke(key)
    }

    fun clearActiveConversation(key: ConversationKey) {
        if (activeConversationKey == key) {
            activeConversationKey = null
            activeConversationObserver?.invoke(null)
        }
    }

    private fun recordLoadedAndEvictIfNeeded(key: ConversationKey) {
        loadedOrder.remove(key)
        loadedOrder.add(key)
        val maxInRam = 6
        if (loadedOrder.size <= maxInRam) return
        val current = conversationsFlow.value
        val toEvict = loadedOrder.filter { k ->
            val state = current[k]
            k != key && k != activeConversationKey && state?.loaded == true && !state.running && !state.reverting && !delegation.keepsLoaded(k)
        }.take((loadedOrder.size - maxInRam).coerceAtLeast(0))
        if (toEvict.isEmpty()) return
        val next = current.toMutableMap()
        var evictedAny = false
        for (k in toEvict) {
            val st = next[k] ?: continue
            loadingJobs.remove(k)?.cancel()
            next[k] = st.copy(items = emptyList(), turnDurations = emptyMap(), loaded = false,
                historyCursor = null, loadingEarlier = false, historyError = null)
            loadedOrder.remove(k)
            evictedAny = true
        }
        if (evictedAny) publishConversations(next, syncSummaryList = false)
    }
    private val requestsFlow = MutableStateFlow<List<PendingRequest>>(emptyList())
    val requests: StateFlow<List<PendingRequest>> = requestsFlow.asStateFlow()
    private val messageFlow = MutableSharedFlow<String>(
        extraBufferCapacity = 8,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    /** 一次性提示（错误、操作结果），界面用 Snackbar 展示。 */
    val messages = messageFlow.asSharedFlow()
    private val loadingFlow = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = loadingFlow.asStateFlow()
    private val initialSyncDoneFlow = MutableStateFlow(false)
    /** 运行环境就绪后是否已完成至少一次会话列表拉取（用于避免空态欢迎页一闪而过）。 */
    val initialSyncDone: StateFlow<Boolean> = initialSyncDoneFlow.asStateFlow()
    private val arenaGroupsFlow = MutableStateFlow<Map<String, List<ConversationKey>>>(emptyMap())
    val arenaGroups: StateFlow<Map<String, List<ConversationKey>>> = arenaGroupsFlow.asStateFlow()

    internal fun replaceGroupMember(source: ConversationKey, next: ConversationKey) {
        arenaGroupsFlow.value = arenaGroupsFlow.value.mapValues { (_, members) ->
            if (source !in members) members else members.map { if (it == source) next else it }
        }
    }

    val codex = CodexEngine(this)
    val claude = ClaudeEngine(this)
    private val clonedNativeAdapters = mutableMapOf<String, EngineAdapter>()
    val hub = AgentHubController(this)
    val delegation = DelegationCoordinator(this)
    val extensions = ExtensionRepository(runtime, settings, ::notify) { codex.reloadMcpServers() }
    val envSsh = EnvSshRepository(runtime, settings, ::notify, ::nativeCliOptions) { codex.reloadMcpServers() }
    val cliUpdates = CliUpdateRepository(this)
    val superAgent = SuperAgentCoordinator(this, runtime, settings)
    private var wasReady = false
    private var lastReadyMode: String? = null
    private var startupSyncJob: Job? = null
    private var refreshJob: Job? = null
    private val providerSyncMutex = kotlinx.coroutines.sync.Mutex()
    private var syncedProvidersFingerprint: String? = null
    private val recoveryReloadKeys = mutableMapOf<String, Set<ConversationKey>>()

    fun adapter(kind: EngineKind): EngineAdapter = when (kind.id) {
        "codex" -> codex
        "claude" -> claude
        else -> {
            if (AgentCatalog.isClonedProfile(kind.id)) {
                when (AgentCatalog.baseEngineOf(kind.id)) {
                    "codex" -> clonedNativeAdapters.getOrPut(kind.id) { CodexEngine(this, kind) }
                    "claude" -> clonedNativeAdapters.getOrPut(kind.id) { ClaudeEngine(this, kind) }
                    else -> hub.adapterFor(kind)
                }
            } else {
                hub.adapterFor(kind)
            }
        }
    }

    fun codexFor(kind: EngineKind): CodexEngine =
        if (kind.isCodexFamily) (adapter(kind) as? CodexEngine ?: codex) else codex

    fun claudeFor(kind: EngineKind): ClaudeEngine =
        if (kind.isClaudeFamily) (adapter(kind) as? ClaudeEngine ?: claude) else claude

    /** 彻底清理某个已删除克隆 Agent 在 Android 侧的全部内存与本地磁盘缓存（零残留）。 */
    fun purgeEngineLocalCaches(engineId: String) {
        clonedNativeAdapters.remove(engineId)?.reset()
        val toRemove = conversationsFlow.value.filterKeys { it.engine.id == engineId }
        if (toRemove.isNotEmpty()) {
            val next = conversationsFlow.value.filterKeys { it.engine.id != engineId }
            toRemove.keys.forEach { k ->
                loadingJobs.remove(k)?.cancel()
                loadedOrder.remove(k)
                snapshotSaveJobs.remove(k)?.cancel()
                settings.removeConversationLinuxEnvId(k.route)
            }
            publishConversations(next)
            val keys = toRemove.keys.toList()
            val imgMap = toRemove.mapValues { (_, st) -> st.items.filterIsInstance<TimelineItem.UserMessage>().map { it.id } }
            scope.launch(Dispatchers.IO) {
                snapshotCache.purgeEngine(engineId)
                executionPlans.deleteAll(keys)
                imgMap.forEach { (k, ids) -> messageImages.deleteConversationImages(k, ids) }
            }
        } else {
            scope.launch(Dispatchers.IO) { snapshotCache.purgeEngine(engineId) }
        }
    }

    init {
        AgentCatalog.setClonedProfiles(settings.state.value.agentProfiles)
        scope.launch {
            settings.state.map { it.agentProfiles }.distinctUntilChanged().collect { profiles ->
                AgentCatalog.setClonedProfiles(profiles)
            }
        }
        scope.launch {
            runtime.events.collect { event ->
                try {
                    if (event.method in setOf("galiais/daemonRestarting", "galiais/daemonRecovered")) handleDaemonRecovery(event)
                    else adapter(event.engine).onEvent(event)
                }
                catch (error: Exception) { Log.e("GALIAIS", "处理 ${event.engine.label} 事件失败：${event.method}", error); notify("处理引擎事件失败：${error.message}") }
            }
        }
        scope.launch {
            runtime.snapshot.collect { snapshot ->
                if (snapshot.ready && !wasReady) {
                    wasReady = true
                    if (lastReadyMode != null && lastReadyMode != snapshot.mode) {
                        loadingJobs.values.forEach { it.cancel() }; loadingJobs.clear(); loadedOrder.clear()
                        publishConversations(emptyMap())
                        arenaGroupsFlow.value = emptyMap()
                        requestsFlow.value = emptyList()
                    }
                    lastReadyMode = snapshot.mode
                    loadingFlow.value = true
                    initialSyncDoneFlow.value = false
                    startupSyncJob?.cancel()
                    startupSyncJob = scope.launch {
                        try {
                            if (!runtime.isServiceReady) return@launch
                            try { syncProviderConfigurations() }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) {
                                Log.w("GALIAIS", "同步自定义服务商失败", error)
                                if (runtime.isServiceReady) notify("同步自定义服务商失败：${error.message}")
                            }
                            if (!runtime.isServiceReady) return@launch
                            try { hub.configureAndProbe() }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) {
                                Log.w("GALIAIS", "同步 Agent Hub 失败", error)
                                if (runtime.isServiceReady) notify("外部 Agent 配置失败：${error.message}")
                            }
                            if (!runtime.isServiceReady) return@launch
                            try { envSsh.syncAllOnReady() }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) { Log.w("GALIAIS", "同步环境与 SSH 失败", error) }
                            if (!runtime.isServiceReady) return@launch
                            try { extensions.syncNow() }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) {
                                Log.w("GALIAIS", "同步扩展中心失败", error)
                                if (runtime.isServiceReady) notify("扩展同步失败：${error.message}")
                            }
                            if (!runtime.isServiceReady) return@launch
                            try { extensions.refreshHostPlugins() }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) { Log.w("GALIAIS", "拉取 Host 插件快照失败", error) }
                            try { syncSelfBuildConfigNow() }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) { Log.w("GALIAIS", "同步本机自迭代配置失败", error) }
                            try { superAgent.loadPersisted() }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) { Log.w("GALIAIS", "恢复工单失败", error) }
                            try { cliUpdates.refresh() }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) { Log.w("GALIAIS", "读取 Agent 版本状态失败", error) }
                            if (runtime.isServiceReady) refresh().join()
                        } finally {
                            initialSyncDoneFlow.value = true
                            loadingFlow.value = false
                        }
                    }
                }
                else if (!snapshot.ready && wasReady && snapshot.state !in setOf("connecting", "backing-up")) {
                    wasReady = false
                    startupSyncJob?.cancel(); startupSyncJob = null
                    refreshJob?.cancel(); refreshJob = null
                    loadingFlow.value = false
                    initialSyncDoneFlow.value = false
                    deltaFlushJob?.cancel(); flushAllStreamingDeltas()
                    syncedProvidersFingerprint = null
                    recoveryReloadKeys.clear()
                    delegation.reset(); superAgent.resetActiveJobs(); envSsh.resetRuntimeState(); cliUpdates.disconnected(); codex.reset(); claude.reset(); clonedNativeAdapters.values.forEach { it.reset() }; hub.reset()
                    requestsFlow.value = emptyList()
                    val modeChanged = lastReadyMode != null && settings.state.value.effectiveRuntimeMode != lastReadyMode
                    if (modeChanged) {
                        loadingJobs.values.forEach { it.cancel() }; loadingJobs.clear(); loadedOrder.clear()
                        publishConversations(emptyMap())
                        arenaGroupsFlow.value = emptyMap()
                    } else {
                        loadingJobs.values.forEach { it.cancel() }; loadingJobs.clear(); loadedOrder.clear()
                        publishConversations(conversationsFlow.value.mapValues {
                            it.value.copy(running = false, activeTurnId = null, loaded = false,
                                items = it.value.items.map { item -> item.finishStreaming(System.currentTimeMillis()) },
                                historyCursor = null, loadingEarlier = false, historyError = null)
                        })
                    }
                }
            }
        }
        scope.launch {
            requestsFlow.collect { list ->
                refreshAnyAgentRunning()
                syncApprovalNotification(list)
            }
        }
        scope.launch {
            // 仅在存在真正执行/推理中的活跃回合（排除正在阻塞等待用户审批/提问的会话）时持有 CPU 唤醒锁，
            // 避免审批长等待、空开终端或空闲 SSH 隧道长时间阻止设备深睡；同时监听 runtime.ready 变迁确保重连时同步锁状态。
            kotlinx.coroutines.flow.combine(
                conversationsFlow,
                requestsFlow.map { reqs -> reqs.map { it.conversation }.toSet() }.distinctUntilChanged(),
                runtime.snapshot.map { it.ready }.distinctUntilChanged(),
            ) { all, awaitingKeys, ready ->
                val anyExecutingTurn = all.values.any { state -> state.running && state.summary.key !in awaitingKeys }
                anyExecutingTurn to ready
            }
                .distinctUntilChanged()
                .collect { (anyTurn, ready) ->
                    if (ready) runtime.setActiveTurnRunning(anyTurn)
                    else if (!anyTurn) runtime.setActiveTurnRunning(false)
                }
        }
    }

    fun resolveFromNotification(engineId: String, reqIdStr: String, allow: Boolean) {
        val target = requestsFlow.value.firstOrNull { it.engine.id == engineId && it.requestId.toString() == reqIdStr } ?: return
        resolve(target, if (allow) Decision.Allow else Decision.Deny("通知栏拒绝"))
    }

    private fun syncApprovalNotification(list: List<PendingRequest>) {
        val ctx = runtime.app
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        // 当灵动岛开启并接管审批/提问提醒时，避免同时弹出重复的旧版审批通知（通过已注入的回调查询，绝不反向触达 Application lazy）。
        val handledByIsland = externalApprovalNotificationHandler?.invoke() == true
        if (handledByIsland) {
            nm.cancel(VmRuntimeService.APPROVAL_NOTIFICATION)
            return
        }
        val first = list.firstOrNull()
        if (first == null) {
            nm.cancel(VmRuntimeService.APPROVAL_NOTIFICATION)
            return
        }
        nm.createNotificationChannel(
            NotificationChannel(VmRuntimeService.APPROVAL_CHANNEL, "Agent 操作审批", NotificationManager.IMPORTANCE_HIGH),
        )
        val openApp = PendingIntent.getActivity(
            ctx, 30,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val detail = when (first) {
            is PendingRequest.CommandApproval -> first.command
            is PendingRequest.FileApproval -> first.changes.joinToString("，") { it.path.substringAfterLast('/') }
            is PendingRequest.ToolApproval -> first.toolName
            is PendingRequest.Delegation -> first.task.take(120)
            is PendingRequest.UserInput -> first.questions.firstOrNull()?.text ?: "点击进入应用回答"
            is PendingRequest.Elicitation -> first.message.take(120)
            is PendingRequest.PermissionGrant -> first.reason ?: "请求额外权限"
        }
        val builder = Notification.Builder(ctx, VmRuntimeService.APPROVAL_CHANNEL)
            .setSmallIcon(com.galiais.agent.R.drawable.ic_notif_approval)
            .setContentTitle("${first.engine.label} · ${first.title}" + if (list.size > 1) "（共 ${list.size} 项）" else "")
            .setContentText(detail)
            .setStyle(Notification.BigTextStyle().bigText(detail))
            .setContentIntent(openApp)
            .setAutoCancel(false)

        if (first !is PendingRequest.UserInput && first !is PendingRequest.Elicitation) {
            val reqKey = first.requestId.toString()
            val approvePi = PendingIntent.getBroadcast(
                ctx, 31,
                Intent(ctx, com.galiais.agent.VmRuntimeActionReceiver::class.java).setAction(VmRuntimeService.APPROVE_REQ)
                    .putExtra(VmRuntimeService.EXTRA_ENGINE, first.engine.id)
                    .putExtra(VmRuntimeService.EXTRA_REQ_ID, reqKey),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val denyPi = PendingIntent.getBroadcast(
                ctx, 32,
                Intent(ctx, com.galiais.agent.VmRuntimeActionReceiver::class.java).setAction(VmRuntimeService.DENY_REQ)
                    .putExtra(VmRuntimeService.EXTRA_ENGINE, first.engine.id)
                    .putExtra(VmRuntimeService.EXTRA_REQ_ID, reqKey),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            if (first !is PendingRequest.ToolApproval || first.engine.id in setOf("codex", "claude") || first.permissionOptions.any { it.kind == "allow_once" }) {
                builder.addAction(Notification.Action.Builder(null, "允许本次", approvePi).build())
            }
            builder.addAction(Notification.Action.Builder(null, "拒绝", denyPi).build())
        }
        nm.notify(VmRuntimeService.APPROVAL_NOTIFICATION, builder.build())
    }

    fun notify(text: String) { messageFlow.tryEmit(text) }

    fun syncAgentsToHub() = launchOperation("同步 Agent 目录失败") {
        hub.configureAndProbe()
    }

    private fun mergeListedSummary(listed: ConversationSummary, previous: ConversationState?, current: ConversationState?): ConversationState {
        if (current == null) return initialState(listed).copy(running = listed.running)
        val title = if (current.summary.title != previous?.summary?.title) current.summary.title else listed.title
        val resolvedParent = listed.parent ?: current.summary.parent
        val resolvedParentKind = if (resolvedParent == null) null else current.summary.parentKind ?: listed.parentKind
        return current.copy(summary = listed.copy(title = title, parent = resolvedParent, parentKind = resolvedParentKind))
    }

    /** 重新拉取内置与已安装外部 Agent 的会话列表；已打开会话的时间线保留。 */
    fun refresh(): Job {
        refreshJob?.cancel()
        val job = scope.launch {
            if (!runtime.snapshot.value.ready || !runtime.isServiceReady) return@launch
            loadingFlow.value = true
            try {
                // Codex 不随 APK 打包；未安装时跳过其通道，避免每次刷新都产生连接错误。
                val codexAvailable = cliUpdates.states.value["codex"]?.installedVersion?.isNotBlank() != false
                val cloneEngines = settings.state.value.agentProfiles
                    .filter { it.baseEngineId == "claude" || (it.baseEngineId == "codex" && codexAvailable) }
                    .map { adapter(EngineKind.of(it.id)) }
                val nativeEngines = buildList {
                    if (codexAvailable) add(codex)
                    add(claude)
                    addAll(cloneEngines)
                }
                val nativeEngineIds = nativeEngines.mapTo(HashSet()) { it.kind.id }
                for (engine in nativeEngines) {
                    if (!runtime.snapshot.value.ready || !runtime.isServiceReady) return@launch
                    val previous = conversationsFlow.value
                    val listed = try {
                        engine.list()
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        // 运行环境正在停止、重启或切换模式时，静默放弃在途刷新，避免弹出过期的“引擎尚未连接”提示
                        if (!runtime.snapshot.value.ready || !runtime.isServiceReady) return@launch
                        notify("${engine.kind.label} 会话列表读取失败：${error.message}")
                        continue
                    }
                    val current = conversationsFlow.value
                    val listedKeys = listed.mapTo(HashSet()) { it.key }
                    val merged = current.filterKeys { it.engine != engine.kind || it !in previous || it in listedKeys }.toMutableMap()
                    for (summary in listed) {
                        if (summary.key in previous && summary.key !in current) continue
                        val existing = merged[summary.key]
                        merged[summary.key] = mergeListedSummary(summary, previous[summary.key], existing)
                    }
                    publishConversations(merged)
                }
                if (runtime.snapshot.value.ready && runtime.isServiceReady && runtime.hubAvailable) {
                    val previous = conversationsFlow.value
                    val hubListed = try { hub.listAllSessions() }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (e: Exception) { notify("读取外部 Agent 会话列表失败：${e.message}"); null }
                    if (hubListed != null) {
                        if (hubListed.unreadableCount > 0) notify("有 ${hubListed.unreadableCount} 个会话文件无法读取")
                        val keepKeys = hubListed.sessions.mapTo(HashSet()) { it.key }
                        val current = conversationsFlow.value
                        val merged = current.filterKeys { k ->
                            hubListed.unreadableCount > 0 || k.engine.id in nativeEngineIds || k !in previous || k in keepKeys
                        }.toMutableMap()
                        for (summary in hubListed.sessions) {
                            if (summary.key in previous && summary.key !in current) continue
                            val existing = merged[summary.key]
                            merged[summary.key] = mergeListedSummary(summary, previous[summary.key], existing)
                        }
                        publishConversations(merged)
                    }
                }
            } finally {
                loadingFlow.value = false
                if (runtime.snapshot.value.ready) initialSyncDoneFlow.value = true
            }
        }
        refreshJob = job
        return job
    }

    fun state(key: ConversationKey): ConversationState? = conversationsFlow.value[key]

    /** 单会话精准观察流：避免其他后台或并行对比会话的流式刷新触发当前聊天页无效重组。 */
    fun observeConversation(key: ConversationKey): Flow<ConversationState?> =
        conversationsFlow.map { it[key] }.distinctUntilChanged()

    /** 单会话审批请求观察流：避免无关会话的审批变动触发当前聊天页重组。 */
    fun observeRequests(key: ConversationKey): Flow<List<PendingRequest>> =
        requests.map { list -> list.filter { it.conversation == key } }.distinctUntilChanged()

    private enum class StreamDeltaKind { AGENT_TEXT, REASONING_TEXT, REASONING_PART, PLAN_TEXT, COMMAND_OUTPUT }
    private data class StreamDeltaBucket(
        val itemId: String,
        val kind: StreamDeltaKind,
        val summaryIndex: Int = 0,
        val buffer: StringBuilder = StringBuilder(),
        val create: () -> TimelineItem?,
    )
    private val pendingDeltas = linkedMapOf<ConversationKey, LinkedHashMap<String, StreamDeltaBucket>>()
    private var deltaFlushJob: Job? = null
    private val lastFlushAtMs = hashMapOf<ConversationKey, Long>()

    /**
     * 流式增量合帧缓冲（首包 0ms 直通 + 稳态 24ms / ~42Hz 合帧）：
     * - 新消息首包或静默超过 64ms 后的首个增量立即提交，消除首字等待感；
     * - 稳态每 24ms 合并高频 SSE 碎片，减少 Conversation Map / Timeline List 复制，并配合展示层 VSync 流速缓动实现 120Hz 顺滑输出；
     * - 任意结构化事件（tool_call / completed / update / upsert）到来前会自动同步 flush，保证 100% 顺序一致。
     */
    fun appendStreamingDelta(
        key: ConversationKey,
        itemId: String,
        delta: String,
        kind: String,
        summaryIndex: Int = 0,
        create: () -> TimelineItem?,
    ) {
        if (delta.isEmpty()) return
        val mappedKind = when (kind) {
            "agent" -> StreamDeltaKind.AGENT_TEXT
            "reasoning" -> StreamDeltaKind.REASONING_TEXT
            "reasoning_part" -> StreamDeltaKind.REASONING_PART
            "plan" -> StreamDeltaKind.PLAN_TEXT
            "command_output" -> StreamDeltaKind.COMMAND_OUTPUT
            else -> return
        }
        val byItem = pendingDeltas.getOrPut(key) { linkedMapOf() }
        val bucketKey = if (mappedKind == StreamDeltaKind.REASONING_PART) "$itemId#$summaryIndex" else "$itemId:${mappedKind.ordinal}"
        val isNewBucket = !byItem.containsKey(bucketKey)
        val bucket = byItem.getOrPut(bucketKey) { StreamDeltaBucket(itemId, mappedKind, summaryIndex, StringBuilder(), create) }
        bucket.buffer.append(delta)
        val now = System.currentTimeMillis()
        val lastFlush = lastFlushAtMs[key] ?: 0L
        // 首字直通（静默超过 80ms 且刚开启新缓冲）或单次缓冲超过 2KB 时立即提交，其余按 50ms（~20fps）合批，避免流式高频重组拖慢滑入与滚动
        if (bucket.buffer.length >= 2048 || (isNewBucket && (now - lastFlush) >= 80L)) {
            flushStreamingDeltas(key)
            return
        }
        if (deltaFlushJob?.isActive != true) {
            deltaFlushJob = scope.launch {
                delay(50L)
                flushAllStreamingDeltas()
            }
        }
    }

    fun flushAllStreamingDeltas() {
        if (pendingDeltas.isEmpty()) return
        val keys = pendingDeltas.keys.toList()
        for (k in keys) flushStreamingDeltas(k)
    }

    fun flushStreamingDeltas(key: ConversationKey) {
        val buckets = pendingDeltas.remove(key) ?: return
        if (buckets.isEmpty()) return
        lastFlushAtMs[key] = System.currentTimeMillis()
        val current = conversationsFlow.value
        val existing = current[key] ?: initialState(ConversationSummary(key, "新会话", "", null, System.currentTimeMillis()))
        val items = existing.items.toMutableList()
        var changed = false
        for (b in buckets.values) {
            val chunk = b.buffer.toString()
            if (chunk.isEmpty()) continue
            // 活跃流式条目几乎总是位于列表尾部，逆序查找将长会话 O(N) 扫描降为 O(1)
            val idx = items.indexOfLast { it.id == b.itemId }
            val base = if (idx >= 0) items[idx] else (b.create() ?: continue)
            val next = when (b.kind) {
                StreamDeltaKind.AGENT_TEXT, StreamDeltaKind.REASONING_TEXT -> base.appendStreamingText(chunk)
                StreamDeltaKind.REASONING_PART -> base.appendStreamingText(chunk, b.summaryIndex)
                StreamDeltaKind.PLAN_TEXT -> if (base is TimelineItem.Plan) {
                    val nextText = base.text + chunk
                    base.copy(text = nextText, title = extractPlanTitle(nextText, base.filePath))
                } else base
                StreamDeltaKind.COMMAND_OUTPUT -> if (base is TimelineItem.CommandRun) base.copy(output = (base.output + chunk).takeLast(200_000)) else base
            }
            val settled = if (existing.running) next else next.finishStreaming(System.currentTimeMillis())
            if (idx >= 0) items[idx] = settled else items.add(settled)
            changed = true
        }
        if (changed) {
            // 流式增量绝不触碰 summariesFlow，杜绝后台会话列表重排与重组
            publishConversations(current + (key to existing.copy(items = items)), syncSummaryList = false)
        }
    }

    private fun initialState(summary: ConversationSummary): ConversationState {
        val state = ConversationState(summary)
        return settings.conversationOptions(summary.key)?.applyTo(state) ?: state
    }

    fun persistOptions(key: ConversationKey) {
        state(key)?.let { settings.saveConversationOptions(key, ConversationOptions.from(it)) }
    }

    fun update(key: ConversationKey, restoringHistory: Boolean = false, block: (ConversationState) -> ConversationState) {
        flushStreamingDeltas(key)
        val current = conversationsFlow.value
        val existing = current[key] ?: initialState(ConversationSummary(key, "新会话", "", null, System.currentTimeMillis()))
        var next = block(existing)
        if (existing.running && !next.running) {
            val endedAt = System.currentTimeMillis()
            next = next.copy(items = next.items.map { it.finishStreaming(endedAt) })
        }
        val finalized = next.finalizeExecutionPlan(existing, restoringHistory)
        if (finalized.items !== existing.items) {
            val message = finalized.items.lastOrNull { it is TimelineItem.UserMessage } as? TimelineItem.UserMessage
            val previousMessage = if (message?.executionPlan != null)
                existing.items.lastOrNull { it is TimelineItem.UserMessage } as? TimelineItem.UserMessage else null
            // A provider may acknowledge the final message ID after the turn has ended.
            if (message?.executionPlan != null &&
                (message.id != previousMessage?.id || message.executionPlan != previousMessage.executionPlan)) scope.launch {
                executionPlanWrites.withLock {
                    try { withContext(Dispatchers.IO) { executionPlans.save(key, message) } }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (error: Exception) { Log.w("GALIAIS", "Unable to retain execution progress", error) }
                }
            }
        }
        next = finalized
        if (next === existing) return
        val summaryChanged = existing.summary != next.summary || existing.running != next.running || !current.containsKey(key)
        publishConversations(current + (key to next), syncSummaryList = summaryChanged)
        if (next.loaded && !existing.loaded) recordLoadedAndEvictIfNeeded(key)
        // 指纹防抖持久化：仅在空闲且有已加载消息时异步分块落盘；若回退至空会话则同步清理旧快照，避免重开闪出已撤销消息
        if (next.loaded && !next.running) {
            if (next.items.isNotEmpty() && (next.items !== existing.items || existing.running || !existing.loaded)) {
                scheduleSnapshotSave(key, next)
            } else if (next.items.isEmpty() && existing.items.isNotEmpty()) {
                invalidateSnapshot(key)
            }
        }
    }

    private fun scheduleSnapshotSave(key: ConversationKey, snapshotState: ConversationState) {
        snapshotSaveJobs.remove(key)?.cancel()
        snapshotSaveJobs[key] = scope.launch {
            delay(350L)
            val latest = state(key) ?: snapshotState
            if (!latest.loaded || latest.running || latest.items.isEmpty()) return@launch
            withContext(Dispatchers.IO) {
                runCatching { snapshotCache.save(key, latest) }
            }
        }
    }

    fun remove(key: ConversationKey) {
        pendingDeltas.remove(key)
        lastFlushAtMs.remove(key)
        loadingJobs.remove(key)?.cancel()
        snapshotSaveJobs.remove(key)?.cancel()
        loadedOrder.remove(key)
        delegation.clearSession(key)
        publishConversations(conversationsFlow.value - key)
        requestsFlow.value = requestsFlow.value.filter { it.conversation != key }
        arenaGroupsFlow.value = arenaGroupsFlow.value.mapValues { it.value - key }.filterValues { it.size > 1 }
    }

    internal fun finishStreamingItems(key: ConversationKey, endedAt: Long = System.currentTimeMillis(), matches: (TimelineItem) -> Boolean = { true }) {
        flushStreamingDeltas(key)
        update(key) { state ->
            val items = state.items.map { if (matches(it)) it.finishStreaming(endedAt) else it }
            if (items == state.items) state else state.copy(items = items)
        }
    }

    /** 新增或替换时间线条目（按 id，优先从尾部匹配降低长会话查找开销）。 */
    fun upsertItem(key: ConversationKey, item: TimelineItem) {
        update(key) { state ->
            val index = state.items.indexOfLast { it.id == item.id }
            val items = if (index >= 0) state.items.toMutableList().also { it[index] = item.preserveUserImages(state.items[index]) } else state.items + item
            state.copy(items = items, summary = state.summary.copy(updatedAt = System.currentTimeMillis()))
        }
        if (item is TimelineItem.UserMessage && item.images.any { it.source.startsWith("data:") }) scope.launch {
            try {
                val stored = withContext(Dispatchers.IO) { messageImages.retain(key, item) }
                if (state(key)?.items?.any { it.id == item.id } != true) return@launch
                update(key) { state -> state.copy(items = state.items.map { current ->
                    if (current is TimelineItem.UserMessage && current.id == item.id && current.images == item.images)
                        current.copy(images = stored.images) else current
                }) }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { Log.w("GALIAIS", "Unable to retain message images", error) }
        }
    }

    /** 修改已有条目；条目不存在时用 [create] 生成。 */
    fun <T : TimelineItem> mutateItem(key: ConversationKey, id: String, create: () -> T?, transform: (TimelineItem) -> TimelineItem) {
        flushStreamingDeltas(key)
        val item = state(key)?.items?.lastOrNull { it.id == id }
        val next = if (item != null) transform(item) else create()?.let(transform) ?: return
        upsertItem(key, next)
    }

    fun findItem(key: ConversationKey, id: String): TimelineItem? {
        flushStreamingDeltas(key)
        return state(key)?.items?.lastOrNull { it.id == id }
    }

    fun addRequest(request: PendingRequest) {
        requestsFlow.value = requestsFlow.value.filterNot { it.engine == request.engine && it.requestId.toString() == request.requestId.toString() } + request
    }

    fun removeRequest(engine: EngineKind, requestId: Any) {
        requestsFlow.value = requestsFlow.value.filterNot { it.engine == engine && it.requestId.toString() == requestId.toString() }
    }

    fun resolve(request: PendingRequest, decision: Decision) {
        try {
            if (request is PendingRequest.Delegation) delegation.resolve(request, decision)
            else adapter(request.engine).resolve(request, decision)
            removeRequest(request.engine, request.requestId)
            recordInteractionReceipt(request, decision)
        } catch (error: Exception) { notify("提交审批结果失败：${error.message}") }
    }

    /** 将用户对结构化提问、Elicitation 表单及退出计划模式的决策写入时间线回执，避免审批卡消失后无迹可寻。 */
    private fun recordInteractionReceipt(request: PendingRequest, decision: Decision) {
        val key = request.conversation ?: return
        val receipt: TimelineItem.InteractionReceipt = when (request) {
            is PendingRequest.UserInput -> {
                if (decision is Decision.Answers && decision.values.isNotEmpty()) {
                    val entries = request.questions.mapNotNull { q ->
                        val ans = decision.values[q.id]?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                        val label = q.header.ifBlank { q.text.take(36) }
                        val formatted = ans.joinToString("、") { parseRecommendedLabel(it).first }
                        label to formatted
                    }.ifEmpty {
                        decision.values.map { (k, v) -> k to v.joinToString("、") }
                    }
                    TimelineItem.InteractionReceipt(
                        id = "receipt-q-${request.requestId}",
                        kind = "question",
                        title = "已回答 ${entries.size} 项问题",
                        entries = entries,
                        status = ItemStatus.COMPLETED,
                    )
                } else {
                    TimelineItem.InteractionReceipt(
                        id = "receipt-q-${request.requestId}",
                        kind = "question",
                        title = "已跳过提问",
                        entries = emptyList(),
                        status = ItemStatus.DECLINED,
                    )
                }
            }
            is PendingRequest.Elicitation -> when (decision) {
                is Decision.FormSubmit -> {
                    val fieldTitles = request.schemaFields.associate { it.name to it.title }
                    val entries = buildList {
                        val keys = decision.content.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val v = decision.content.opt(k)
                            val displayVal = when (v) {
                                is JSONArray -> (0 until v.length()).joinToString("、") { idx ->
                                    parseRecommendedLabel(v.optString(idx)).first
                                }
                                is Boolean -> if (v) "是" else "否"
                                else -> parseRecommendedLabel(v?.toString().orEmpty()).first
                            }
                            if (displayVal.isNotBlank()) add((fieldTitles[k] ?: k) to displayVal)
                        }
                    }
                    TimelineItem.InteractionReceipt(
                        id = "receipt-e-${request.requestId}",
                        kind = "elicitation",
                        title = request.serverName?.takeIf { it.isNotBlank() }?.let { "已提交 $it 表单" } ?: "已提交补充信息",
                        entries = entries,
                        status = ItemStatus.COMPLETED,
                    )
                }
                is Decision.Allow, is Decision.AllowForSession, is Decision.AllowWithRule -> TimelineItem.InteractionReceipt(
                    id = "receipt-e-${request.requestId}",
                    kind = "elicitation",
                    title = if (!request.url.isNullOrBlank()) "已完成外部链接授权" else "已确认补充信息",
                    entries = listOfNotNull(request.url?.takeIf { it.isNotBlank() }?.let { "链接" to it }),
                    status = ItemStatus.COMPLETED,
                )
                is Decision.Deny -> TimelineItem.InteractionReceipt(
                    id = "receipt-e-${request.requestId}",
                    kind = "elicitation",
                    title = "已拒绝补充信息",
                    entries = listOfNotNull(decision.reason.takeIf { it.isNotBlank() && it != "用户拒绝提供输入" }?.let { "原因" to it }),
                    status = ItemStatus.DECLINED,
                )
                else -> return
            }
            is PendingRequest.ToolApproval -> {
                if (!request.isExitPlanMode) return
                val denied = decision is Decision.Deny
                // 同步将时间线中待确认的计划卡状态落地
                update(key) { st ->
                    val updated = st.items.map { item ->
                        if (item is TimelineItem.Plan && (item.requestFeedback || item.status == ItemStatus.RUNNING)) {
                            item.copy(
                                requestFeedback = false,
                                status = if (denied) ItemStatus.DECLINED else ItemStatus.COMPLETED,
                                streaming = false,
                            )
                        } else item
                    }
                    st.copy(items = updated)
                }
                val title = when (decision) {
                    is Decision.AllowWithRule -> "已批准方案并开启自动编辑"
                    is Decision.Allow, is Decision.AllowForSession -> "已批准方案，开始执行"
                    is Decision.Deny -> "已退回方案并要求修改"
                    else -> "方案确认已处理"
                }
                val entries = buildList {
                    request.planFilePath?.takeIf { it.isNotBlank() }?.let { add("方案文件" to it.substringAfterLast('/')) }
                    if (decision is Decision.Deny && decision.reason.isNotBlank()) add("修改意见" to decision.reason)
                }
                TimelineItem.InteractionReceipt(
                    id = "receipt-plan-${request.requestId}",
                    kind = "plan_decision",
                    title = title,
                    entries = entries,
                    status = if (denied) ItemStatus.DECLINED else ItemStatus.COMPLETED,
                )
            }
            else -> return
        }
        upsertItem(key, receipt)
    }

    /** 在仓库作用域中执行操作，失败时提示而不是崩溃。 */
    fun launchOperation(label: String, block: suspend () -> Unit) = scope.launch {
        try { block() }
        catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) { Log.w("GALIAIS", label, error); notify("$label：${error.message ?: error.javaClass.simpleName}") }
    }

    suspend fun create(engine: EngineKind, cwd: String, options: CreateOptions = CreateOptions()): ConversationKey =
        adapter(engine).create(cwd, options.copy(allowDelegation = options.allowDelegation && settings.state.value.delegationEnabled))
            .also(::persistOptions)

    /** 多 Agent 并行对比（Arena）：在同一工作目录为多个已安装 Agent 同时创建兄弟会话并并发下发同一任务。 */
    suspend fun createArena(engines: List<EngineKind>, cwd: String, prompt: String): List<ConversationKey> {
        require(engines.size >= 2) { "请至少选择 2 个 Agent 进行并行对比" }
        val cleanPrompt = prompt.trim()
        require(cleanPrompt.isNotEmpty()) { "请输入要并行执行的任务描述" }
        val groupId = "arena-" + com.galiais.agent.newId()
        val created = mutableListOf<ConversationKey>()
        for (eng in engines.distinct()) {
            val k = create(eng, cwd, CreateOptions(allowDelegation = false))
            update(k) { it.copy(arenaGroupId = groupId) }
            created += k
        }
        arenaGroupsFlow.value = arenaGroupsFlow.value + (groupId to created)
        created.forEach { k -> send(k, cleanPrompt) }
        return created
    }

    fun open(key: ConversationKey, reload: Boolean = false) {
        val current = state(key)
        if (current?.reverting == true || delegation.owns(key) || key in stoppingConversations) return
        if (current?.loaded == true && !reload) {
            recordLoadedAndEvictIfNeeded(key)
            return
        }
        if (reload) loadingJobs.remove(key)?.cancel()
        else if (loadingJobs[key]?.isActive == true) return
        val job = launchOperation("打开会话失败") {
            if (current?.loadingEarlier == true || current?.historyError != null) {
                update(key) { it.copy(loadingEarlier = false, historyError = null) }
            }
            // 秒开快照预水合：在远端/运行时加载完成前先用本地分块快照秒出首屏，零空白等待
            if (!reload && state(key)?.items.isNullOrEmpty() && state(key)?.loaded != true) {
                val snap = withContext(Dispatchers.IO) { snapshotCache.load(key) }
                if (snap != null && snap.items.isNotEmpty()) {
                    val curNow = state(key)
                    if (curNow == null || (curNow.items.isEmpty() && !curNow.loaded)) {
                        val hydrated = withContext(Dispatchers.IO) {
                            snap.items.map { restoreMessageMetadata(key, it) }
                        }
                        update(key, restoringHistory = true) { st ->
                            if (st.items.isNotEmpty() || st.loaded) st
                            else st.copy(
                                items = hydrated,
                                model = st.model ?: snap.model,
                                turnDurations = if (st.turnDurations.isEmpty()) snap.turnDurations else st.turnDurations,
                                historyCursor = st.historyCursor ?: snap.historyCursor,
                            )
                        }
                    }
                }
            }
            try {
                withEngineOperation(key.engine.id) { adapter(key.engine).load(key) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (state(key) != null) update(key) { it.copy(historyError = error.localizedMessage ?: "读取会话失败") }
                throw error
            }
        }
        trackLoad(key, job)
    }

    internal suspend fun loadForDelegation(key: ConversationKey) {
        loadingJobs[key]?.join()
        if (state(key)?.loaded == true) return
        val job = kotlinx.coroutines.currentCoroutineContext()[Job] ?: error("缺少会话加载任务")
        loadingJobs[key] = job
        try {
            withEngineOperation(key.engine.id) {
                if (state(key)?.loaded != true) adapter(key.engine).load(key)
            }
        } finally { loadingJobs.remove(key, job) }
    }

    private fun trackLoad(key: ConversationKey, job: Job) {
        loadingJobs[key] = job
        job.invokeOnCompletion { loadingJobs.remove(key, job) }
    }

    fun loadEarlier(key: ConversationKey): Boolean {
        val current = state(key) ?: return false
        val cursor = current.historyCursor ?: return false
        if (!current.loaded || current.reverting || loadingJobs[key]?.isActive == true) return false
        val job = scope.launch {
            update(key) { it.copy(loadingEarlier = true, historyError = null) }
            try {
                val page = adapter(key.engine).loadEarlier(key, cursor)
                check(page.nextCursor != cursor) { "历史分页标识重复" }
                val baselineItems = state(key)?.items
                val preFiltered = withContext(Dispatchers.Default) {
                    val seen = baselineItems?.mapTo(HashSet(baselineItems.size + page.items.size)) { it.id }
                        ?: HashSet(page.items.size)
                    page.items.filter { seen.add(it.id) }
                }
                if (state(key)?.historyCursor == cursor) update(key) { latest ->
                    val toPrepend = if (latest.items === baselineItems) {
                        preFiltered
                    } else {
                        val ids = latest.items.mapTo(HashSet(latest.items.size + preFiltered.size)) { it.id }
                        preFiltered.filter { ids.add(it.id) }
                    }
                    val merged = ArrayList<TimelineItem>(toPrepend.size + latest.items.size).apply {
                        addAll(toPrepend)
                        addAll(latest.items)
                    }
                    latest.copy(
                        items = merged,
                        turnDurations = if (page.durations.isEmpty()) latest.turnDurations else page.durations + latest.turnDurations,
                        historyCursor = page.nextCursor,
                        loadingEarlier = false,
                    )
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (state(key)?.historyCursor == cursor) update(key) {
                    it.copy(loadingEarlier = false, historyError = error.localizedMessage ?: "读取历史失败")
                }
                Log.w("GALIAIS", "读取会话历史分页失败", error)
            }
        }
        trackLoad(key, job)
        return true
    }

    internal suspend fun inspectEarlierPage(key: ConversationKey, cursor: String): ConversationHistoryPage =
        adapter(key.engine).loadEarlier(key, cursor)

    internal suspend fun completeHistory(snapshot: ConversationState): ConversationState {
        check(snapshot.loaded) { "会话历史尚未加载" }
        var cursor = snapshot.historyCursor ?: return snapshot
        val key = snapshot.summary.key
        val seen = mutableSetOf<String>()
        val pages = mutableListOf<ConversationHistoryPage>()
        while (true) {
            check(seen.add(cursor)) { "历史分页标识重复" }
            val page = adapter(key.engine).loadEarlier(key, cursor)
            pages += page
            cursor = page.nextCursor ?: break
        }
        return withContext(Dispatchers.Default) {
            val ids = snapshot.items.mapTo(hashSetOf()) { it.id }
            val earlier = pages.map { page -> page.items.filter { ids.add(it.id) } }
            snapshot.copy(
                items = earlier.asReversed().flatten() + snapshot.items,
                turnDurations = buildMap {
                    pages.asReversed().forEach { putAll(it.durations) }
                    putAll(snapshot.turnDurations)
                },
                historyCursor = null, loadingEarlier = false,
            )
        }
    }
    private val initialDrafts = mutableMapOf<ConversationKey, String>()
    fun putInitialDraft(key: ConversationKey, text: String) { initialDrafts[key] = text }
    fun consumeInitialDraft(key: ConversationKey): String? = initialDrafts.remove(key)

    fun keepComposerForSwitch(key: ConversationKey, text: String, images: List<ImageAttachment>) {
        if (text.isNotEmpty() || images.isNotEmpty()) {
            update(key) { it.copy(unsentMessage = UnsentMessage(com.galiais.agent.newId(), text, images)) }
        }
    }

    private val sending = mutableMapOf<ConversationKey, CompletableDeferred<Unit>>()
    private val switchingProviders = mutableSetOf<ConversationKey>()
    private val stoppingConversations = mutableSetOf<ConversationKey>()

    internal fun isConversationBusy(key: ConversationKey): Boolean =
        key in stoppingConversations || key in switchingProviders || state(key)?.reverting == true

    private fun ensureUserCanModify(key: ConversationKey) {
        check(!isConversationBusy(key) && !delegation.owns(key)) { "会话正在委派、停止或切换配置，请等待操作完成" }
    }
    private val engineOperationLocks = listOf(EngineKind.CODEX, EngineKind.CLAUDE)
        .associate { it.id to kotlinx.coroutines.sync.Mutex() }

    internal suspend fun <T> withEngineOperation(id: String, block: suspend () -> T): T {
        val lock = engineOperationLocks[id] ?: return block()
        return lock.withLock { block() }
    }

    private suspend fun withSend(key: ConversationKey, waitForPrevious: Boolean, block: suspend () -> Unit) {
        ensureUserCanModify(key)
        while (true) {
            val previous = sending[key] ?: break
            check(waitForPrevious) { "上一条消息仍在发送，请稍候" }
            previous.await()
        }
        val done = CompletableDeferred<Unit>()
        sending[key] = done
        try {
            ensureUserCanModify(key)
            check(key !in switchingProviders) { "正在切换服务商，请稍候" }
            check(state(key)?.reverting != true) { "会话正在回退，请稍候" }
            ensureConversationProviderAvailable(key)
            block()
        } finally {
            sending.remove(key)
            done.complete(Unit)
        }
    }

    private suspend fun sendRecoverably(
        key: ConversationKey, text: String, attachments: List<ImageAttachment>, followUp: Boolean = false,
        submit: suspend () -> Unit = { adapter(key.engine).send(key, text, attachments) },
    ) {
        try {
            withSend(key, waitForPrevious = followUp) {
                require(attachments.size <= DraftAttachmentStore.MAX_IMAGES && attachments.sumOf { it.base64.length.toLong() } + text.toByteArray(Charsets.UTF_8).size < 7 * 1024 * 1024) { "消息附件过大，请减少图片或降低图片大小" }
                submit()
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: TurnFailedAfterDeliveryException) {
            // 消息已由服务端受理并进入历史，绝不能误判为未发送而回填到输入框草稿
            throw error
        }
        catch (error: Exception) {
            update(key) { state ->
                val pending = state.unsentMessage
                val recovered = listOfNotNull(pending?.text, text).filter { it.isNotEmpty() }.joinToString("\n\n")
                state.copy(unsentMessage = UnsentMessage(com.galiais.agent.newId(), recovered, pending?.attachments.orEmpty() + attachments))
            }
            throw error
        }
    }

    fun clearUnsentMessage(key: ConversationKey, id: String) = update(key) {
        if (it.unsentMessage?.id == id) it.copy(unsentMessage = null) else it
    }

    private fun ensureConversationProviderAvailable(key: ConversationKey) {
        val id = state(key)?.providerId ?: return
        require(settings.state.value.provider(id)?.enabled == true) { "此会话的服务商不可用，请重新选择" }
    }

    fun clearRevertedMessage(key: ConversationKey, id: String) = update(key) {
        if (it.revertedMessage?.id == id) it.copy(revertedMessage = null, revertedAttachments = emptyList()) else it
    }

    fun send(key: ConversationKey, text: String, attachments: List<ImageAttachment> = emptyList()) =
        launchOperation("发送失败") { sendRecoverably(key, text, attachments) }
    suspend fun sendClaudeDocumentNow(
        key: ConversationKey,
        text: String,
        docName: String,
        mimeType: String,
        base64OrPlain: String,
        isPdf: Boolean,
    ) {
        withSend(key, waitForPrevious = false) {
            require(key.engine == EngineKind.CLAUDE) { "仅 Claude Code 支持原生文档块输入" }
            claude.sendWithDocument(key, text, docName, mimeType, base64OrPlain, isPdf)
        }
    }
    fun sendClaudeDocument(key: ConversationKey, text: String, docName: String, mimeType: String, base64OrPlain: String, isPdf: Boolean) =
        launchOperation("发送文档失败") {
            try {
                sendClaudeDocumentNow(key, text, docName, mimeType, base64OrPlain, isPdf)
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                if (text.isNotBlank()) {
                    update(key) { it.copy(unsentMessage = UnsentMessage(com.galiais.agent.newId(), text, emptyList())) }
                }
                throw error
            }
        }
    fun setAcpConfigOption(key: ConversationKey, configId: String, value: String) =
        launchOperation("更新配置项失败") {
            hub.adapterFor(key.engine).setConfigOption(key, configId, value)
            notify("已更新设置：$value")
        }
    fun steer(key: ConversationKey, expectedTurnId: String, text: String, attachments: List<ImageAttachment>) = launchOperation("引导失败") {
        sendRecoverably(key, text, attachments, followUp = true) { codexFor(key.engine).steer(key, expectedTurnId, text, attachments) }
    }

    fun answerAsyncQuestion(key: ConversationKey, itemId: String, answers: Map<String, List<String>>) =
        launchOperation("提交回答失败") {
            val question = findItem(key, itemId) as? TimelineItem.AgentMessage ?: error("提问已不存在")
            if (question.questionAnswers != null || question.questionSubmitting) return@launchOperation
            check(question.questions.isNotEmpty() && key.engine.isCodexFamily) { "当前提问不支持提交回答" }
            val text = if (answers.isEmpty()) null else formatAsyncQuestionAnswer(question.questions, answers)
            mutateItem(key, itemId, { null }) { if (it is TimelineItem.AgentMessage) it.copy(questionSubmitting = true) else it }
            try {
                if (text != null) withSend(key, waitForPrevious = true) {
                    // Read the current turn after queued sends settle; never reply to an obsolete RPC.
                    val current = state(key) ?: error("会话已关闭")
                    val cx = codexFor(key.engine)
                    if (current.running) {
                        val turnId = current.activeTurnId ?: error("当前轮次尚未就绪，请重试")
                        cx.steer(key, turnId, text, emptyList())
                    } else cx.send(key, text, emptyList())
                }
                settings.saveAsyncQuestionAnswers(key, itemId, answers)
                mutateItem(key, itemId, { null }) {
                    if (it is TimelineItem.AgentMessage) it.copy(questionAnswers = answers, questionSubmitting = false) else it
                }
            } finally {
                mutateItem(key, itemId, { null }) { if (it is TimelineItem.AgentMessage) it.copy(questionSubmitting = false) else it }
            }
        }

    fun enqueue(key: ConversationKey, text: String) = launchOperation("加入队列失败") {
        sendRecoverably(key, text, emptyList(), followUp = true) { codexFor(key.engine).enqueueMessage(key, text) }
        notify("已加入队列")
    }
    fun isEditableUserMessage(item: TimelineItem.UserMessage): Boolean =
        !item.id.startsWith("steer-")

    private data class RevertOutcome(
        val targetKey: ConversationKey,
        val message: TimelineItem.UserMessage,
        val restoredAttachments: List<ImageAttachment>,
        val missingImageCount: Int,
    )

    private suspend fun revertBeforeTurnInternal(
        key: ConversationKey,
        userMessageId: String,
        rewindClaudeFiles: Boolean,
        restoreToComposer: Boolean,
        onMigrated: suspend (ConversationKey) -> Unit = {},
    ): RevertOutcome {
        val snapshot = state(key) ?: error("会话不存在")
        check(snapshot.loaded && !snapshot.running && !snapshot.reverting && key !in sending && key !in switchingProviders) { "请等待当前操作完成后再继续" }
        loadingJobs.remove(key)?.cancel()
        update(key) { it.copy(reverting = true, loadingEarlier = false) }
        var resolvedKey = key
        var deferredOldKeyCleanup: (() -> Unit)? = null
        var needsSinglePageRefill = false
        try {
            // 热点优化：目标消息已在当前可见窗口时绝不拉取全部更早历史页（此前 completeHistory 会触发数十次 RPC 阻塞 3-15s），
            // 仅当目标消息不在已加载列表中时才回退补齐历史。
            var current = snapshot
            var turnStart = current.items.indexOfFirst { it.id == userMessageId }
            if (turnStart < 0 && current.historyCursor != null) {
                current = completeHistory(snapshot)
                turnStart = current.items.indexOfFirst { it.id == userMessageId }
            }
            check(state(key)?.reverting == true && state(key)?.running == false) { "会话状态已变更，请重新选择" }
            val message = current.items.getOrNull(turnStart) as? TimelineItem.UserMessage
                ?: error("此轮消息已变更，请重新选择")
            require(isEditableUserMessage(message)) { "运行中引导不支持单独编辑重发，请编辑该轮主消息" }
            val hasEarlierPages = current.historyCursor != null
            val retained = current.items.take(turnStart)
            val userTurnIndex = if (!hasEarlierPages) {
                retained.count { it is TimelineItem.UserMessage && isEditableUserMessage(it) }
            } else -1
            val userTurnIndexFromTail = (
                current.items.drop(turnStart).count { it is TimelineItem.UserMessage && isEditableUserMessage(it) } - 1
            ).coerceAtLeast(0)
            val retainedIds = retained.flatMap { item ->
                listOfNotNull(item.id, (item as? TimelineItem.UserMessage)?.turnId)
            }.toSet()
            val retainedDurations = current.turnDurations.filterKeys { id -> id in retainedIds }
            val restoredImages = if (restoreToComposer && (message.imageCount > 0 || message.images.isNotEmpty())) {
                loadMessageImageAttachments(key, message)
            } else RestoredImageAttachments(emptyList(), 0)
            when {
                key.engine.isCodexFamily -> {
                    val targetTurnId = message.turnId ?: current.items.drop(turnStart + 1)
                        .firstNotNullOfOrNull { (it as? TimelineItem.UserMessage)?.turnId }
                    val updatedSummary = if (targetTurnId != null) {
                        codexFor(key.engine).revertBeforeTurn(key, targetTurnId)
                    } else {
                        current.summary.copy(
                            title = if (retained.isEmpty() && !hasEarlierPages) "新会话" else current.summary.title,
                            updatedAt = System.currentTimeMillis(),
                        )
                    }
                    val nextCursor = if (retained.isNotEmpty()) current.historyCursor else null
                    needsSinglePageRefill = retained.isEmpty() && hasEarlierPages
                    if (state(key) != null) {
                        update(key) {
                            it.copy(
                                summary = if (retained.isEmpty() && !hasEarlierPages) updatedSummary.copy(title = "新会话", preview = "") else updatedSummary,
                                items = retained,
                                historyCursor = nextCursor,
                                running = false,
                                activeTurnId = null,
                                turnStartedAt = null,
                                turnDurations = retainedDurations,
                                turnDiff = null,
                                tokenUsage = null,
                                plan = emptyList(),
                                planExplanation = null,
                                focusText = null,
                                reverting = needsSinglePageRefill,
                                revertedMessage = if (restoreToComposer) message else null,
                                revertedAttachments = if (restoreToComposer) restoredImages.attachments else emptyList(),
                            )
                        }
                    }
                    if (retained.isEmpty() && !hasEarlierPages) invalidateSnapshot(key)
                }
                key.engine.isClaudeFamily -> {
                    val claudeRes = claudeFor(key.engine).revertBeforeTurn(
                        key = key,
                        userMessageId = message.id,
                        userTurnIndex = userTurnIndex,
                        userTurnIndexFromTail = userTurnIndexFromTail,
                        beforeText = message.text,
                        currentCursor = current.historyCursor,
                        retainedItems = retained,
                        retainedDurations = retainedDurations,
                        rewindFiles = rewindClaudeFiles,
                        restoreMessage = if (restoreToComposer) message else null,
                        restoreAttachments = if (restoreToComposer) restoredImages.attachments else emptyList(),
                    )
                    resolvedKey = claudeRes.key
                    deferredOldKeyCleanup = claudeRes.cleanupOldKey
                    needsSinglePageRefill = claudeRes.needsSinglePageRefill
                }
                else -> {
                    val hubRes = hub.adapterFor(key.engine).revertBeforeTurn(
                        key = key,
                        userMessageId = message.id,
                        userTurnIndex = userTurnIndex,
                        userTurnIndexFromTail = userTurnIndexFromTail,
                        beforeText = message.text,
                        currentCursor = current.historyCursor,
                    )
                    val nextCursor = if (retained.isNotEmpty()) hubRes.remappedCursor else null
                    needsSinglePageRefill = retained.isEmpty() && (hasEarlierPages || hubRes.retainedCount > 0)
                    if (state(key) != null) {
                        update(key) {
                            it.copy(
                                summary = if (retained.isEmpty() && !needsSinglePageRefill) {
                                    it.summary.copy(
                                        title = if (key.engine.isAntigravityFamily) it.summary.title else "新会话",
                                        preview = "",
                                        updatedAt = System.currentTimeMillis(),
                                    )
                                } else {
                                    it.summary.copy(updatedAt = System.currentTimeMillis())
                                },
                                items = retained,
                                historyCursor = nextCursor,
                                remoteSessionId = if (hubRes.mode == "local") it.remoteSessionId else null,
                                running = false,
                                activeTurnId = null,
                                turnStartedAt = null,
                                turnDurations = retainedDurations,
                                turnDiff = null,
                                tokenUsage = null,
                                plan = emptyList(),
                                planExplanation = null,
                                focusText = null,
                                reverting = needsSinglePageRefill,
                                revertedMessage = if (restoreToComposer) message else null,
                                revertedAttachments = if (restoreToComposer) restoredImages.attachments else emptyList(),
                            )
                        }
                    }
                    if (retained.isEmpty() && !needsSinglePageRefill) invalidateSnapshot(key)
                }
            }
            // 若回退的是当前页最早一轮且前方仍有未加载历史，仅补拉最近 1 页（非全量）避免界面空白。
            if (needsSinglePageRefill) {
                runCatching { adapter(resolvedKey.engine).load(resolvedKey) }
                    .onFailure { Log.w("GALIAIS", "回退后补拉前序单页历史失败", it) }
                if (state(resolvedKey) != null) {
                    update(resolvedKey) {
                        it.copy(
                            reverting = false,
                            revertedMessage = if (restoreToComposer) message else it.revertedMessage,
                            revertedAttachments = if (restoreToComposer) restoredImages.attachments else it.revertedAttachments,
                        )
                    }
                }
            }
            if (resolvedKey != key) {
                // 先通知界面切换路由并迁移草稿，再移除旧会话键，彻底杜绝 Claude 回退/重发时的白屏闪断。
                onMigrated(resolvedKey)
                deferredOldKeyCleanup?.invoke()
                deferredOldKeyCleanup = null
            }
            return RevertOutcome(resolvedKey, message, restoredImages.attachments, restoredImages.missingCount)
        } finally {
            deferredOldKeyCleanup?.invoke()
            if (state(key) != null) update(key) { it.copy(reverting = false) }
            if (resolvedKey != key && state(resolvedKey) != null) update(resolvedKey) { it.copy(reverting = false) }
        }
    }

    fun revertBeforeTurn(
        key: ConversationKey,
        userMessageId: String,
        rewindClaudeFiles: Boolean = false,
        onMigrated: suspend (ConversationKey) -> Unit = {},
    ) = launchOperation("回退轮次失败") {
        val outcome = revertBeforeTurnInternal(
            key = key,
            userMessageId = userMessageId,
            rewindClaudeFiles = rewindClaudeFiles,
            restoreToComposer = true,
            onMigrated = onMigrated,
        )
        notify(
            when {
                outcome.missingImageCount > 0 -> "会话已回退，原消息有 ${outcome.missingImageCount} 张图片未缓存，需重新添加"
                outcome.restoredAttachments.isNotEmpty() && rewindClaudeFiles -> "会话、原图与工作区文件已回退到此轮前"
                outcome.restoredAttachments.isNotEmpty() -> "会话已回退到此轮前，已恢复原消息文字与图片"
                rewindClaudeFiles -> "会话与工作区文件已回退到此轮前"
                else -> "会话已回退到此轮前，本地文件未改动"
            },
        )
    }

    /**
     * 全引擎统一的「编辑并重发 / 重新生成」：
     * 先回退至目标用户消息之前（Codex 原生 thread/revert、Claude 官方 forkSession/lazy-reset/local、Antigravity/外部 Agent 历史截断并复用热驱动），
     * 若会话标识迁移（如 Claude 分支替换）则立即平滑替换路由后再发送，零白屏闪断。
     */
    fun editAndResend(
        key: ConversationKey,
        userMessageId: String,
        newText: String,
        attachments: List<ImageAttachment> = emptyList(),
        rewindClaudeFiles: Boolean = false,
        onMigrated: suspend (ConversationKey) -> Unit = {},
        onFailedBeforeSend: (String) -> Unit = {},
        onFinished: () -> Unit = {},
    ) = scope.launch {
        var reverted = false
        try {
            val cleanText = newText.trim()
            require(cleanText.isNotEmpty() || attachments.isNotEmpty()) { "消息内容不能为空" }
            val outcome = revertBeforeTurnInternal(
                key = key,
                userMessageId = userMessageId,
                rewindClaudeFiles = rewindClaudeFiles,
                restoreToComposer = false,
                onMigrated = onMigrated,
            )
            reverted = true
            sendRecoverably(outcome.targetKey, cleanText, attachments)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            val reason = error.message ?: error.javaClass.simpleName
            Log.w("GALIAIS", "编辑重发失败", error)
            notify("编辑重发失败：$reason")
            if (!reverted) onFailedBeforeSend(reason)
        } finally {
            onFinished()
        }
    }
    fun archive(key: ConversationKey) = launchOperation("归档失败") {
        when {
            key.engine.isCodexFamily -> {
                codexFor(key.engine).archive(key)
                remove(key)
                notify("会话已归档")
            }
            key.engine.isClaudeFamily -> {
                claudeFor(key.engine).archive(key)
                remove(key)
                notify("Claude 会话已归档")
            }
            else -> {
                runtime.hubRequest("sessions/archive", jsonOf("agentId" to key.engine.id, "sessionId" to key.id, "archived" to true))
                remove(key)
                notify("会话已归档")
            }
        }
    }
    fun unarchive(key: ConversationKey) = launchOperation("取消归档失败") {
        when {
            key.engine.isCodexFamily -> {
                codexFor(key.engine).unarchive(key)
                refresh()
                notify("已从归档恢复会话")
            }
            key.engine.isClaudeFamily -> {
                claudeFor(key.engine).unarchive(key)
                refresh()
                notify("已从归档恢复 Claude 会话")
            }
            else -> {
                runtime.hubRequest("sessions/archive", jsonOf("agentId" to key.engine.id, "sessionId" to key.id, "archived" to false))
                refresh()
                notify("已从归档恢复会话")
            }
        }
    }

    /** 三端统一 `/usage` 实时配额与会话用量报告。 */
    suspend fun usageReport(key: ConversationKey): EngineUsageReport = when {
        key.engine.isCodexFamily -> codexFor(key.engine).usageReport(key)
        key.engine.isClaudeFamily -> claudeFor(key.engine).usageReport(key)
        else -> hub.usageReport(key)
    }

    /** 三端统一 `/context` 上下文窗口精细拆解。 */
    suspend fun contextBreakdown(key: ConversationKey): ContextUsageBreakdown = when {
        key.engine.isClaudeFamily -> claudeFor(key.engine).contextBreakdown(key, detail = "full")
        key.engine.isCodexFamily -> {
            val st = state(key)
            val u = st?.tokenUsage
            val used = u?.totalTokens ?: 0L
            val max = u?.contextWindow ?: inferModelContextWindow(st?.model) ?: 272_000L
            val pct = if (max > 0) (used * 100.0 / max).coerceIn(0.0, 100.0) else 0.0
            val rows = buildList {
                if (u != null) {
                    if (u.cachedInputTokens > 0) add(ContextCategoryRow("cached_input", "缓存命中输入", u.cachedInputTokens, "used"))
                    if (u.uncachedInputTokens > 0) add(ContextCategoryRow("uncached_input", "新增输入", u.uncachedInputTokens, "used"))
                    if (u.outputTokens > 0) add(ContextCategoryRow("output", "模型输出", u.outputTokens, "used"))
                    if (u.reasoningTokens > 0) add(ContextCategoryRow("reasoning", "推理思考", u.reasoningTokens, "used"))
                }
                add(ContextCategoryRow("free_space", "剩余可用窗口", (max - used).coerceAtLeast(0L), "free"))
            }
            ContextUsageBreakdown(key.engine, st?.model, used, max, pct, rows)
        }
        else -> {
            val st = state(key)
            val u = st?.tokenUsage
            val used = u?.totalTokens ?: 0L
            val max = u?.contextWindow ?: inferModelContextWindow(st?.model) ?: 1_048_576L
            val pct = if (max > 0) (used * 100.0 / max).coerceIn(0.0, 100.0) else 0.0
            val rows = buildList {
                if (used > 0) add(ContextCategoryRow("messages", "当前上下文占用", used, "used"))
                add(ContextCategoryRow("free_space", "剩余可用窗口", (max - used).coerceAtLeast(0L), "free"))
            }
            ContextUsageBreakdown(
                engine = key.engine,
                model = st?.model,
                totalTokens = used,
                maxTokens = max,
                percentage = pct,
                categories = rows,
                note = if (key.engine.isAntigravityFamily) "这里显示上下文总量。可在原生终端运行 /context 查看明细。" else null,
            )
        }
    }

    /** 三端统一 `/doctor` 健康体检。 */
    suspend fun diagnosticsReport(key: ConversationKey): EngineDiagnosticsReport = when {
        key.engine.isCodexFamily -> codexFor(key.engine).diagnosticsReport()
        key.engine.isClaudeFamily -> claudeFor(key.engine).diagnosticsReport(state(key)?.summary?.cwd)
        else -> hub.diagnosticsReport(key)
    }

    /** 指定消息节点分叉会话（Claude 原生支持 upToMessageId；Codex 原生支持 lastTurnId；Antigravity 支持原生分叉）。 */
    suspend fun forkAtMessage(key: ConversationKey, upToMessageId: String? = null): ConversationKey? = when {
        key.engine.isClaudeFamily -> claudeFor(key.engine).forkUpTo(key, upToMessageId)
        key.engine.isCodexFamily -> {
            val lastTurnId = upToMessageId?.let { targetId ->
                val items = state(key)?.items.orEmpty()
                val idx = items.indexOfFirst { it.id == targetId }
                if (idx >= 0) {
                    (items[idx] as? TimelineItem.UserMessage)?.turnId
                        ?: items.take(idx + 1).lastOrNull { (it as? TimelineItem.UserMessage)?.turnId != null }
                            ?.let { (it as TimelineItem.UserMessage).turnId }
                } else null
            }
            codexFor(key.engine).fork(key, lastTurnId)
        }
        else -> hub.forkSession(key, upToMessageId)
    }

    /** 为会话动态附加工作区目录（`/add-dir`）。 */
    suspend fun addAdditionalDirectory(key: ConversationKey, dir: String) {
        val clean = dir.trim().trimEnd('/').ifEmpty { "/" }
        require(clean.startsWith("/")) { "附加目录必须是绝对路径" }
        when {
            key.engine.isClaudeFamily -> claudeFor(key.engine).addAdditionalDirectory(key, clean)
            key.engine.isCodexFamily -> {
                codexFor(key.engine).addWorkspaceRoot(key, clean)
                notify("已附加工作区目录 $clean")
            }
            else -> hub.addAdditionalDirectory(key, clean)
        }
    }

    private suspend fun nativeCliOptions(key: ConversationKey): JSONObject {
        loadingJobs[key]?.join()
        return withEngineOperation(key.engine.id) {
            check(key !in switchingProviders) { "正在切换服务商，请稍候" }
            if (state(key)?.loaded != true) adapter(key.engine).load(key)
            val current = state(key) ?: error("会话不存在")
            val options = when {
                key.engine.isCodexFamily -> codexFor(key.engine).nativeCliOptions(key)
                key.engine.isClaudeFamily -> claudeFor(key.engine).resumeOptions(key, forTerminal = true)
                key.engine.isAntigravityFamily -> {
                    val provider = hub.providerPayload(key.engine.id, current.providerId, current.model)
                    if (provider != null) syncProvidersNow()
                    hub.syncNetworkConfig()
                    jsonOf("provider" to provider, "model" to current.model, "effort" to current.effort,
                        "mode" to current.permissionMode, "remoteSessionId" to current.remoteSessionId,
                        "additionalDirectories" to JSONArray(current.additionalDirectories),
                        "apiKey" to if (provider == null) settings.antigravityApiKey() else null)
                }
                else -> JSONObject()
            }
            if (!options.has("cwd")) options.put("cwd", current.summary.cwd ?: settings.state.value.defaultCwd)
            options.put("agentId", key.engine.id).put("sessionId", key.id)
        }
    }
    fun setCodexApproval(key: ConversationKey, policy: String, reviewer: String = "user") {
        require(policy in CODEX_APPROVAL_POLICIES && reviewer in CODEX_APPROVAL_REVIEWERS)
        update(key) { it.copy(approvalPolicy = policy, approvalsReviewer = reviewer) }
        persistOptions(key)
        if (key.engine.isCodexFamily && state(key)?.running == true) {
            scope.launch { codexFor(key.engine).updateActiveTurnSettings(key, approvalsReviewer = reviewer) }
        }
    }

    fun setReasoningSummary(key: ConversationKey, summary: String) = launchOperation("切换推理摘要失败") {
        require(summary in REASONING_SUMMARIES)
        if (key.engine.isClaudeFamily) claudeFor(key.engine).setReasoningSummary(key, summary)
        else {
            update(key) { it.copy(reasoningSummary = summary) }
            if (key.engine.isCodexFamily && state(key)?.running == true) {
                codexFor(key.engine).updateActiveTurnSettings(key, summary = summary)
            }
        }
        persistOptions(key)
    }

    fun setServiceTier(key: ConversationKey, tier: String?) = launchOperation("切换速度档位失败") {
        require(key.engine.isCodexFamily) { "仅 Codex 会话支持速度档位" }
        codexFor(key.engine).setServiceTier(key, tier)
    }

    /** 删除全局自定义推理强度，并同步清理已打开会话中不再受支持的残留引用与网关路由。 */
    fun removeCustomReasoningEffort(value: String) {
        settings.removeCustomReasoningEffort(value)
        val st = settings.state.value
        val staleKeys = conversationsFlow.value.values.filter { conv ->
            if (conv.effort?.equals(value, ignoreCase = true) != true) return@filter false
            val provider = st.provider(conv.providerId)
            val model = conv.model.orEmpty()
            val explicitlyKept = provider != null && provider.hasExplicitEfforts(model) &&
                provider.reasoningEffortsFor(model).any { it.equals(value, ignoreCase = true) }
            !explicitlyKept
        }.map { it.summary.key }
        for (key in staleKeys) {
            update(key) { it.copy(effort = null) }
            persistOptions(key)
            val pid = state(key)?.providerId
            if (key.engine.isCodexFamily && pid != null) {
                scope.launch {
                    runCatching { codexFor(key.engine).patchGatewayRouteOptions(key, pid, state(key)?.serviceTier, null) }
                }
            }
        }
    }

    /** 删除全局自定义速度档位，并同步清理已打开会话中不再受支持的残留引用与网关路由。 */
    fun removeCustomServiceTier(value: String) {
        settings.removeCustomServiceTier(value)
        val st = settings.state.value
        val staleKeys = conversationsFlow.value.values.filter { conv ->
            if (conv.serviceTier?.equals(value, ignoreCase = true) != true) return@filter false
            val provider = st.provider(conv.providerId)
            val model = conv.model.orEmpty()
            val explicitlyKept = provider != null && provider.hasExplicitServiceTiers(model) &&
                provider.serviceTiersFor(model).any { it.id.equals(value, ignoreCase = true) }
            !explicitlyKept
        }.map { it.summary.key }
        for (key in staleKeys) {
            update(key) { it.copy(serviceTier = null) }
            persistOptions(key)
            val pid = state(key)?.providerId
            if (key.engine.isCodexFamily && pid != null) {
                scope.launch {
                    runCatching { codexFor(key.engine).patchGatewayRouteOptions(key, pid, null, state(key)?.effort) }
                }
            }
        }
    }

    fun setCollaborationMode(key: ConversationKey, mode: String) {
        val clean = mode.trim()
        require(key.engine.isCodexFamily && clean.isNotBlank() && clean.length <= 64)
        update(key) { it.copy(collaborationMode = clean) }
        persistOptions(key)
    }

    /** 列举全部三大引擎的已归档会话（Codex / Claude / Antigravity）。 */
    suspend fun listAllArchived(): List<ConversationSummary> {
        val out = mutableListOf<ConversationSummary>()
        runCatching { out += codex.listArchived() }
        runCatching { out += claude.listArchived() }
        runCatching {
            val res = runtime.hubRequest("sessions/list", jsonOf("includeArchived" to true))
            val arr = res.optJSONArray("sessions")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    if (!s.optBoolean("archived", false)) continue
                    val agentId = s.str("agentId")?.takeIf { it.isNotBlank() } ?: continue
                    val id = s.str("id")?.takeIf { it.isNotBlank() } ?: continue
                    val known = AgentCatalog.find(agentId)
                    val label = known?.name ?: s.str("driverName") ?: agentId
                    out += ConversationSummary(
                        key = ConversationKey(EngineKind(agentId, label), id),
                        title = s.str("title") ?: "新会话",
                        preview = s.optString("preview"),
                        cwd = s.str("cwd"),
                        updatedAt = normalizeTime(s.optLong("updatedAt", System.currentTimeMillis())),
                        archived = true,
                    )
                }
            }
        }
        return out.sortedByDescending { it.updatedAt }
    }

    fun setFastMode(key: ConversationKey, enabled: Boolean?) = launchOperation("切换快速模式失败") {
        require(key.engine.isClaudeFamily)
        claudeFor(key.engine).setFastMode(key, enabled)
        persistOptions(key)
    }

    fun setWebSearch(key: ConversationKey, mode: String?) = launchOperation("切换网页搜索失败") {
        when {
            // Codex only reads web_search at thread/start; mid-session changes only update state for resume/fork.
            key.engine.isCodexFamily -> {
                require(mode == null || mode in CODEX_WEB_SEARCH_MODES) { "Codex 网页搜索仅支持默认、关闭、缓存、索引或实时" }
                update(key) { it.copy(webSearch = mode) }
            }
            key.engine.isClaudeFamily -> claudeFor(key.engine).setWebSearch(key, mode)
            else -> throw IllegalArgumentException("当前引擎暂不支持网页搜索配置")
        }
        persistOptions(key)
    }

    /**
     * 按目标引擎与服务商解析模型列表（供子代理委派、设置与审批卡复用）：
     * - [providerId] == null：遵循该引擎在设置中的默认服务商；
     * - [providerId] == ""：强制查询官方内置服务商模型；
     * - 其他非空值：查询指定启用中的自定义服务商模型。
     */
    suspend fun modelsForEngine(engine: EngineKind, providerId: String?): List<ModelOption> {
        val st = settings.state.value
        val effectiveProviderId = when (providerId) {
            null -> st.defaultProviderIdFor(engine)
            "" -> null
            else -> providerId
        }
        val ready = runtime.snapshot.value.ready
        suspend fun catalogOr(fallback: List<ModelOption> = emptyList(), fetch: suspend () -> List<ModelOption>): List<ModelOption> =
            try { fetch() } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { fallback }
        if (effectiveProviderId != null) {
            val provider = st.provider(effectiveProviderId)?.takeIf { it.enabled } ?: return emptyList()
            val fallback = provider.configuredModels(
                extraCustomEfforts = st.customReasoningEfforts,
                extraCustomTiers = st.customServiceTiers,
            )
            if (engine.isCodexFamily && ready) {
                return catalogOr(fallback) { codexFor(engine).modelsForProvider(provider.id) }
            }
            return fallback
        }
        return when {
            engine.isCodexFamily -> if (ready) catalogOr { codexFor(engine).modelsForProvider(null) } else emptyList()
            engine.isClaudeFamily -> if (ready) catalogOr { claudeFor(engine).modelsForProvider(null) } else emptyList()
            engine.isAntigravityFamily -> {
                val cached = hub.globalModelsOf(engine.id).ifEmpty { hub.globalModelsOf("antigravity") }
                if (cached.isNotEmpty()) cached
                else if (ready) catalogOr { hub.fetchAgyCatalog() } else emptyList()
            }
            else -> {
                val cached = hub.globalModelsOf(engine.id)
                if (cached.isNotEmpty()) cached
                else conversations.value.keys.firstOrNull { it.engine.id == engine.id }?.let { hub.modelsOf(it) }.orEmpty()
            }
        }
    }

    suspend fun rewindClaudeFiles(key: ConversationKey, userMessageId: String, dryRun: Boolean): RewindPreviewResult =
        claudeFor(key.engine).rewindFiles(key, userMessageId, dryRun)

    fun setPermissionMode(key: ConversationKey, mode: String) = launchOperation("切换权限模式失败") {
        if (key.engine.isClaudeFamily) {
            claudeFor(key.engine).setPermissionMode(key, mode)
            persistOptions(key)
        } else if (AgentCatalog.capabilitiesOf(key.engine).modes) {
            hub.adapterFor(key.engine).setMode(key, mode)
            persistOptions(key)
        }
    }

    fun setBypassPermissions(key: ConversationKey, enabled: Boolean) = launchOperation("切换执行权限失败") {
        adapter(key.engine).setBypassPermissions(key, enabled)
        persistOptions(key)
    }
    fun compact(key: ConversationKey) = launchOperation("压缩上下文失败") {
        adapter(key.engine).compact(key)
        notify("已开始压缩上下文")
    }
    suspend fun fork(key: ConversationKey): ConversationKey? = adapter(key.engine).fork(key)
        ?.also(::persistOptions)
    fun startReview(key: ConversationKey, instructions: String? = null) = launchOperation("发起代码审查失败") {
        adapter(key.engine).startReview(key, instructions)
    }
    fun interrupt(key: ConversationKey) = launchOperation("中断失败") {
        if (!stoppingConversations.add(key)) return@launchOperation
        try {
            (runtime.app as? com.galiais.agent.GaliaisApplication)?.mobileUse
                ?.cancelPendingSelfBuildInstall("已中断当前任务，已取消待执行的自动安装")
            if (!delegation.cancelConversation(key)) {
                adapter(key.engine).interrupt(key)
                delegation.confirmInterrupted(key)
            }
        } finally { stoppingConversations.remove(key) }
    }
    fun cancelDelegation(parent: ConversationKey, itemId: String? = null) =
        launchOperation("取消委派失败") { delegation.cancel(parent, itemId) }
    private suspend fun handleDaemonRecovery(event: EngineEvent) {
        val channel = event.params.optString("channel")
        if (event.method == "galiais/daemonRestarting") {
            when (channel) {
                "gateway" -> syncedProvidersFingerprint = null
                "codex" -> codex.reset()
                "claude" -> claude.reset()
                "agent-hub" -> { hub.reset(); envSsh.resetRuntimeState() }
            }
            fun affected(kind: EngineKind) = kind.id == channel ||
                (channel == "agent-hub" && kind.id !in setOf("codex", "claude"))
            requestsFlow.value = requestsFlow.value.filterNot { affected(it.engine) }
            flushAllStreamingDeltas()
            conversationsFlow.value.keys.filter { affected(it.engine) }.forEach { key ->
                if (key == activeConversationKey || state(key)?.running == true) {
                    recoveryReloadKeys[channel] = recoveryReloadKeys[channel].orEmpty() + key
                }
                loadingJobs.remove(key)?.cancel()
                loadedOrder.remove(key)
                update(key) { it.copy(running = false, activeTurnId = null, loaded = false,
                    items = it.items.map { item -> item.finishStreaming(System.currentTimeMillis()) },
                    loadingEarlier = false, historyCursor = null) }
                upsertItem(key, TimelineItem.Notice("engine-restarted", "引擎已重启，请核对上一轮执行结果", error = true))
            }
        } else {
            if (channel == "gateway" || channel == "codex") syncProviderConfigurations(force = true)
            if (channel == "gateway") hub.configureAndProbe()
            if (channel == "agent-hub") {
                hub.configureAndProbe()
                envSsh.syncAllOnReady()
                extensions.syncNow()
                syncSelfBuildConfigNow()
            }
            refresh()
            recoveryReloadKeys.remove(channel).orEmpty().forEach { open(it, reload = true) }
        }
    }

    /** 将自定义服务商的凭据与路由组同步到本地网关。 */
    suspend fun syncProvidersNow(force: Boolean = false) = providerSyncMutex.withLock {
        if (!runtime.snapshot.value.ready) return@withLock
        val st = settings.state.value
        val list = st.providers
        val payload = JSONArray().apply {
            list.forEach { p -> put(p.toGatewayJson(settings.providerApiKey(p.id), settings.providerApiKeys(p.id))) }
        }
        val groupsPayload = JSONArray().apply { st.routingGroups.forEach { put(it.toJson()) } }
        val endpointTag = runtime.gatewayEndpoint?.let { "${it.first}:${it.second}" }.orEmpty()
        val fp = "$endpointTag|$payload|$groupsPayload"
        if (!force && fp == syncedProvidersFingerprint) return@withLock
        runtime.gatewayRequest("providers/sync", jsonOf("providers" to payload, "routingGroups" to groupsPayload))
        syncedProvidersFingerprint = fp
    }

    internal suspend fun syncProviderConfigurations(force: Boolean = false) {
        if (!runtime.snapshot.value.ready) return
        syncProvidersNow(force)
        val st = settings.state.value
        val groups = st.routingGroups.filter { it.targets.isNotEmpty() }.mapNotNull { st.provider(it.virtualProviderId) }
        val allProviders = st.providers + groups
        val failures = mutableListOf<String>()
        val targets = listOf(codex) + clonedNativeAdapters.values.filterIsInstance<CodexEngine>()
        for (adapter in targets) {
            try {
                adapter.syncProviders(allProviders)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                failures += "${adapter.kind.label}：${e.message ?: "同步失败"}"
            }
        }
        if (failures.isNotEmpty()) {
            throw IllegalStateException("部分 Codex 实例同步服务商失败：${failures.joinToString("；")}")
        }
    }

    fun syncProviders(force: Boolean = false) = launchOperation("同步自定义服务商失败") { syncProviderConfigurations(force) }

    suspend fun fetchRemoteModels(provider: CustomProvider, apiKeyOverride: String?): List<String> {
        val key = apiKeyOverride?.trim()?.takeIf { it.isNotEmpty() } ?: settings.providerApiKey(provider.id)
        val pool = if (apiKeyOverride?.isNotBlank() == true) listOf(apiKeyOverride.trim()) else settings.providerApiKeys(provider.id)
        val result = runtime.gatewayRequest("providers/listModels", jsonOf("provider" to provider.toGatewayJson(key, pool)))
        return result.arr("models").strings()
    }

    suspend fun detectProvider(provider: CustomProvider, apiKeyOverride: String?, apiKeysPoolOverride: List<String>? = null): JSONObject {
        val pool = apiKeysPoolOverride ?: if (apiKeyOverride?.isNotBlank() == true) listOf(apiKeyOverride.trim()) else settings.providerApiKeys(provider.id)
        val key = if (apiKeysPoolOverride?.isEmpty() == true) null
            else apiKeyOverride?.trim()?.takeIf { it.isNotEmpty() } ?: pool.firstOrNull() ?: settings.providerApiKey(provider.id)
        return runtime.gatewayRequest("providers/detect", jsonOf("provider" to provider.toGatewayJson(key, pool)))
    }

    suspend fun testProvider(provider: CustomProvider, apiKeyOverride: String?, apiKeysPoolOverride: List<String>? = null): JSONObject {
        val pool = apiKeysPoolOverride ?: if (apiKeyOverride?.isNotBlank() == true) listOf(apiKeyOverride.trim()) else settings.providerApiKeys(provider.id)
        val key = if (apiKeysPoolOverride?.isEmpty() == true) null
            else apiKeyOverride?.trim()?.takeIf { it.isNotEmpty() } ?: pool.firstOrNull() ?: settings.providerApiKey(provider.id)
        return runtime.gatewayRequest("providers/test", jsonOf("provider" to provider.toGatewayJson(key, pool)))
    }

    suspend fun pingProvider(provider: CustomProvider, apiKeyOverride: String?, modelOverride: String? = null, apiKeysPoolOverride: List<String>? = null): JSONObject {
        val pool = apiKeysPoolOverride ?: if (apiKeyOverride?.isNotBlank() == true) listOf(apiKeyOverride.trim()) else settings.providerApiKeys(provider.id)
        val key = if (apiKeysPoolOverride?.isEmpty() == true) null
            else apiKeyOverride?.trim()?.takeIf { it.isNotEmpty() } ?: pool.firstOrNull() ?: settings.providerApiKey(provider.id)
        return runtime.gatewayRequest(
            "providers/ping",
            jsonOf(
                "provider" to provider.toGatewayJson(key, pool),
                "model" to (modelOverride?.takeIf { it.isNotBlank() } ?: provider.models.firstOrNull()),
            ),
        )
    }

    suspend fun fetchProviderHealth(): Map<String, ProviderHealthSnapshot> {
        if (!runtime.snapshot.value.ready) return emptyMap()
        val res = runtime.gatewayRequest("providers/health")
        val mapObj = res.optJSONObject("providers") ?: return emptyMap()
        return buildMap {
            mapObj.keys().forEach { pid ->
                val item = mapObj.optJSONObject(pid) ?: return@forEach
                put(
                    pid,
                    ProviderHealthSnapshot(
                        providerId = pid,
                        enabled = item.optBoolean("enabled", true),
                        keyCount = item.optInt("keyCount", 0),
                        coolingCount = item.optInt("coolingCount", 0),
                        maxCooldownSec = item.optInt("maxCooldownSec", 0),
                        learnedAnthropicAuth = item.str("learnedAnthropicAuth"),
                        learnedZhipuCoding = item.optBoolean("learnedZhipuCoding", false),
                    ),
                )
            }
        }
    }

    private fun parseBalanceSnapshot(obj: JSONObject?): ProviderBalanceSnapshot {
        if (obj == null) return ProviderBalanceSnapshot()
        return ProviderBalanceSnapshot(
            ok = obj.optBoolean("ok", false),
            display = obj.optString("display", ""),
            source = obj.optString("source", ""),
            unlimited = obj.optBoolean("unlimited", false),
            amount = if (obj.has("amount") && !obj.isNull("amount")) obj.optDouble("amount").takeIf { it.isFinite() } else null,
            currency = obj.optString("currency", "USD"),
            error = obj.optString("error", ""),
            unsupported = obj.optBoolean("unsupported", false),
            updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
        )
    }

    suspend fun fetchProviderBalance(
        provider: CustomProvider,
        apiKeyOverride: String? = null,
        apiKeysPoolOverride: List<String>? = null,
        force: Boolean = false,
    ): ProviderBalanceSnapshot {
        val pool = apiKeysPoolOverride ?: if (apiKeyOverride?.isNotBlank() == true) listOf(apiKeyOverride.trim()) else settings.providerApiKeys(provider.id)
        val key = if (apiKeysPoolOverride?.isEmpty() == true) null
            else apiKeyOverride?.trim()?.takeIf { it.isNotEmpty() } ?: pool.firstOrNull() ?: settings.providerApiKey(provider.id)
        val res = runtime.gatewayRequest(
            "providers/balance",
            jsonOf("provider" to provider.toGatewayJson(key, pool), "force" to force),
        )
        return parseBalanceSnapshot(res)
    }

    suspend fun fetchAllProviderBalances(force: Boolean = false): Map<String, ProviderBalanceSnapshot> {
        if (!runtime.snapshot.value.ready) return emptyMap()
        val res = runtime.gatewayRequest("providers/balance", jsonOf("force" to force))
        val mapObj = res.optJSONObject("balances") ?: return emptyMap()
        return buildMap {
            mapObj.keys().forEach { pid ->
                put(pid, parseBalanceSnapshot(mapObj.optJSONObject(pid)))
            }
        }
    }

    suspend fun probeProviderMatrix(
        provider: CustomProvider,
        apiKeyOverride: String? = null,
        apiKeysPoolOverride: List<String>? = null,
        models: List<String>? = null,
    ): JSONObject {
        val pool = apiKeysPoolOverride ?: if (apiKeyOverride?.isNotBlank() == true) listOf(apiKeyOverride.trim()) else settings.providerApiKeys(provider.id)
        val key = if (apiKeysPoolOverride?.isEmpty() == true) null
            else apiKeyOverride?.trim()?.takeIf { it.isNotEmpty() } ?: pool.firstOrNull() ?: settings.providerApiKey(provider.id)
        return runtime.gatewayRequest(
            "providers/probeMatrix",
            jsonOf(
                "provider" to provider.toGatewayJson(key, pool),
                "models" to if (models.isNullOrEmpty()) null else JSONArray(models),
            ),
        )
    }

    suspend fun probeProviderKeyModels(
        provider: CustomProvider,
        apiKeyOverride: String? = null,
        apiKeysPoolOverride: List<String>? = null,
    ): JSONObject {
        val pool = apiKeysPoolOverride ?: if (apiKeyOverride?.isNotBlank() == true) listOf(apiKeyOverride.trim()) else settings.providerApiKeys(provider.id)
        val key = if (apiKeysPoolOverride?.isEmpty() == true) null
            else apiKeyOverride?.trim()?.takeIf { it.isNotEmpty() } ?: pool.firstOrNull() ?: settings.providerApiKey(provider.id)
        return runtime.gatewayRequest(
            "providers/probeKeyModels",
            jsonOf("provider" to provider.toGatewayJson(key, pool)),
        )
    }

    suspend fun diagnoseProvider(
        provider: CustomProvider,
        apiKeyOverride: String? = null,
        apiKeysPoolOverride: List<String>? = null,
        modelOverride: String? = null,
    ): JSONObject {
        val pool = apiKeysPoolOverride ?: if (apiKeyOverride?.isNotBlank() == true) listOf(apiKeyOverride.trim()) else settings.providerApiKeys(provider.id)
        val key = if (apiKeysPoolOverride?.isEmpty() == true) null
            else apiKeyOverride?.trim()?.takeIf { it.isNotEmpty() } ?: pool.firstOrNull() ?: settings.providerApiKey(provider.id)
        return runtime.gatewayRequest(
            "providers/diagnose",
            jsonOf(
                "provider" to provider.toGatewayJson(key, pool),
                "model" to modelOverride?.takeIf { it.isNotBlank() },
            ),
        )
    }

    suspend fun resetProviderCooldowns(providerId: String? = null): JSONObject {
        return runtime.gatewayRequest("providers/resetCooldowns", jsonOf("providerId" to providerId))
    }

    fun moveProvider(id: String, delta: Int) {
        settings.moveProvider(id, delta)
        if (runtime.snapshot.value.ready) syncProviders()
    }

    fun saveProvider(provider: CustomProvider, apiKey: String?, clearKey: Boolean = false, apiKeysPool: List<String>? = null) {
        settings.saveProvider(provider, apiKey, clearKey, apiKeysPool)
        if (runtime.snapshot.value.ready) syncProviders()
    }

    fun deleteProvider(id: String) {
        settings.deleteProvider(id)
        if (runtime.snapshot.value.ready) syncProviders()
    }

    fun saveRoutingGroup(group: RoutingGroup) {
        settings.saveRoutingGroup(group)
        if (runtime.snapshot.value.ready) syncProviders()
    }

    fun deleteRoutingGroup(id: String) {
        settings.deleteRoutingGroup(id)
        if (runtime.snapshot.value.ready) syncProviders()
    }

    fun setProvider(
        key: ConversationKey,
        providerId: String?,
        model: String?,
        onMigrated: (ConversationKey) -> Unit = {},
        onFinished: () -> Unit = {},
    ) = scope.launch {
        var acquired = false
        try {
            ensureUserCanModify(key)
            check(switchingProviders.add(key)) { "服务商正在切换" }
            acquired = true
            check(key !in sending && state(key)?.reverting != true && state(key)?.running != true) { "请先结束当前操作" }
            loadingJobs[key]?.join()
            val nextKey = withEngineOperation(key.engine.id) {
                check(state(key) != null) { "会话不存在" }
                check(state(key)?.running != true && requests.value.none { it.conversation == key }) { "请先结束当前任务或处理待审批请求" }
                adapter(key.engine).setProvider(key, providerId, model)
            }
            persistOptions(nextKey)
            val targetName = providerId?.let { settings.state.value.provider(it)?.name ?: it } ?: when (key.engine.id) {
                "codex" -> "OpenAI 官方"
                "claude" -> "Anthropic 官方"
                "antigravity" -> "Google 官方"
                else -> "官方配置"
            }
            if (nextKey != key) {
                onMigrated(nextKey)
                notify("已切换服务商为「$targetName」（已保留会话上下文）")
            } else {
                notify("已切换服务商为「$targetName」")
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Log.w("GALIAIS", "切换服务商失败", error)
            notify("切换服务商失败：${error.message ?: error.javaClass.simpleName}")
        } finally {
            if (acquired) switchingProviders.remove(key)
            onFinished()
        }
    }
    fun setModel(key: ConversationKey, model: String?) = launchOperation("切换模型失败") {
        ensureUserCanModify(key)
        withEngineOperation(key.engine.id) {
            ensureUserCanModify(key)
            check(state(key) != null && state(key)?.running != true && key !in switchingProviders) { "请等待当前操作完成" }
            adapter(key.engine).setModel(key, model)
            persistOptions(key)
        }
    }
    fun setEffort(key: ConversationKey, effort: String?) = launchOperation("切换推理强度失败") {
        ensureUserCanModify(key)
        withEngineOperation(key.engine.id) {
            ensureUserCanModify(key)
            adapter(key.engine).setEffort(key, effort)
            persistOptions(key)
        }
    }
    fun rename(key: ConversationKey, title: String) = launchOperation("重命名失败") {
        adapter(key.engine).rename(key, title)
        update(key) { it.copy(summary = it.summary.copy(title = title)) }
    }
    fun delete(key: ConversationKey) = launchOperation("删除失败") {
        check(stoppingConversations.add(key)) { "会话正在停止或删除，请稍候" }
        try {
            delegation.cancelConversation(key)
            adapter(key.engine).delete(key)
            executionPlanWrites.withLock { withContext(Dispatchers.IO) { executionPlans.delete(key) } }
            snapshotSaveJobs.remove(key)?.cancel()
            withContext(Dispatchers.IO) { snapshotCache.delete(key) }
            settings.removeConversationOptions(key)
            arenaGroupsFlow.value = arenaGroupsFlow.value
                .mapValues { (_, list) -> list.filterNot { it == key } }
                .filterValues { it.size >= 2 }
            remove(key)
            delegation.confirmInterrupted(key)
        } finally { stoppingConversations.remove(key) }
    }

    /** 将 Android 端本机 APK 自迭代配置（默认关闭）同步到 Agent Hub 运行时持久层。 */
    suspend fun syncSelfBuildConfigNow() {
        if (!runtime.hubAvailable) return
        runtime.hubRequest("selfBuild/saveConfig", settings.state.value.selfBuild.toJson(), timeoutMs = 15_000)
    }

    /** 将整个会话时间线导出为整洁的 Markdown 文档，方便复制或保存归档。 */
    suspend fun exportMarkdown(key: ConversationKey): String {
        val snapshot = state(key) ?: return ""
        val state = completeHistory(snapshot)
        return withContext(Dispatchers.Default) { formatMarkdown(state) }
    }

    private fun formatMarkdown(state: ConversationState): String {
        val key = state.summary.key
        val sb = StringBuilder()
        sb.appendLine("# ${state.summary.title}")
        sb.appendLine()
        sb.appendLine("- **引擎**：${key.engine.label}")
        state.model?.let { sb.appendLine("- **模型**：`$it`") }
        state.summary.cwd?.let { sb.appendLine("- **工作目录**：`$it`") }
        state.tokenUsage?.let { sb.appendLine("- **Token 用量**：${it.compactLabel()}") }
        sb.appendLine()
        sb.appendLine("---")
        sb.appendLine()
        for (item in state.items) {
            when (item) {
                is TimelineItem.UserMessage -> {
                    sb.appendLine("## 用户")
                    if (item.imageCount > 0) sb.appendLine("_（附带 ${item.imageCount} 张图片）_")
                    sb.appendLine(item.text)
                    sb.appendLine()
                }
                is TimelineItem.AgentMessage -> {
                    sb.appendLine("## ${key.engine.label}")
                    sb.appendLine(item.text)
                    sb.appendLine()
                }
                is TimelineItem.Reasoning -> {
                    if (item.summaryText.isNotBlank()) {
                        sb.appendLine("<details><summary>推理摘要</summary>")
                        sb.appendLine()
                        sb.appendLine(item.summaryText)
                        sb.appendLine()
                        sb.appendLine("</details>")
                        sb.appendLine()
                    }
                }
                is TimelineItem.Plan -> {
                    sb.appendLine("### 执行计划")
                    sb.appendLine(item.text)
                    sb.appendLine()
                }
                is TimelineItem.CommandRun -> {
                    sb.appendLine("### 终端命令 `${item.command}`" + (item.exitCode?.let { " (exit $it)" } ?: ""))
                    if (item.output.isNotBlank()) {
                        sb.appendLine("```")
                        sb.appendLine(item.output.takeLast(8000))
                        sb.appendLine("```")
                    }
                    sb.appendLine()
                }
                is TimelineItem.FileEdit -> {
                    sb.appendLine("### 文件修改")
                    for (c in item.changes) {
                        sb.appendLine("#### `${c.path}` (${c.kind})")
                        sb.appendLine("```diff")
                        sb.appendLine(c.diff)
                        sb.appendLine("```")
                    }
                    sb.appendLine()
                }
                is TimelineItem.ToolCall -> {
                    sb.appendLine("### 工具调用 `${item.name}`")
                    if (item.input.isNotBlank()) {
                        sb.appendLine("```json")
                        sb.appendLine(item.input.take(4000))
                        sb.appendLine("```")
                    }
                    sb.appendLine()
                }
                is TimelineItem.Delegation -> {
                    val heading = item.description?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                    sb.appendLine("### 跨 Agent 委派 → ${item.target.label}$heading")
                    val meta = buildList {
                        item.model?.takeIf { it.isNotBlank() }?.let { add("模型：$it") }
                        item.effort?.takeIf { it.isNotBlank() }?.let { add("强度：$it") }
                        item.durationMs?.let { add("耗时：${formatDelegationDuration(it)}") }
                        if (item.toolCount > 0) add("工具：${item.toolCount}")
                        if (item.fileEditCount > 0) add("文件：${item.fileEditCount}")
                    }
                    if (meta.isNotEmpty()) sb.appendLine("_${meta.joinToString(" · ")}_")
                    sb.appendLine(item.task)
                    item.result?.let { sb.appendLine().appendLine(it) }
                    sb.appendLine()
                }
                is TimelineItem.InteractionReceipt -> {
                    sb.appendLine("### ${item.title}")
                    for ((k, v) in item.entries) {
                        sb.appendLine("- **$k**：$v")
                    }
                    sb.appendLine()
                }
                is TimelineItem.Notice -> {
                    sb.appendLine("> ${item.text}")
                    sb.appendLine()
                }
            }
        }
        return sb.toString().trim()
    }
}
