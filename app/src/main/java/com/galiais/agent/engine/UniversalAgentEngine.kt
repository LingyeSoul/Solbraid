package com.galiais.agent.engine

import android.util.Log
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.Proxy
import androidx.core.content.ContextCompat
import com.galiais.agent.newId
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException

private val MULTI_NL_RE = Regex("\n{3,}")
private val ACP_META_RUN_PREFIX_RE = Regex("^(?:run|call|tool)_+")
private val ACP_META_TOOL_NAMES = setOf("update_steps", "update_focus", "task_boundary", "update_plan", "todowrite", "todo_write", "set_plan")
private val PROTECTED_APT_PKGS = setOf(
    "base-files", "bash", "libc6", "libc-bin", "coreutils", "dpkg", "apt", "apt-utils",
    "dash", "util-linux", "mount", "login", "passwd", "findutils", "grep", "sed", "tar",
    "gzip", "ca-certificates", "openssl", "libssl3", "libssl3t64", "openssh-client",
    "curl", "git", "nodejs", "npm", "python3", "python3-minimal", "init", "systemd",
    "sysvinit-utils", "ncurses-base", "ncurses-bin", "debianutils", "diffutils",
    "perl-base", "zlib1g", "libstdc++6", "libgcc-s1",
)

internal fun normalizeAcpMetaToolName(title: String): String =
    title.trim().lowercase().replace("-", "_").replace(Regex("\\s+"), "_").replace(ACP_META_RUN_PREFIX_RE, "")

internal fun isAcpMetaToolTitle(title: String): Boolean =
    normalizeAcpMetaToolName(title) in ACP_META_TOOL_NAMES

internal data class HubTurnOutcome(val turnId: String?, val stopReason: String, val text: String)

/** Custom providers with explicit effort settings are authoritative; drop agent-reported tiers they never enabled. */
private fun clampEffort(settings: AppSettings, providerId: String?, model: String?, effort: String?): String? {
    val provider = settings.state.value.provider(providerId) ?: return effort
    val modelId = model.orEmpty()
    if (!provider.hasExplicitEfforts(modelId)) return effort
    val allowed = provider.reasoningEffortsFor(modelId, extraCustomEfforts = settings.state.value.customReasoningEfforts)
    return effort?.takeIf { it in allowed }
}

internal class HubTurnTracker {
    private val waiters = ConcurrentHashMap<ConversationKey, CompletableDeferred<HubTurnOutcome>>()
    private val acceptedMessageIds = ConcurrentHashMap<ConversationKey, String>()
    private val activeTurnIds = ConcurrentHashMap<ConversationKey, String>()
    private val settledTurnIds = LinkedHashSet<Pair<ConversationKey, String>>()

    @Synchronized
    fun registerWaiter(key: ConversationKey, waiter: CompletableDeferred<HubTurnOutcome>): Boolean =
        waiters.putIfAbsent(key, waiter) == null

    @Synchronized
    fun unregisterWaiter(key: ConversationKey, waiter: CompletableDeferred<HubTurnOutcome>) {
        waiters.remove(key, waiter)
    }

    @Synchronized
    fun markAccepted(key: ConversationKey, clientMessageId: String?, turnId: String?): Boolean {
        if (turnId != null && (key to turnId) in settledTurnIds) return false
        if (clientMessageId != null) acceptedMessageIds[key] = clientMessageId
        // 若同 turnId 的终态通知先于 sessions/prompt 响应到达，绝不将其复活进 activeTurnIds。
        if (turnId != null) activeTurnIds[key] = turnId
        return true
    }

    @Synchronized
    fun clearAccepted(key: ConversationKey) {
        acceptedMessageIds.remove(key)
        activeTurnIds.remove(key)
    }

    @Synchronized
    fun wasAccepted(key: ConversationKey, clientMessageId: String): Boolean =
        acceptedMessageIds[key] == clientMessageId

    @Synchronized
    fun completeTurn(key: ConversationKey, turnId: String?, outcome: HubTurnOutcome) {
        if (turnId != null && (key to turnId) in settledTurnIds) return
        if (activeTurnIds.containsKey(key) && !claimTerminal(key, turnId)) return
        // 先移除等待者再唤醒，避免恢复的调用者注册下一轮时被旧轮次清理误删。
        finishClaimed(key, outcome)
    }

    fun finishClaimed(key: ConversationKey, outcome: HubTurnOutcome) {
        waiters.remove(key)?.complete(outcome)
    }

    @Synchronized
    fun failTurn(key: ConversationKey, turnId: String?, error: Throwable) {
        if (turnId != null && (key to turnId) in settledTurnIds) return
        if (activeTurnIds.containsKey(key) && !claimTerminal(key, turnId)) return
        failClaimed(key, error)
    }

    fun failClaimed(key: ConversationKey, error: Throwable) {
        waiters.remove(key)?.completeExceptionally(error)
    }

    @Synchronized
    fun failAll(error: Throwable) {
        val pending = waiters.values.toList()
        waiters.clear()
        acceptedMessageIds.clear()
        activeTurnIds.clear()
        settledTurnIds.clear()
        pending.forEach { it.completeExceptionally(error) }
    }

    @Synchronized
    fun claimTerminal(key: ConversationKey, turnId: String?): Boolean {
        if (turnId == null || !activeTurnIds.remove(key, turnId)) return false
        if (!settledTurnIds.add(key to turnId)) return false
        if (settledTurnIds.size > 1024) settledTurnIds.remove(settledTurnIds.first())
        // 受理凭据保留到下一次提交：完成通知可能先于 sessions/prompt 响应到达。
        return true
    }
}

internal fun hasTurnProgressedBeyond(items: List<TimelineItem>, clientMessageId: String): Boolean {
    val userIndex = items.indexOfLast { it.id == clientMessageId }
    return userIndex >= 0 && items.asSequence().drop(userIndex + 1).any { it !is TimelineItem.Notice }
}

internal fun shouldSynthesizeCompletedAgentMessage(items: List<TimelineItem>, finalText: String): Boolean {
    if (finalText.isBlank()) return false
    val userIndex = items.indexOfLast { it is TimelineItem.UserMessage }
    return items.asSequence().drop(userIndex + 1).none { it is TimelineItem.AgentMessage && it.text.isNotBlank() }
}

internal enum class TurnSubmitFailureAction { HANDOFF_TO_EVENT_STREAM, FAIL_AFTER_DELIVERY, ROLLBACK_AND_RESTORE_DRAFT }

internal fun classifyTurnSubmitFailure(alreadyAccepted: Boolean, error: Throwable): TurnSubmitFailureAction = when {
    alreadyAccepted && error is TimeoutException -> TurnSubmitFailureAction.HANDOFF_TO_EVENT_STREAM
    alreadyAccepted -> TurnSubmitFailureAction.FAIL_AFTER_DELIVERY
    else -> TurnSubmitFailureAction.ROLLBACK_AND_RESTORE_DRAFT
}

internal fun resolvePromptHandshakeTimeoutMs(hubSupportsAsyncPrompt: Boolean): Long =
    if (hubSupportsAsyncPrompt) 60_000L else com.galiais.agent.CliRpcConnection.NO_TIMEOUT_MS

/** Parse one agent slash-command payload, keeping native aliases such as `skill:pua`. */
internal fun parseAgentSlashCommand(command: JSONObject): SlashCommand? {
    val name = command.str("name")?.removePrefix("/")?.takeIf { it.isNotBlank() } ?: return null
    val hint = command.str("argumentHint")?.takeIf { it.isNotBlank() }
        ?: command.optJSONObject("input")?.str("hint")?.takeIf { it.isNotBlank() }
        ?: ""
    return SlashCommand(
        name = name,
        description = command.optString("description"),
        argumentHint = hint,
        aliases = command.optJSONArray("aliases")?.strings().orEmpty(),
    )
}

/**
 * 手机版 Agent Harness 核心控制器：对接虚拟机内 `agent-hub.mjs`，统一调度所有外部
 * ACP（Antigravity CLI / Gemini CLI / OpenCode / Goose 等）与通用 CLI 桥接（NDJSON / Exec-Stream）Agent。
 */
class AgentHubController(val repo: ConversationRepository) {
    private val runtime get() = repo.runtime
    private val settings get() = repo.settings
    internal val turnTracker = HubTurnTracker()

    private val statusesFlow = MutableStateFlow<Map<String, AgentRuntimeStatus>>(emptyMap())
    val statuses: StateFlow<Map<String, AgentRuntimeStatus>> = statusesFlow.asStateFlow()

    private val installLogsFlow = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val installLogs: StateFlow<Map<String, List<String>>> = installLogsFlow.asStateFlow()

    private val authStatesFlow = MutableStateFlow<Map<String, AgentAuthState>>(emptyMap())
    val authStates: StateFlow<Map<String, AgentAuthState>> = authStatesFlow.asStateFlow()

    private val authCompletedVersionFlow = MutableStateFlow(0)
    /** 任意 CLI 交互式 OAuth 授权成功后递增，驱动界面隐藏登录面板并刷新账号与模型目录。 */
    val authCompletedVersion: StateFlow<Int> = authCompletedVersionFlow.asStateFlow()

    private val usageLedgerVersionFlow = MutableStateFlow(0L)
    /** 账本任意新请求落盘（直连 Codex/Claude/Antigravity/外部 Agent 或本地网关跨进程写入）后立即递增。 */
    val usageLedgerVersion: StateFlow<Long> = usageLedgerVersionFlow.asStateFlow()

    private val accountSwitchVersionFlow = MutableStateFlow(0L)
    /** 任意多账号池切换、入池、回滚、移除或登出完成后递增，用于失效全局额度缓存并触发实时刷新。 */
    val accountSwitchVersion: StateFlow<Long> = accountSwitchVersionFlow.asStateFlow()

    val terminals = TerminalRepository(runtime, repo.scope) { ssh ->
        repo.envSsh.syncBeforeLaunch()
        if (ssh) repo.envSsh.syncSshNow()
    }

    private val cloneLogsFlow = MutableStateFlow<List<String>>(emptyList())
    val cloneLogs: StateFlow<List<String>> = cloneLogsFlow.asStateFlow()

    private val listeningPortsFlow = MutableStateFlow<List<Int>>(emptyList())
    val listeningPorts: StateFlow<List<Int>> = listeningPortsFlow.asStateFlow()

    val portForwarder = PortForwardManager(this)

    private val dynamicCommands = mutableMapOf<ConversationKey, List<SlashCommand>>()
    private val availableModels = mutableMapOf<ConversationKey, List<ModelOption>>()
    private val globalModels = mutableMapOf<String, List<ModelOption>>()
    private val agyAgentsCache = mutableListOf<Pair<String, String>>()
    private val availableModes = mutableMapOf<ConversationKey, List<Pair<String, String>>>()
    private val configOptions = mutableMapOf<ConversationKey, List<AcpConfigOption>>()
    private val userStreams = mutableMapOf<ConversationKey, AcpUserStream>()
    private val activeStreamMsgId = mutableMapOf<ConversationKey, String>()
    private val activeThoughtMsgId = mutableMapOf<ConversationKey, String>()
    private val interceptedMetaTools = mutableMapOf<ConversationKey, AcpPlanToolTracker>()
    private val commandStartedAt = mutableMapOf<String, Long>()
    private val terminalAcpCalls = mutableMapOf<ConversationKey, MutableSet<String>>()
    private val adapters = mutableMapOf<String, UniversalAgentAdapter>()
    private val networkMutex = Mutex()
    private val aptMutex = Mutex()
    private val activeAptProcess = java.util.concurrent.atomic.AtomicReference<Process?>(null)
    private val activeAptPgid = java.util.concurrent.atomic.AtomicLong(0L)

    private fun contextWindowFor(providerId: String?, model: String?): Long? =
        settings.state.value.provider(providerId)?.capabilityFor(model.orEmpty())?.contextWindow

    private fun killAptProcessGroup(pgid: Long, proc: Process?) {
        if (pgid > 1L) {
            runCatching {
                val p = com.galiais.agent.RootShell.process(
                    "kill -TERM -- -$pgid 2>/dev/null || true; sleep 0.5 2>/dev/null || sleep 1; kill -KILL -- -$pgid 2>/dev/null || true",
                ).start()
                p.waitFor(4, java.util.concurrent.TimeUnit.SECONDS)
                runCatching { p.destroyForcibly() }
            }
        }
        runCatching { proc?.destroyForcibly() }
    }
    private val systemProxyFlow = MutableStateFlow(detectSystemProxy(runtime.app))
    val systemProxy: StateFlow<String?> = systemProxyFlow.asStateFlow()
    private var syncedNetwork: String? = null
    private var projectedNetwork: String? = null
    private data class InstallAttempt(
        val operationId: String,
        var cancelled: Boolean = false,
        var submitted: Boolean = false,
        val finished: CompletableDeferred<Unit> = CompletableDeferred(),
    )
    private val installAttempts = mutableMapOf<String, InstallAttempt>()

    init {
        // 网络监听与应用仓库同寿命，网络切换后更新系统代理、MCP 配置并立即唤醒等待网络恢复的会话。
        runtime.app.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                refreshSystemNetwork()
                notifyNetworkRecovered()
            }
            override fun onLost(network: Network) = refreshSystemNetwork()
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                refreshSystemNetwork()
                notifyNetworkRecovered()
            }
        })
        ContextCompat.registerReceiver(runtime.app, object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                refreshSystemNetwork()
                notifyNetworkRecovered()
            }
        }, IntentFilter(Proxy.PROXY_CHANGE_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
        if (runtime.claimPrimaryHubControlConsumer()) {
            runtime.onTcpOverflow = portForwarder::abortOverloadedConnection
            repo.scope.launch {
                runtime.hubEvents.collect { packet ->
                    try { handleHubPacket(packet) }
                    catch (e: Exception) { Log.w("GALIAIS", "处理 Agent Hub 事件失败", e) }
                }
            }
            repo.scope.launch(Dispatchers.IO) {
                runtime.tcpEvents.collect { packet ->
                    val params = packet.optJSONObject("params") ?: return@collect
                    val id = params.optString("connId")
                    when (packet.optString("method")) {
                        "tcp/data" -> portForwarder.onRemoteData(id, params.optString("dataBase64"), params.optLong("offset", -1))
                        "tcp/closed" -> portForwarder.onRemoteClosed(id, params.optLong("finalOffset", -1))
                    }
                }
            }
            repo.scope.launch(Dispatchers.IO) {
                runtime.hubStreamEvents.collect { packet ->
                    try {
                        val method = packet.optString("method")
                        val params = packet.optJSONObject("params") ?: JSONObject()
                        if (method == "pty/output") terminals.onPacket(method, params)
                    } catch (e: Exception) {
                        Log.w("GALIAIS", "处理 Agent Hub 流式数据事件失败", e)
                    }
                }
            }
        } else {
            Log.e("GALIAIS", "检测到重复的 AgentHubController 订阅，已拦截主事件通道注册以防止重复委派")
        }
    }

    /** 应用回到前台或系统网络恢复时立即通知 Agent Hub、协议网关与原生引擎唤醒重连任务并清理过期连接池。 */
    fun notifyNetworkRecovered() {
        NetworkRecoveryGate.notifyRecovered()
        repo.scope.launch {
            if (runtime.hubAvailable) {
                runCatching { runtime.hubRequest("network/poke", JSONObject(), 5_000) }
            }
            if (runtime.gatewayEndpoint != null) {
                runCatching { runtime.gatewayRequest("network/reset", JSONObject()) }
            }
        }
    }

    private fun refreshSystemNetwork() {
        repo.scope.launch {
            systemProxyFlow.value = detectSystemProxy(runtime.app)
            if (!runtime.snapshot.value.ready || settings.state.value.downloadNetwork.proxyMode != "system") return@launch
            try { syncNetworkConfig(refreshExtensions = true) }
            catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) { repo.notify("网络配置更新失败：${e.message ?: "请在下载设置中重试"}") }
        }
    }

    fun adapterFor(kind: EngineKind): UniversalAgentAdapter =
        adapters.getOrPut(kind.id) { UniversalAgentAdapter(this, kind) }

    data class SessionList(val sessions: List<ConversationSummary>, val unreadableCount: Int)

    suspend fun listAllSessions(): SessionList {
        val res = runtime.hubRequest("sessions/list", JSONObject())
        val activeDriverNames = repo.extensions.hostPlugins.value.drivers
            .filter { it.executable && it.id.isNotBlank() }
            .associate { it.id to it.name.ifBlank { it.id } }
        val sessions = res.getJSONArray("sessions").objects().mapNotNull { s ->
            val agentId = s.str("agentId")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val id = s.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val known = AgentCatalog.find(agentId)
            val label = known?.name ?: s.str("driverName")?.takeIf { it.isNotBlank() } ?: activeDriverNames[agentId] ?: agentId
            val engineKind = EngineKind(agentId, label)
            val delegatedHint = s.has("allowDelegation") && !s.optBoolean("allowDelegation", true)
            val parentId = s.str("parentSessionId")?.takeIf { it.isNotBlank() && it != id }
            val explicitParentKind = ConversationParentKind.fromWire(s.str("parentKind"))
            val resolvedParentKind = explicitParentKind ?: if (delegatedHint) ConversationParentKind.DELEGATION else null
            ConversationSummary(
                key = ConversationKey(engineKind, id),
                title = s.str("title") ?: "新会话",
                preview = s.optString("preview"),
                cwd = s.str("cwd") ?: DEFAULT_WORKSPACE,
                updatedAt = normalizeTime(s.optLong("updatedAt", System.currentTimeMillis())),
                running = s.optBoolean("running"),
                parent = parentId?.let { ConversationKey(engineKind, it) },
                parentKind = resolvedParentKind,
            )
        }
        return SessionList(sessions, res.optInt("unreadableCount"))
    }

    fun isInstalled(agentId: String): Boolean {
        val m = AgentCatalog.find(agentId)
        if (m != null) {
            if (m.protocol.isNative) {
                val base = AgentCatalog.baseEngineOf(m.id)
                return repo.cliUpdates.states.value[base]?.installedVersion?.isNotBlank() == true
            }
            return statusesFlow.value[agentId]?.let { it.installed && it.error == null && !it.installing } == true
        }
        val host = repo.extensions.hostPlugins.value
        return !host.safeMode && host.drivers.any { it.id == agentId && it.executable }
    }

    private fun buildNetworkPayload(override: DownloadNetworkConfig? = null): JSONObject {
        val cfg = (override ?: settings.state.value.downloadNetwork).validated()
        return cfg.toHubJson(detectSystemProxy(runtime.app))
    }

    suspend fun configureAndProbe() {
        if (!runtime.hubAvailable) return
        val gw = runtime.gatewayEndpoint
        val manifestsArr = JSONArray().apply {
            AgentCatalog.external().forEach { put(it.toJson()) }
        }
        val params = JSONObject()
            .put("manifests", manifestsArr)
            .put("network", buildNetworkPayload())
        if (gw != null) params.put("gateway", jsonOf("port" to gw.first, "token" to gw.second))
        networkMutex.withLock { runtime.hubRequest("hub/configure", params) }
        refreshStatuses()
    }

    suspend fun syncNetworkConfig(override: DownloadNetworkConfig? = null, refreshExtensions: Boolean = false) = networkMutex.withLock {
        check(runtime.snapshot.value.ready && runtime.hubAvailable) { "运行环境未就绪" }
        val payload = buildNetworkPayload(override)
        val serialized = payload.toString()
        if (syncedNetwork != serialized) {
            runtime.hubRequest("network/configure", jsonOf("network" to payload), 15_000)
            if (runtime.gatewayEndpoint != null) {
                runCatching { runtime.gatewayRequest("network/reset", JSONObject()) }
            }
            syncedNetwork = serialized
        }
        if (refreshExtensions && (projectedNetwork != serialized || override != null)) {
            repo.extensions.syncNow()
            projectedNetwork = serialized
        }
    }

    suspend fun saveDownloadNetwork(config: DownloadNetworkConfig): Unit = repo.scope.async {
        settings.setDownloadNetwork(config)
        try {
            if (runtime.snapshot.value.ready) {
                syncNetworkConfig(config, refreshExtensions = true)
                repo.notify("已保存并应用下载网络配置")
            } else {
                repo.notify("已保存，运行环境启动后生效")
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            val message = "配置已保存，应用失败：${e.message ?: "请重试"}"
            repo.notify(message)
            throw IllegalStateException(message, e)
        }
    }.await()

    private fun cancelledInstall(manifest: AgentManifest, progress: AgentInstallProgress): AgentRuntimeStatus {
        val current = statusesFlow.value[manifest.id] ?: AgentRuntimeStatus(manifest.id)
        val result = current.copy(installing = false, installError = null, installation = progress.copy(phase = AgentInstallPhase.CANCELLED))
        if (current.installation?.operationId == progress.operationId) statusesFlow.value += manifest.id to result
        repo.notify("已取消安装 ${manifest.name}")
        return result
    }

    suspend fun testDownloadNetwork(override: DownloadNetworkConfig? = null): JSONObject {
        check(runtime.hubAvailable) { "请先启动本地运行环境" }
        return runtime.hubRequest("network/test", jsonOf("network" to buildNetworkPayload(override)), 25_000)
    }

    suspend fun cancelInstall(agentId: String) {
        val current = statusesFlow.value[agentId] ?: return
        val progress = current.installation ?: return
        if (!current.installing || progress.phase == AgentInstallPhase.CANCELLING) return
        val attempt = installAttempts[agentId]?.takeIf { it.operationId == progress.operationId }
        if (attempt != null) attempt.cancelled = true
        if (attempt?.submitted != false) {
            check(runtime.snapshot.value.ready && runtime.hubAvailable) { "连接已断开，尚未确认安装停止" }
            val response = runtime.hubRequest("agents/cancelInstall", jsonOf("agentId" to agentId, "operationId" to progress.operationId), 15_000)
            if (!response.optBoolean("cancelled")) {
                refreshStatuses(agentId)
                repo.notify("安装任务已结束，请查看最终结果")
                return
            }
        }
        statusesFlow.value[agentId]?.takeIf { it.installation?.operationId == progress.operationId && it.installing }?.let {
            statusesFlow.value += agentId to it.copy(installation = progress.copy(phase = AgentInstallPhase.CANCELLING))
        }
        val stopped = withTimeoutOrNull(30_000) {
            if (attempt != null) attempt.finished.await()
            else statuses.first { it[agentId]?.installation?.let { p -> p.operationId == progress.operationId && !p.phase.active } == true }
            true
        }
        check(stopped == true) { "已请求取消，尚未确认安装停止，请查看安装状态" }
    }

    suspend fun refreshStatuses(agentId: String? = null) {
        if (!runtime.hubAvailable) return
        val res = runtime.hubRequest("agents/status", agentId?.let { jsonOf("agentId" to it) } ?: JSONObject(), 30_000)
        val arr = res.arr("statuses").objects()
        val next = statusesFlow.value.toMutableMap()
        for (obj in arr) {
            val id = obj.optString("id")
            if (id.isBlank()) continue
            val result = parseStatus(obj)
            val current = next[id]
            if (current?.installation?.phase?.active == true && current.installation.operationId != result.installation?.operationId) continue
            next[id] = result
        }
        statusesFlow.value = next
    }

    suspend fun install(manifest: AgentManifest): AgentRuntimeStatus {
        check(runtime.hubAvailable) { "Agent 服务未就绪，请先启动运行环境" }
        check(statusesFlow.value.values.none { it.installing }) { "已有安装或卸载任务，请完成后再试" }
        val progress = AgentInstallProgress(newId(), AgentInstallPhase.PREPARING, 1)
        val attempt = InstallAttempt(progress.operationId)
        installAttempts[manifest.id] = attempt
        installLogsFlow.value = installLogsFlow.value + (manifest.id to listOf("正在准备安装 ${manifest.name}…"))
        statusesFlow.value = statusesFlow.value + (manifest.id to (statusesFlow.value[manifest.id]?.copy(installing = true, installError = null, installation = progress)
            ?: AgentRuntimeStatus(manifest.id, installing = true, installation = progress)))
        return try {
            syncNetworkConfig()
            if (attempt.cancelled) return cancelledInstall(manifest, progress)
            attempt.submitted = true
            val res = runtime.hubRequest("agents/install", jsonOf("agentId" to manifest.id, "manifest" to manifest.toJson(), "operationId" to progress.operationId), 1_200_000)
            if (res.optBoolean("cancelled")) return cancelledInstall(manifest, AgentInstallProgress.fromJson(res.getJSONObject("installation")))
            val st = parseStatus(res)
            if (statusesFlow.value[manifest.id]?.installation?.operationId == progress.operationId)
                statusesFlow.value = statusesFlow.value + (manifest.id to st)
            repo.notify("${manifest.name} 安装完成（${st.version ?: "已就绪"}）")
            st
        } catch (cancel: CancellationException) { throw cancel }
        catch (e: Exception) {
            val prev = statusesFlow.value[manifest.id] ?: AgentRuntimeStatus(manifest.id)
            if (prev.installation?.operationId == progress.operationId) {
                statusesFlow.value = statusesFlow.value + (manifest.id to prev.copy(installing = false, installError = e.message,
                    installation = prev.installation.copy(phase = AgentInstallPhase.FAILED)))
            }
            throw e
        } finally {
            installAttempts.remove(manifest.id, attempt)
            attempt.finished.complete(Unit)
        }
    }

    suspend fun uninstall(manifest: AgentManifest): AgentRuntimeStatus {
        check(runtime.hubAvailable) { "Agent 服务未就绪" }
        val res = runtime.hubRequest("agents/uninstall", jsonOf("agentId" to manifest.id, "manifest" to manifest.toJson()), 120_000)
        val st = parseStatus(res)
        statusesFlow.value = statusesFlow.value + (manifest.id to st)
        repo.notify("已卸载 ${manifest.name}")
        return st
    }

    suspend fun stopAgent(agentId: String) {
        if (!runtime.hubAvailable) return
        runtime.hubRequest("agents/stop", jsonOf("agentId" to agentId))
        statusesFlow.value[agentId]?.let {
            statusesFlow.value = statusesFlow.value + (agentId to it.copy(running = false))
        }
    }

    suspend fun startAuth(manifest: AgentManifest, mode: String = "oauth") {
        check(runtime.hubAvailable) { "Agent 服务未就绪" }
        authStatesFlow.value = authStatesFlow.value + (manifest.id to AgentAuthState(manifest.id, running = true, lines = listOf("正在启动交互登录…")))
        runtime.hubRequest("agents/authStart", jsonOf("agentId" to manifest.id, "manifest" to manifest.toJson(), "mode" to mode))
    }

    suspend fun startCliAuth(agentId: String, mode: String = "oauth") {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        val manifest = AgentCatalog.find(agentId)
        authStatesFlow.value = authStatesFlow.value + (agentId to AgentAuthState(agentId, running = true, lines = listOf("正在启动交互登录…")))
        val payload = jsonOf("agentId" to agentId, "mode" to mode).apply {
            manifest?.let { put("manifest", it.toJson()) }
        }
        runtime.hubRequest("agents/authStart", payload)
    }

    suspend fun sendAuthInput(agentId: String, text: String) {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        runtime.hubRequest("agents/authInput", jsonOf("agentId" to agentId, "text" to text))
        val prev = authStatesFlow.value[agentId] ?: return
        authStatesFlow.value = authStatesFlow.value + (agentId to prev.copy(
            needsInput = false,
            lines = (prev.lines + "▸ 已发送输入").takeLast(80),
        ))
    }

    suspend fun queryAuthStatus(agentId: String): CliAuthStatus {
        if (!runtime.hubAvailable) return CliAuthStatus(agentId)
        val res = runtime.hubRequest("agents/authStatus", jsonOf("agentId" to agentId), 15_000)
        return CliAuthStatus(
            agentId = agentId,
            loggedIn = res.optBoolean("loggedIn", false),
            authMethod = res.cleanStr("authMethod") ?: "none",
            email = res.cleanStr("email"),
            subscriptionType = res.cleanStr("subscriptionType"),
            orgName = res.cleanStr("orgName"),
            raw = res.cleanStr("raw").orEmpty(),
        )
    }

    suspend fun logoutAuth(agentId: String) {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        runtime.hubRequest("agents/authLogout", jsonOf("agentId" to agentId), 20_000)
        authStatesFlow.value = authStatesFlow.value - agentId
        reloadAccountChannelIfNeeded(agentId)
        accountSwitchVersionFlow.value += 1L
    }

    fun dismissAuthState(agentId: String) {
        authStatesFlow.value = authStatesFlow.value - agentId
    }

    suspend fun cancelAuth(agentId: String) {
        authStatesFlow.value = authStatesFlow.value - agentId
        if (!runtime.hubAvailable) return
        runCatching { runtime.hubRequest("agents/authCancel", jsonOf("agentId" to agentId)) }
    }

    suspend fun openPty(
        cwd: String,
        sshHostId: String? = null,
        sshAlias: String? = null,
        remoteCwd: String = "",
    ): String {
        check(runtime.hubAvailable) { "运行环境尚未就绪" }
        val payload = jsonOf(
            "cwd" to cwd,
            "sshHostId" to sshHostId,
            "sshAlias" to sshAlias,
            "remoteCwd" to remoteCwd.takeIf { it.isNotBlank() },
        )
        val res = runtime.hubRequest("pty/open", payload, timeoutMs = 25_000)
        return res.getString("ptyId")
    }

    suspend fun writePty(ptyId: String, data: String) {
        if (!runtime.hubAvailable) return
        runtime.hubRequest("pty/write", jsonOf("ptyId" to ptyId, "data" to data))
    }

    suspend fun closePty(ptyId: String) {
        if (!runtime.hubAvailable) return
        runCatching { runtime.hubRequest("pty/close", jsonOf("ptyId" to ptyId)) }
    }

    suspend fun getGitSshKey(): String {
        check(runtime.hubAvailable) { "运行环境未就绪，请先启动运行环境" }
        val res = runtime.hubRequest("git/sshKey", JSONObject(), 20_000)
        return res.optString("publicKey")
    }

    suspend fun cloneGitRepo(url: String, targetDir: String, branch: String?, token: String?): String {
        check(runtime.hubAvailable) { "运行环境未就绪，请先启动运行环境" }
        val cleanUrl = url.trim()
        if (!cleanUrl.startsWith("git@")) {
            val parsed = java.net.URI(cleanUrl)
            require(parsed.scheme in setOf("https", "ssh") && parsed.query == null && parsed.fragment == null &&
                (parsed.userInfo == null || parsed.scheme == "ssh" && !parsed.userInfo.contains(':'))) {
                "仓库地址不能包含密码或查询参数，请在令牌栏填写凭据"
            }
        }
        cloneLogsFlow.value = listOf("$ git clone $url")
        val res = runtime.hubRequest(
            "git/clone",
            jsonOf(
                "url" to url.trim(),
                "targetDir" to targetDir.trim(),
                "branch" to branch?.trim()?.takeIf { it.isNotEmpty() },
                "token" to token?.trim()?.takeIf { it.isNotEmpty() },
            ),
            timeoutMs = 600_000,
        )
        return res.optString("path")
    }

    suspend fun refreshListeningPorts(): List<Int> {
        if (!runtime.hubAvailable) return emptyList()
        return try {
            val res = runtime.hubRequest("ports/list", JSONObject(), 10_000)
            val ports = buildList {
                val arr = res.optJSONArray("ports") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val p = arr.optInt(i, 0)
                    if (p in 1024..65535) add(p)
                }
            }
            listeningPortsFlow.value = ports
            ports
        } catch (_: Exception) {
            listeningPortsFlow.value
        }
    }

    fun reset() {
        adapters.values.forEach { it.reset() }
        turnTracker.failAll(IllegalStateException("外部 Agent 服务已断开"))
        terminals.disconnected()
        syncedNetwork = null
        projectedNetwork = null
        portForwarder.closeAll()
        statusesFlow.value = emptyMap()
        authStatesFlow.value = emptyMap()
        listeningPortsFlow.value = emptyList()
        dynamicCommands.clear()
        availableModels.clear()
        globalModels.clear()
        agyAgentsCache.clear()
        availableModes.clear()
        configOptions.clear()
        userStreams.clear()
        activeStreamMsgId.clear()
        activeThoughtMsgId.clear()
        commandStartedAt.clear()
        terminalAcpCalls.clear()
    }

    private fun parseStatus(obj: JSONObject) = AgentRuntimeStatus(
        id = obj.optString("id"),
        installed = obj.optBoolean("installed", false),
        version = obj.str("version"),
        binaryPath = obj.str("binaryPath"),
        running = obj.optBoolean("running", false),
        installing = obj.optBoolean("installing", false),
        activeSessions = obj.optInt("activeSessions", 0),
        error = obj.str("error"),
        installError = obj.str("installError"),
        installation = obj.obj("installation")?.let(AgentInstallProgress::fromJson),
    )

    internal fun providerPayload(agentId: String, providerId: String?, model: String?): JSONObject? {
        val pid = providerId ?: return null
        val p = settings.state.value.provider(pid) ?: error("${EngineKind.of(agentId).label} 会话使用的服务商已删除，请重新选择")
        require(p.enabled) { "所选服务商已停用" }
        // The selected model can be a manual entry that is no longer in the list.
        val modelIds = (p.models + listOfNotNull(model?.takeIf { it.isNotBlank() })).distinct()
        val capabilities = JSONObject().apply {
            modelIds.forEach { m -> put(m, p.capabilityFor(m).toJson()) }
        }
        val efforts = JSONObject().apply {
            modelIds.forEach { m ->
                val target = p.modelMap[m] ?: m
                val explicit = p.modelEfforts[m] ?: p.modelEfforts[target]
                val resolved = when {
                    p.modelEfforts.containsKey(m) || p.modelEfforts.containsKey(target) -> explicit.orEmpty()
                    p.capabilityFor(m).supportsReasoning == true ->
                        p.reasoningEffortsFor(m, extraCustomEfforts = settings.state.value.customReasoningEfforts)
                    else -> emptyList()
                }
                if (resolved.isNotEmpty()) put(m, JSONArray(resolved))
            }
        }
        return jsonOf(
            "id" to p.id,
            "name" to p.name,
            "protocol" to p.protocol.id,
            "model" to (model ?: p.models.firstOrNull()),
            "models" to JSONArray(p.models),
            "modelMap" to JSONObject(p.modelMap),
            "modelEfforts" to efforts,
            "modelCapabilities" to capabilities,
        )
    }

    internal fun commandsOf(key: ConversationKey): List<SlashCommand> = dynamicCommands[key].orEmpty()
    internal fun modelsOf(key: ConversationKey?): List<ModelOption> = key?.let { availableModels[it] }.orEmpty()
    internal fun globalModelsOf(agentId: String): List<ModelOption> = globalModels[agentId].orEmpty()
    fun agyAgents(): List<Pair<String, String>> = agyAgentsCache.toList()
    fun modesOf(key: ConversationKey?): List<Pair<String, String>> = key?.let { availableModes[it] }.orEmpty()
    fun configOptionsOf(key: ConversationKey?): List<AcpConfigOption> = key?.let { configOptions[it] }.orEmpty()
    internal fun clearSessionModelCache(key: ConversationKey) {
        availableModels.remove(key)
        configOptions.remove(key)
    }

    private val agyEffortSuffixRe = Regex("-(low|medium|high|xhigh|max)$", RegexOption.IGNORE_CASE)
    private val agyLabelSuffixRe = Regex("\\s*\\((?:low|medium|high|xhigh|extra|max)\\)\\s*$", RegexOption.IGNORE_CASE)
    private val agyEffortOrder = listOf("low", "medium", "high", "xhigh", "max")

    internal fun splitAgyModelEffort(rawId: String?): Pair<String?, String?> {
        val clean = rawId?.trim()?.takeIf { it.isNotEmpty() } ?: return null to null
        val m = agyEffortSuffixRe.find(clean) ?: return clean to null
        return clean.removeRange(m.range) to m.groupValues[1].lowercase()
    }

    internal fun canonicalizeAgyModels(raw: List<ModelOption>): List<ModelOption> {
        val grouped = linkedMapOf<String, MutableList<String>>()
        val names = linkedMapOf<String, String>()
        val descs = linkedMapOf<String, String>()
        for (opt in raw) {
            val (base, suffixEff) = splitAgyModelEffort(opt.id)
            if (base.isNullOrBlank()) continue
            val list = grouped.getOrPut(base) { mutableListOf() }
            opt.efforts.forEach { e -> if (e !in list) list += e }
            if (suffixEff != null && suffixEff !in list) list += suffixEff
            if (base !in names) {
                names[base] = opt.label.replace(agyLabelSuffixRe, "").trim().ifBlank { base }
            }
            if (base !in descs && opt.description.isNotBlank()) descs[base] = opt.description
        }
        return grouped.entries.map { (base, effs) ->
            val sortedEffs = effs.distinct().sortedBy { e -> agyEffortOrder.indexOf(e).let { if (it < 0) 99 else it } }
            ModelOption(
                id = base,
                label = names[base] ?: base,
                description = descs[base].orEmpty(),
                efforts = sortedEffs,
                defaultEffort = sortedEffs.firstOrNull { it == "high" } ?: sortedEffs.firstOrNull(),
            )
        }
    }

    suspend fun fetchAgyCatalog(forceRefresh: Boolean = false): List<ModelOption> {
        if (!runtime.hubAvailable) return globalModels["antigravity"].orEmpty()
        if (!forceRefresh && globalModels["antigravity"]?.isNotEmpty() == true) {
            return globalModels["antigravity"].orEmpty()
        }
        val res = runtime.hubRequest("agy/catalog", jsonOf("apiKey" to settings.antigravityApiKey()), 25_000)
        val grouped = res.arr("groupedModels").objects().mapNotNull { g ->
            val id = g.str("id") ?: g.str("modelId") ?: return@mapNotNull null
            val efforts = g.arr("efforts").strings()
            ModelOption(
                id = id,
                label = (g.str("name") ?: id).replace(agyLabelSuffixRe, "").trim().ifBlank { id },
                efforts = efforts,
                defaultEffort = efforts.firstOrNull { it == "high" } ?: efforts.firstOrNull(),
            )
        }
        val effective = if (grouped.isNotEmpty()) {
            canonicalizeAgyModels(grouped)
        } else {
            val rawModels = res.arr("models").objects().mapNotNull { m ->
                val id = m.str("modelId") ?: m.str("id") ?: return@mapNotNull null
                ModelOption(id = id, label = m.str("name") ?: id, efforts = m.arr("efforts").strings())
            }
            canonicalizeAgyModels(rawModels)
        }
        if (effective.isNotEmpty()) globalModels["antigravity"] = effective
        val agents = res.arr("agents").objects().mapNotNull { a ->
            val id = a.str("id") ?: return@mapNotNull null
            id to a.optString("description")
        }
        agyAgentsCache.clear()
        agyAgentsCache.addAll(agents)
        return effective
    }

    suspend fun installAgyPlugin(target: String): String {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        val res = runtime.hubRequest("agy/plugins", jsonOf("action" to "install", "name" to target.trim()), 125_000)
        return res.optString("output", "安装完成")
    }

    suspend fun uninstallAgyPlugin(name: String): String {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        val res = runtime.hubRequest("agy/plugins", jsonOf("action" to "uninstall", "name" to name.trim()), 30_000)
        return res.optString("output", "已卸载")
    }

    suspend fun importAgyPlugins(source: String? = null): String {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        val res = runtime.hubRequest("agy/plugins", jsonOf("action" to "import", "source" to source), 35_000)
        return res.optString("output", "导入完成")
    }

    internal fun updateSessionMetadata(key: ConversationKey, session: JSONObject) {
        val rawModels = session.optJSONArray("availableModels")?.objects().orEmpty().mapNotNull { m ->
            val id = m.str("modelId") ?: m.str("id") ?: return@mapNotNull null
            ModelOption(
                id = id,
                label = m.str("name") ?: id,
                description = m.optString("description"),
                efforts = m.arr("efforts").strings(),
            )
        }
        val models = if (key.engine.isAntigravityFamily && session.str("providerId") == null) canonicalizeAgyModels(rawModels) else rawModels
        if (models.isNotEmpty()) availableModels[key] = models

        val modes = session.optJSONArray("availableModes")?.objects().orEmpty().mapNotNull { m ->
            val id = m.str("id") ?: m.str("modeId") ?: return@mapNotNull null
            id to (m.str("name") ?: id)
        }
        if (modes.isNotEmpty()) availableModes[key] = modes

        val configs = parseConfigOptions(session.optJSONArray("configOptions"))
        if (configs.isNotEmpty()) configOptions[key] = configs

        val cmds = session.optJSONArray("commands")?.objects().orEmpty().mapNotNull(::parseAgentSlashCommand)
        if (cmds.isNotEmpty()) dynamicCommands[key] = cmds
    }

    internal fun updateConfigOptions(key: ConversationKey, arr: JSONArray?) {
        val parsed = parseConfigOptions(arr)
        if (parsed.isNotEmpty()) configOptions[key] = parsed
    }

    private fun parseConfigOptions(arr: JSONArray?): List<AcpConfigOption> =
        arr?.objects().orEmpty().mapNotNull { opt ->
            val id = opt.str("id") ?: return@mapNotNull null
            val choices = opt.optJSONArray("options")?.objects().orEmpty().mapNotNull { c ->
                val v = c.str("value") ?: c.str("id") ?: return@mapNotNull null
                AcpConfigChoice(v, c.str("name") ?: v)
            }
            AcpConfigOption(
                id = id,
                name = opt.str("name") ?: id,
                category = opt.optString("category"),
                currentValue = opt.str("currentValue"),
                options = choices,
            )
        }

    suspend fun listAgyPlugins(): List<AgyPluginSummary> {
        if (!runtime.hubAvailable) return emptyList()
        val res = runtime.hubRequest("agy/plugins", jsonOf("action" to "list"), 20_000)
        return res.arr("plugins").objects().mapNotNull { p ->
            val name = p.str("name") ?: return@mapNotNull null
            AgyPluginSummary(name = name, enabled = p.optBoolean("enabled", true), description = p.optString("description"), version = p.optString("version"))
        }
    }

    suspend fun toggleAgyPlugin(name: String, enabled: Boolean) {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        runtime.hubRequest("agy/plugins", jsonOf("action" to if (enabled) "enable" else "disable", "name" to name), 20_000)
    }

    suspend fun inspectEcosystem(agentId: String, cwd: String? = null): AgentEcosystemSnapshot {
        if (!runtime.hubAvailable) return AgentEcosystemSnapshot(agentId = agentId, baseEngineId = AgentCatalog.baseEngineOf(agentId))
        val res = runtime.hubRequest(
            "agents/ecosystem",
            jsonOf("agentId" to agentId, "cwd" to (cwd ?: "")),
            20_000,
        )
        return AgentEcosystemSnapshot(
            agentId = res.optString("agentId", agentId),
            baseEngineId = res.optString("baseEngineId", AgentCatalog.baseEngineOf(agentId)),
            skills = res.arr("skills").objects().mapNotNull { s ->
                val name = s.str("name") ?: s.str("id") ?: return@mapNotNull null
                AgentEcosystemSkill(
                    id = s.optString("id", name),
                    name = name,
                    description = s.optString("description"),
                    path = s.optString("path"),
                    dirPath = s.optString("dirPath"),
                    source = s.optString("source", "user"),
                    enabled = s.optBoolean("enabled", true),
                    managedId = s.str("managedId"),
                    toggleable = s.optBoolean("toggleable", false),
                )
            },
            mcpServers = res.arr("mcpServers").objects().mapNotNull { m ->
                val name = m.str("name") ?: return@mapNotNull null
                AgentEcosystemMcp(
                    name = name,
                    transport = m.optString("transport", "stdio"),
                    target = m.optString("target"),
                    enabled = m.optBoolean("enabled", true),
                    exposure = m.optString("exposure"),
                    managedId = m.str("managedId"),
                    source = m.optString("source", "native"),
                )
            },
            hooks = res.arr("hooks").objects().mapNotNull { h ->
                val cmd = h.optString("command")
                val name = h.str("name") ?: h.str("event") ?: return@mapNotNull null
                AgentEcosystemHook(
                    name = name,
                    event = h.optString("event"),
                    matcher = h.optString("matcher", "*"),
                    command = cmd,
                    enabled = h.optBoolean("enabled", true),
                    source = h.optString("source", "global"),
                )
            },
            piPackages = res.arr("piPackages").objects().mapNotNull { p ->
                val src = p.str("source") ?: return@mapNotNull null
                PiPackageEntry(source = src, scope = p.optString("scope", "global"), enabled = p.optBoolean("enabled", true))
            },
            piExtensions = res.arr("piExtensions").objects().mapNotNull { e ->
                val name = e.str("name") ?: return@mapNotNull null
                PiExtensionEntry(name = name, path = e.optString("path"), scope = e.optString("scope", "global"))
            },
            piPrompts = res.arr("piPrompts").objects().mapNotNull { p ->
                val name = p.str("name") ?: return@mapNotNull null
                PiPromptEntry(name = name, description = p.optString("description"), path = p.optString("path"), scope = p.optString("scope", "global"))
            },
        )
    }

    suspend fun listClaudePlugins(agentId: String = "claude"): Pair<List<ClaudeNativePlugin>, List<ClaudeNativePlugin>> {
        if (!runtime.hubAvailable) return emptyList<ClaudeNativePlugin>() to emptyList()
        val res = runtime.hubRequest("claude/plugins", jsonOf("action" to "list", "agentId" to agentId), 30_000)
        fun parseList(arr: JSONArray, defaultInstalled: Boolean): List<ClaudeNativePlugin> = arr.objects().mapNotNull { p ->
            val id = p.str("id") ?: return@mapNotNull null
            ClaudeNativePlugin(
                id = id,
                name = p.str("name")?.takeIf { it.isNotBlank() } ?: id,
                description = p.optString("description"),
                version = p.optString("version"),
                scope = p.optString("scope", "user"),
                category = p.optString("category"),
                enabled = p.optBoolean("enabled", defaultInstalled),
                installed = p.optBoolean("installed", defaultInstalled),
                builtin = p.optBoolean("builtin", id.endsWith("@builtin")),
                marketplace = p.optString("marketplace"),
            )
        }
        return parseList(res.arr("installed"), true) to parseList(res.arr("available"), false)
    }

    suspend fun claudePluginAction(action: String, name: String, agentId: String = "claude"): String {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        val timeout = if (action == "install" || action == "update") 125_000L else 35_000L
        val res = runtime.hubRequest("claude/plugins", jsonOf("action" to action, "name" to name.trim(), "agentId" to agentId), timeout)
        return res.optString("output", "操作已完成")
    }

    suspend fun piPackageAction(
        action: String,
        source: String? = null,
        local: Boolean = false,
        cwd: String? = null,
        agentId: String = "pi",
    ): String {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        val timeout = if (action == "install" || action == "update") 185_000L else 50_000L
        val res = runtime.hubRequest(
            "pi/packages",
            jsonOf("action" to action, "source" to source?.trim(), "local" to local, "cwd" to cwd, "agentId" to agentId),
            timeout,
        )
        return res.optString("output", "操作已完成")
    }

    suspend fun agyMcpAction(action: String, name: String, agentId: String = "antigravity"): String {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        val res = runtime.hubRequest("agy/mcp", jsonOf("action" to action, "name" to name.trim(), "agentId" to agentId), 25_000)
        return res.optString("output", "操作已完成")
    }

    private fun parsePiSettings(obj: JSONObject?): PiSettingsSnapshot = PiSettingsSnapshot(
        steeringMode = obj?.optString("steeringMode", "one-at-a-time").orEmpty().ifBlank { "one-at-a-time" },
        followUpMode = obj?.optString("followUpMode", "one-at-a-time").orEmpty().ifBlank { "one-at-a-time" },
        autoCompaction = obj?.optBoolean("autoCompaction", true) ?: true,
        autoRetry = obj?.optBoolean("autoRetry", true) ?: true,
        codemode = obj?.optString("codemode", "on").orEmpty().ifBlank { "on" },
        cacheWarming = obj?.optString("cacheWarming", "idle").orEmpty().ifBlank { "idle" },
        enableSkillCommands = obj?.optBoolean("enableSkillCommands", true) ?: true,
        defaultThinkingLevel = obj?.optString("defaultThinkingLevel", "medium").orEmpty().ifBlank { "medium" },
    )

    suspend fun readPiSettings(agentId: String = "pi"): PiSettingsSnapshot {
        if (!runtime.hubAvailable) return PiSettingsSnapshot()
        val res = runtime.hubRequest("pi/settings", jsonOf("action" to "read", "agentId" to agentId), 15_000)
        return parsePiSettings(res.obj("settings"))
    }

    suspend fun patchPiSettings(agentId: String = "pi", patch: JSONObject): PiSettingsSnapshot {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        val res = runtime.hubRequest("pi/settings", jsonOf("action" to "patch", "agentId" to agentId, "patch" to patch), 15_000)
        return parsePiSettings(res.obj("settings"))
    }

    private fun parseToolOrchestrationSettings(obj: JSONObject?): ToolOrchestrationSnapshot = ToolOrchestrationSnapshot(
        agentId = obj?.optString("agentId", "").orEmpty(),
        baseEngineId = obj?.optString("baseEngineId", "").orEmpty(),
        supported = obj?.optBoolean("supported", false) ?: false,
        enabled = obj?.optBoolean("enabled", false) ?: false,
        mode = obj?.optString("mode", "on").orEmpty().ifBlank { "on" },
        inlineBudget = (obj?.optInt("inlineBudget", 0) ?: 0).coerceAtLeast(0),
        autoEnable = obj?.optBoolean("autoEnable", true) ?: true,
        evalJs = obj?.optBoolean("evalJs", true) ?: true,
        evalPy = obj?.optBoolean("evalPy", true) ?: true,
        evalToolsEnabled = obj?.optBoolean("evalToolsEnabled", false) ?: false,
        mcpEvalNamespaces = obj?.optBoolean("mcpEvalNamespaces", false) ?: false,
    )

    suspend fun readToolOrchestrationSettings(agentId: String): ToolOrchestrationSnapshot {
        if (!runtime.hubAvailable) return ToolOrchestrationSnapshot(agentId = agentId)
        val res = runtime.hubRequest("toolOrchestration/settings", jsonOf("action" to "read", "agentId" to agentId), 15_000)
        return parseToolOrchestrationSettings(res.obj("settings"))
    }

    suspend fun patchToolOrchestrationSettings(agentId: String, patch: JSONObject): ToolOrchestrationSnapshot {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        val res = runtime.hubRequest("toolOrchestration/settings", jsonOf("action" to "patch", "agentId" to agentId, "patch" to patch), 15_000)
        return parseToolOrchestrationSettings(res.obj("settings"))
    }

    private fun parsePiAuthProviders(arr: JSONArray): List<PiAuthProviderEntry> = arr.objects().mapNotNull { p ->
        val provider = p.str("provider") ?: return@mapNotNull null
        PiAuthProviderEntry(
            provider = provider,
            type = p.optString("type", "api_key"),
            hasExpiry = p.optBoolean("hasExpiry", false),
            expires = p.optLong("expires", 0L),
        )
    }

    suspend fun listPiAuth(agentId: String = "pi"): List<PiAuthProviderEntry> {
        if (!runtime.hubAvailable) return emptyList()
        val res = runtime.hubRequest("pi/auth", jsonOf("action" to "list", "agentId" to agentId), 15_000)
        return parsePiAuthProviders(res.arr("providers"))
    }

    suspend fun setPiAuthKey(provider: String, apiKey: String, agentId: String = "pi"): List<PiAuthProviderEntry> {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        val res = runtime.hubRequest("pi/auth", jsonOf("action" to "set-key", "provider" to provider.trim(), "apiKey" to apiKey.trim(), "agentId" to agentId), 15_000)
        return parsePiAuthProviders(res.arr("providers"))
    }

    suspend fun removePiAuth(provider: String, agentId: String = "pi"): List<PiAuthProviderEntry> {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        val res = runtime.hubRequest("pi/auth", jsonOf("action" to "remove", "provider" to provider.trim(), "agentId" to agentId), 15_000)
        return parsePiAuthProviders(res.arr("providers"))
    }

    suspend fun runPiBash(key: ConversationKey, command: String, excludeFromContext: Boolean = false): Pair<String, Int> {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        val res = runtime.hubRequest(
            "sessions/bash",
            jsonOf(
                "agentId" to key.engine.id,
                "sessionId" to key.id,
                "command" to command,
                "excludeFromContext" to excludeFromContext,
            ),
            125_000,
        )
        return res.optString("output") to res.optInt("exitCode", 0)
    }

    suspend fun listAgyArtifacts(): List<AgyArtifactEntry> {
        if (!runtime.hubAvailable) return emptyList()
        val res = runtime.hubRequest("agy/artifacts", JSONObject(), 15_000)
        return res.arr("artifacts").objects().mapNotNull { a ->
            val path = a.str("path") ?: return@mapNotNull null
            AgyArtifactEntry(
                id = a.optString("id", path),
                name = a.optString("name", path.substringAfterLast('/')),
                path = path,
                size = a.optLong("size", 0L),
                updatedAt = a.optLong("updatedAt", 0L),
                sessionDir = a.optString("sessionDir"),
            )
        }
    }

    suspend fun queryUsageSummary(
        period: String = "7d",
        agent: String? = null,
        providerId: String? = null,
        model: String? = null,
        day: String? = null,
        sessionId: String? = null,
        source: String? = null,
        failedOnly: Boolean = false,
        search: String? = null,
        view: String = "full",
    ): JSONObject {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        return runtime.hubRequest(
            "usage/summary",
            jsonOf(
                "view" to view,
                "period" to period,
                "agent" to agent?.takeIf { it.isNotBlank() },
                "providerId" to providerId?.takeIf { it.isNotBlank() },
                "model" to model?.takeIf { it.isNotBlank() },
                "day" to day?.takeIf { it.isNotBlank() },
                "sessionId" to sessionId?.takeIf { it.isNotBlank() },
                "source" to source?.takeIf { it.isNotBlank() },
                "failedOnly" to failedOnly,
                "search" to search?.trim()?.takeIf { it.isNotEmpty() },
                "limit" to 200,
            ),
            60_000,
        )
    }

    suspend fun exportUsageCsv(
        period: String = "all",
        agent: String? = null,
        providerId: String? = null,
        model: String? = null,
        day: String? = null,
        sessionId: String? = null,
        source: String? = null,
        failedOnly: Boolean = false,
        search: String? = null,
    ): JSONObject {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        return runtime.hubRequest(
            "usage/exportCsv",
            jsonOf(
                "period" to period,
                "agent" to agent?.takeIf { it.isNotBlank() },
                "providerId" to providerId?.takeIf { it.isNotBlank() },
                "model" to model?.takeIf { it.isNotBlank() },
                "day" to day?.takeIf { it.isNotBlank() },
                "sessionId" to sessionId?.takeIf { it.isNotBlank() },
                "source" to source?.takeIf { it.isNotBlank() },
                "failedOnly" to failedOnly,
                "search" to search?.trim()?.takeIf { it.isNotEmpty() },
            ),
            20_000,
        )
    }

    fun recordDirectUsage(
        agent: String,
        model: String,
        inputTokens: Long,
        outputTokens: Long,
        cacheReadTokens: Long = 0L,
        cacheWriteTokens: Long = 0L,
        cacheWrite1hTokens: Long = 0L,
        reasoningTokens: Long = 0L,
        durationMs: Long = 0L,
        ttftMs: Long = 0L,
        genMs: Long = 0L,
        streamed: Boolean = false,
        exact: Boolean = true,
        contextUsed: Long = 0L,
        contextWindow: Long? = null,
        billingKind: String = "plan",
        costUsd: Double? = null,
        status: Int = 200,
        error: String = "",
        providerName: String = "官方账号直连",
        sessionId: String? = null,
        dedupeKey: String? = null,
    ) {
        if (!runtime.hubAvailable) return
        if (inputTokens <= 0L && outputTokens <= 0L && durationMs <= 0L && error.isBlank()) return
        repo.scope.launch {
            runCatching {
                val payload = jsonOf(
                    "agent" to agent,
                    "providerId" to "official_$agent",
                    "providerName" to providerName,
                    "model" to model,
                    "in" to inputTokens,
                    "inNormalized" to true,
                    "out" to outputTokens,
                    "cacheRead" to cacheReadTokens,
                    "cacheWrite" to cacheWriteTokens,
                    "reasoning" to reasoningTokens,
                    "ms" to durationMs,
                    "ttftMs" to ttftMs,
                    "genMs" to genMs,
                    "streamed" to streamed,
                    "exact" to exact,
                    "contextUsed" to contextUsed,
                    "contextWindow" to (contextWindow ?: 0L),
                    "status" to status,
                    "err" to error,
                    "billingKind" to billingKind,
                    "source" to "direct",
                    "sessionId" to sessionId,
                    "dedupeKey" to dedupeKey?.takeIf { it.isNotBlank() },
                )
                if (cacheWrite1hTokens > 0L) payload.put("cacheWrite1h", cacheWrite1hTokens)
                if (costUsd != null) payload.put("cost", costUsd)
                runtime.hubRequest("usage/record", payload, 8_000)
                usageLedgerVersionFlow.value += 1L
            }.onFailure { err ->
                android.util.Log.w("SolbraidUsage", "recordDirectUsage($agent) failed: ${err.message}")
            }
        }
    }

    suspend fun querySessionTelemetry(
        agentId: String,
        sessionId: String,
        model: String? = null,
        providerId: String? = null,
    ): TokenUsage? {
        if (!runtime.hubAvailable) return null
        val res = runtime.hubRequest(
            "sessions/telemetry",
            jsonOf(
                "agentId" to agentId,
                "sessionId" to sessionId,
                "model" to model,
                "providerId" to providerId,
            ),
            12_000,
        )
        val t = res.optJSONObject("telemetry") ?: return null
        val ctxUsed = t.optLong("contextUsed", 0L)
        if (ctxUsed <= 0L) return null
        val ctxWin = t.optLong("contextWindow", 0L).takeIf { it > 0L }
        return TokenUsage(
            totalTokens = ctxUsed,
            inputTokens = t.optLong("totalInputTokens", 0L).takeIf { it > 0L } ?: ctxUsed,
            cachedInputTokens = t.optLong("cachedInputTokens", 0L),
            cacheWriteTokens = t.optLong("cacheWriteTokens", 0L),
            outputTokens = t.optLong("totalOutputTokens", 0L),
            reasoningTokens = t.optLong("reasoningTokens", 0L),
            contextWindow = ctxWin,
            sessionTotalTokens = t.optLong("totalTokens", 0L).takeIf { it > 0L },
        )
    }

    /** 切换/登出/恢复账号凭据后重载独立进程通道并同步官方会话模型目录，确保新账号模型立即可用。 */
    private suspend fun reloadAccountChannelIfNeeded(agentId: String, modelSync: JSONObject? = null) {
        val clean = agentId.trim().lowercase()
        when (clean) {
            "antigravity" -> {
                invalidateAntigravityOfficialModelCaches()
                if (modelSync != null) {
                    applyAntigravityAccountModelSync(modelSync)
                }
            }
            "codex" -> {
                val hasRunning = repo.conversations.value.values.any { it.summary.key.engine == EngineKind.CODEX && it.running }
                if (!hasRunning && runtime.snapshot.value.ready) {
                    runCatching { runtime.reloadSingleEngine(clean) }
                }
                repo.codex.notifyAccountChanged()
                repo.scope.launch {
                    runCatching { repo.codex.reconcileOfficialSessionModelsAfterAccountSwitch() }
                }
            }
            "claude" -> {
                val hasRunning = repo.conversations.value.values.any { it.summary.key.engine == EngineKind.CLAUDE && it.running }
                if (!hasRunning && runtime.snapshot.value.ready) {
                    runCatching { runtime.reloadSingleEngine(clean) }
                }
                repo.claude.notifyAccountChanged()
                repo.scope.launch {
                    runCatching { repo.claude.reconcileOfficialSessionModelsAfterAccountSwitch() }
                }
            }
        }
    }

    private fun invalidateAntigravityOfficialModelCaches() {
        globalModels.remove("antigravity")
        availableModels.keys.toList().forEach { key ->
            if (key.engine.id == "antigravity" && repo.state(key)?.providerId == null) {
                availableModels.remove(key)
            }
        }
    }

    private fun parseHubModelOptions(arr: JSONArray?, isAgyOfficial: Boolean): List<ModelOption> {
        if (arr == null || arr.length() == 0) return emptyList()
        val raw = arr.objects().mapNotNull { m ->
            val id = m.str("modelId") ?: m.str("id") ?: return@mapNotNull null
            val efforts = m.arr("efforts").strings()
            ModelOption(
                id = id,
                label = (m.str("name") ?: id).let { if (isAgyOfficial) it.replace(agyLabelSuffixRe, "").trim().ifBlank { id } else it },
                description = m.optString("description"),
                efforts = efforts,
                defaultEffort = efforts.firstOrNull { it == "high" } ?: efforts.firstOrNull(),
            )
        }
        return if (isAgyOfficial) canonicalizeAgyModels(raw) else raw
    }

    private fun applyHubSessionModelUpdate(
        key: ConversationKey,
        model: String?,
        effort: String?,
        models: List<ModelOption> = emptyList(),
        configs: List<AcpConfigOption> = emptyList(),
        contextWindow: Long? = null,
    ) {
        val existing = repo.state(key) ?: return
        if (existing.providerId != null || existing.running) return
        if (models.isNotEmpty()) availableModels[key] = models
        if (configs.isNotEmpty()) configOptions[key] = configs
        val cleanModel = model?.takeIf { it.isNotBlank() } ?: return
        val nextEffort = effort?.takeIf { it.isNotBlank() }
        val resolvedWindow = contextWindow?.takeIf { it > 0L } ?: inferModelContextWindow(cleanModel)
        repo.update(key) { st ->
            if (st.providerId != null || st.running) st
            else st.copy(
                model = cleanModel,
                effort = nextEffort ?: st.effort,
                tokenUsage = st.tokenUsage?.let { u ->
                    if (resolvedWindow != null) u.copy(contextWindow = resolvedWindow) else u
                },
            )
        }
        repo.invalidateSnapshot(key)
    }

    private fun applyAntigravityAccountModelSync(payload: JSONObject) {
        val parsedModels = parseHubModelOptions(payload.optJSONArray("availableModels"), isAgyOfficial = true)
        if (parsedModels.isNotEmpty()) {
            globalModels["antigravity"] = parsedModels
        }
        val explicitDefaultModel = payload.cleanStr("defaultModel")
        val explicitDefaultEffort = payload.cleanStr("defaultEffort")
        val handledIds = mutableSetOf<String>()
        payload.optJSONArray("updatedSessions")?.objects().orEmpty().forEach { item ->
            val sid = item.cleanStr("sessionId") ?: return@forEach
            val agId = item.cleanStr("agentId") ?: "antigravity"
            val key = ConversationKey(EngineKind.of(agId), sid)
            handledIds += sid
            if (item.optBoolean("synced", false)) {
                applyHubSessionModelUpdate(
                    key = key,
                    model = item.cleanStr("model"),
                    effort = item.cleanStr("effort"),
                    models = parsedModels,
                    contextWindow = item.optLong("contextWindow", 0L).takeIf { it > 0L },
                )
            } else {
                availableModels.remove(key)
            }
        }
        if (explicitDefaultModel != null || parsedModels.isNotEmpty()) {
            repo.conversations.value.forEach { (key, state) ->
                if (key.engine.id != "antigravity" || state.providerId != null || state.running || key.id in handledIds) return@forEach
                if (parsedModels.isNotEmpty()) availableModels[key] = parsedModels
                val updated = reconcileOfficialConversationModelAfterAccountSwitch(
                    state = state,
                    newModels = parsedModels,
                    explicitDefaultModel = explicitDefaultModel,
                    explicitDefaultEffort = explicitDefaultEffort,
                    forceAdoptDefault = true,
                )
                if (updated != null) {
                    repo.update(key) { st -> if (st.providerId != null || st.running) st else updated }
                    repo.invalidateSnapshot(key)
                }
            }
        } else if (runtime.hubAvailable) {
            repo.scope.launch {
                val refreshed = runCatching { fetchAgyCatalog(forceRefresh = true) }.getOrDefault(emptyList())
                if (refreshed.isEmpty()) return@launch
                repo.conversations.value.forEach { (key, state) ->
                    if (key.engine.id != "antigravity" || state.providerId != null || state.running) return@forEach
                    availableModels[key] = refreshed
                    val updated = reconcileOfficialConversationModelAfterAccountSwitch(
                        state = state,
                        newModels = refreshed,
                        forceAdoptDefault = true,
                    )
                    if (updated != null) {
                        repo.update(key) { st -> if (st.providerId != null || st.running) st else updated }
                        repo.invalidateSnapshot(key)
                    }
                }
            }
        }
    }

    suspend fun listAccountPools(agentId: String? = null): JSONObject {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        return runtime.hubRequest("accounts/list", jsonOf("agentId" to agentId), 15_000)
    }

    /** 触发指定 Agent 账号池对账并将最新凭据快照落盘。 */
    suspend fun reconcileAccountPool(agentId: String) {
        if (!runtime.hubAvailable) return
        runCatching { runtime.hubRequest("accounts/list", jsonOf("agentId" to agentId), 12_000) }
        accountSwitchVersionFlow.value += 1L
    }

    suspend fun prepareAccountAdd(
        agentId: String,
        alias: String? = null,
        expectedEmail: String? = null,
        clearLive: Boolean = true,
    ): JSONObject {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        return runtime.hubRequest(
            "accounts/prepareAdd",
            jsonOf(
                "agentId" to agentId,
                "alias" to alias?.trim()?.takeIf { it.isNotEmpty() },
                "expectedEmail" to expectedEmail?.trim()?.takeIf { it.isNotEmpty() },
                "clearLive" to clearLive,
            ),
            15_000,
        ).also {
            if (clearLive) reloadAccountChannelIfNeeded(agentId)
            accountSwitchVersionFlow.value += 1L
        }
    }

    suspend fun completeAccountAdd(agentId: String, alias: String? = null, note: String? = null): JSONObject {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        return runtime.hubRequest(
            "accounts/completeAdd",
            jsonOf(
                "agentId" to agentId,
                "alias" to alias?.trim()?.takeIf { it.isNotEmpty() },
                "note" to note?.trim()?.takeIf { it.isNotEmpty() },
            ),
            15_000,
        ).also {
            if (it.optBoolean("ok")) {
                reloadAccountChannelIfNeeded(agentId, it.optJSONObject("modelSync"))
                accountSwitchVersionFlow.value += 1L
            }
        }
    }

    suspend fun saveCurrentAccount(agentId: String, alias: String? = null, note: String? = null): JSONObject {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        return runtime.hubRequest(
            "accounts/saveCurrent",
            jsonOf(
                "agentId" to agentId,
                "alias" to alias?.trim()?.takeIf { it.isNotEmpty() },
                "note" to note?.trim()?.takeIf { it.isNotEmpty() },
            ),
            15_000,
        ).also {
            if (it.optBoolean("ok")) accountSwitchVersionFlow.value += 1L
        }
    }

    suspend fun rollbackAccountAdd(agentId: String): JSONObject {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        return runtime.hubRequest("accounts/rollbackAdd", jsonOf("agentId" to agentId), 15_000).also {
            reloadAccountChannelIfNeeded(agentId, it.optJSONObject("modelSync"))
            accountSwitchVersionFlow.value += 1L
        }
    }

    suspend fun restoreLastAccountBackup(agentId: String): JSONObject {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        return runtime.hubRequest("accounts/restoreBackup", jsonOf("agentId" to agentId), 15_000).also {
            reloadAccountChannelIfNeeded(agentId, it.optJSONObject("modelSync"))
            accountSwitchVersionFlow.value += 1L
        }
    }

    suspend fun switchAccount(agentId: String, key: String): JSONObject {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        return runtime.hubRequest("accounts/switch", jsonOf("agentId" to agentId, "key" to key), 25_000).also {
            reloadAccountChannelIfNeeded(agentId, it.optJSONObject("modelSync"))
            accountSwitchVersionFlow.value += 1L
        }
    }

    suspend fun switchNextAccount(agentId: String, excludeKey: String? = null): JSONObject {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        return runtime.hubRequest("accounts/switchNext", jsonOf("agentId" to agentId, "excludeKey" to excludeKey), 25_000).also {
            reloadAccountChannelIfNeeded(agentId, it.optJSONObject("modelSync"))
            accountSwitchVersionFlow.value += 1L
        }
    }

    suspend fun updateAccount(
        agentId: String,
        key: String,
        alias: String? = null,
        note: String? = null,
        disabled: Boolean? = null,
        priority: Int? = null,
    ): JSONObject {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        return runtime.hubRequest(
            "accounts/update",
            jsonOf(
                "agentId" to agentId,
                "key" to key,
                "alias" to alias,
                "note" to note,
                "disabled" to disabled,
                "priority" to priority,
            ),
            15_000,
        ).also {
            accountSwitchVersionFlow.value += 1L
        }
    }

    suspend fun removeAccount(agentId: String, key: String): JSONObject {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        return runtime.hubRequest("accounts/remove", jsonOf("agentId" to agentId, "key" to key), 15_000).also {
            reloadAccountChannelIfNeeded(agentId)
            accountSwitchVersionFlow.value += 1L
        }
    }

    suspend fun exportAccountBackup(agentId: String? = null): JSONObject {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        return runtime.hubRequest("accounts/exportBackup", jsonOf("agentId" to agentId), 15_000)
    }

    suspend fun importAccountBackup(
        rawJson: String,
        agentId: String? = null,
        alias: String? = null,
        note: String? = null,
        overwrite: Boolean = true,
        activate: Boolean = false,
    ): JSONObject {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        return runtime.hubRequest(
            "accounts/importBackup",
            jsonOf(
                "raw" to rawJson,
                "agentId" to agentId,
                "alias" to alias?.trim()?.takeIf { it.isNotEmpty() },
                "note" to note?.trim()?.takeIf { it.isNotEmpty() },
                "overwrite" to overwrite,
                "activate" to activate,
            ),
            20_000,
        ).also {
            if (activate && !agentId.isNullOrBlank()) reloadAccountChannelIfNeeded(agentId, it.optJSONObject("modelSync"))
            accountSwitchVersionFlow.value += 1L
        }
    }

    suspend fun refreshAccountQuotas(
        agentId: String? = null,
        fast: Boolean = false,
        force: Boolean = false,
    ): JSONObject {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        return runtime.hubRequest(
            "accounts/quotaRefresh",
            jsonOf("agentId" to agentId, "fast" to fast, "force" to force),
            if (fast) 10_000 else 30_000,
        )
    }

    suspend fun getAgyHiddenRouterConfig(): JSONObject {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        return runtime.hubRequest("agyRouter/getConfig", JSONObject(), 15_000)
    }

    suspend fun updateAgyHiddenRouterConfig(patch: JSONObject): JSONObject {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        return runtime.hubRequest("agyRouter/updateConfig", patch, 15_000)
    }

    suspend fun clearUsageLedger(
        agent: String? = null,
        providerId: String? = null,
        model: String? = null,
        day: String? = null,
        sessionId: String? = null,
        source: String? = null,
        period: String? = null,
        failedOnly: Boolean = false,
        search: String? = null,
    ): JSONObject {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        return runtime.hubRequest(
            "usage/clear",
            jsonOf(
                "agent" to agent?.takeIf { it.isNotBlank() },
                "providerId" to providerId?.takeIf { it.isNotBlank() },
                "model" to model?.takeIf { it.isNotBlank() },
                "day" to day?.takeIf { it.isNotBlank() },
                "sessionId" to sessionId?.takeIf { it.isNotBlank() },
                "source" to source?.takeIf { it.isNotBlank() },
                "period" to period?.takeIf { it.isNotBlank() && it != "all" },
                "failedOnly" to failedOnly,
                "search" to search?.takeIf { it.isNotBlank() },
            ),
            10_000,
        )
    }

    suspend fun latexStatus(): LatexEngineStatus {
        if (!runtime.hubAvailable) return LatexEngineStatus()
        val res = runtime.hubRequest("latex/status", JSONObject(), 10_000)
        return LatexEngineStatus(
            offlineEngine = res.optString("offlineEngine", "solbraid-latex-v1"),
            nativeAvailable = res.optBoolean("nativeAvailable", false),
            nativeEngine = res.str("nativeEngine"),
            nativePath = res.str("nativePath"),
        )
    }

    suspend fun compileLatex(source: String, cwd: String?, filename: String = "document"): LatexCompileResult {
        check(runtime.hubAvailable) { "运行环境未就绪" }
        val res = runtime.hubRequest("latex/compile", jsonOf("source" to source, "cwd" to cwd, "filename" to filename), 65_000)
        return LatexCompileResult(
            ok = res.optBoolean("ok", false),
            nativeAvailable = res.optBoolean("nativeAvailable", false),
            engine = res.optString("engine", "solbraid-latex-v1"),
            pdfPath = res.str("pdfPath"),
            pdfSize = res.optLong("pdfSize", 0L),
            log = res.optString("log"),
        )
    }
    internal fun expectUserEcho(key: ConversationKey, clientId: String, text: String) {
        userStreams[key] = AcpUserStream(clientId, text)
    }

    private fun appendUserChunk(key: ConversationKey, id: String, text: String) {
        if (isSyntheticNetworkContinuationPrompt(text)) return
        repo.appendStreamingDelta(key, id, text, "user") { TimelineItem.UserMessage(id, "") }
    }

    internal fun clearTurnStream(key: ConversationKey) {
        userStreams.remove(key)?.boundary { id, text -> appendUserChunk(key, id, text) }
        activeStreamMsgId.remove(key)
        activeThoughtMsgId.remove(key)
        interceptedMetaTools.remove(key)
        terminalAcpCalls.remove(key)
    }

    internal fun addTurnNotice(key: ConversationKey, notice: TimelineItem.Notice) {
        val normalized = if (notice.error) {
            val clean = stripSoftErrorPrefix(notice.text).ifBlank { notice.text }
            if (clean != notice.text) notice.copy(text = clean) else notice
        } else notice
        val items = repo.state(key)?.items.orEmpty()
        val userIndex = items.indexOfLast { it is TimelineItem.UserMessage }
        if (items.any { it.id == normalized.id }) return
        if (items.asSequence().drop(userIndex + 1).any {
                it is TimelineItem.Notice && it.error == normalized.error && it.text == normalized.text
            }) return
        repo.upsertItem(key, normalized)
    }

    private fun closeActiveThought(key: ConversationKey, endedAt: Long = System.currentTimeMillis()) {
        val thoughtId = activeThoughtMsgId.remove(key) ?: return
        repo.findItem(key, "")
        repo.update(key) { state ->
            val mapped = state.items.map { item ->
                if (item is TimelineItem.Reasoning && item.id == thoughtId && item.streaming) {
                    item.copy(
                        text = item.text.trimEnd(),
                        streaming = false,
                        completedAtMs = item.completedAtMs ?: endedAt,
                    )
                } else item
            }
            state.copy(items = deduplicateTurnReasoningAndReplies(mapped))
        }
    }

    private fun closeActiveMessage(key: ConversationKey) {
        val messageId = activeStreamMsgId.remove(key) ?: return
        repo.finishStreamingItems(key) { it.id == messageId }
        repo.update(key) { state ->
            val deduped = deduplicateTurnReasoningAndReplies(state.items)
            if (deduped === state.items) state else state.copy(items = deduped)
        }
    }

    /** 统一收尾外部 Agent 轮次：记录本轮耗时并在缺少细粒度 FileEdit 事件时从 git turnDiff 合成文件变更卡。 */
    internal fun finishTurn(key: ConversationKey, turnDiff: String? = null) {
        repo.findItem(key, "")
        clearTurnStream(key)
        repo.update(key) { state ->
            val resolvedDur = state.turnStartedAt?.let { (System.currentTimeMillis() - it).coerceAtLeast(0L) }
            val lastUserIdx = state.items.indexOfLast { it is TimelineItem.UserMessage }
            val lastUser = state.items.getOrNull(lastUserIdx) as? TimelineItem.UserMessage
            val nextDurs = if (resolvedDur != null && lastUser != null && lastUser.id !in state.turnDurations) {
                state.turnDurations + (lastUser.id to resolvedDur)
            } else state.turnDurations
            val effectiveDiff = turnDiff?.takeIf { it.isNotBlank() } ?: state.turnDiff
            val endedAt = System.currentTimeMillis()
            var nextItems = normalizeSoftErrorTimelineItems(
                deduplicateTurnReasoningAndReplies(state.items.map { item ->
                    when {
                        item is TimelineItem.AgentMessage -> item.copy(streaming = false)
                        item is TimelineItem.Reasoning -> item.copy(
                            text = item.text.trimEnd(),
                            streaming = false,
                            completedAtMs = item.completedAtMs ?: endedAt,
                        )
                        item is TimelineItem.UserMessage && lastUser != null && item.id == lastUser.id && item.durationMs == null && resolvedDur != null ->
                            item.copy(durationMs = resolvedDur)
                        else -> item
                    }
                }),
            )
            if (!effectiveDiff.isNullOrBlank()) {
                val tail = if (lastUserIdx >= 0) nextItems.drop(lastUserIdx + 1) else nextItems
                if (tail.none { it is TimelineItem.FileEdit }) {
                    val parsedDiffs = splitMultiFileDiff(effectiveDiff)
                    if (parsedDiffs.isNotEmpty()) {
                        val diffItem = TimelineItem.FileEdit("turn-diff-${lastUser?.id ?: newId()}", parsedDiffs, ItemStatus.COMPLETED)
                        val insertAt = nextItems.indexOfLast { it is TimelineItem.AgentMessage }.takeIf { it > lastUserIdx } ?: nextItems.size
                        nextItems = nextItems.toMutableList().apply { add(insertAt, diffItem) }
                    }
                }
            }
            state.copy(
                running = false,
                turnStartedAt = null,
                focusText = null,
                turnDiff = effectiveDiff,
                turnDurations = nextDurs,
                items = nextItems,
            )
        }
    }

    private fun handleHubPacket(packet: JSONObject) {
        val method = packet.optString("method")
        val params = packet.optJSONObject("params") ?: JSONObject()
        if (packet.has("id") && method == "mobileUse/execute") {
            val reqId = packet.get("id")
            val action = params.optString("action")
            val actionParams = params.optJSONObject("params") ?: JSONObject()
            repo.scope.launch {
                try {
                    val mobile = (runtime.app as com.galiais.agent.GaliaisApplication).mobileUse
                    val result = mobile.execute(action, actionParams)
                    runCatching { runtime.hubRespond(reqId, result) }
                } catch (cancel: CancellationException) {
                    runCatching { runtime.hubReject(reqId, -32000, "手机操控请求已取消") }
                    throw cancel
                } catch (err: Exception) {
                    runCatching { runtime.hubReject(reqId, -32000, err.message ?: "手机操控执行失败") }
                }
            }
            return
        }
        if (packet.has("id") && method == "browserUse/execute") {
            val reqId = packet.get("id")
            val action = params.optString("action")
            val actionParams = params.optJSONObject("params") ?: JSONObject()
            val sessionId = params.optString("sessionId").trim()
            if (sessionId.isNotEmpty()) actionParams.put("sessionId", sessionId)
            repo.scope.launch {
                try {
                    val browser = (runtime.app as com.galiais.agent.GaliaisApplication).browserUse
                    val result = browser.execute(action, actionParams)
                    runCatching { runtime.hubRespond(reqId, result) }
                } catch (cancel: CancellationException) {
                    runCatching { runtime.hubReject(reqId, -32000, "浏览器请求已取消") }
                    throw cancel
                } catch (err: Exception) {
                    runCatching { runtime.hubReject(reqId, -32000, err.message ?: "浏览器执行失败") }
                }
            }
            return
        }
        if (packet.has("id") && method == "computerUse/approveHighRisk") {
            val reqId = packet.get("id")
            repo.scope.launch {
                try {
                    val cu = (runtime.app as com.galiais.agent.GaliaisApplication).computerUse
                    val decision = cu.requestHighRiskApproval(params)
                    runCatching { runtime.hubRespond(reqId, decision) }
                } catch (cancel: CancellationException) {
                    runCatching { runtime.hubReject(reqId, -32000, "高危电脑操作审批已取消") }
                    throw cancel
                } catch (err: Exception) {
                    runCatching { runtime.hubReject(reqId, -32000, err.message ?: "高危电脑操作审批失败") }
                }
            }
            return
        }
        if (method == "computerUse/emergencyStop") {
            (runtime.app as? com.galiais.agent.GaliaisApplication)?.computerUse?.acceptEmergencyStop(params.getBoolean("enabled"))
            return
        }
        if (method == "computerUse/changed") {
            (runtime.app as? com.galiais.agent.GaliaisApplication)?.computerUse?.refreshHostsAsync()
            return
        }
        if (method == "computerUse/buildProgress") {
            (runtime.app as? com.galiais.agent.GaliaisApplication)?.computerUse?.onBuildProgress(params)
            return
        }
        if (method == "computerUse/usbDetected") {
            (runtime.app as? com.galiais.agent.GaliaisApplication)?.computerUse?.onUsbDetectedEvent(params)
            return
        }
        if (method == "toolchains/progress") {
            (runtime.app as? com.galiais.agent.GaliaisApplication)?.toolchains?.onProgressEvent(params)
            return
        }
        if (packet.has("id") && method == "toolchains/aptStatus") {
            val reqId = packet.get("id")
            val isRootChroot = runtime.snapshot.value.mode != RUNTIME_MODE_PROOT &&
                java.io.File(runtime.app.filesDir, "linux/.galiais-ready").isFile
            runCatching { runtime.hubRespond(reqId, JSONObject().put("aptWritable", isRootChroot)) }
            return
        }
        if (method == "toolchains/cancelApt") {
            val pgid = activeAptPgid.getAndSet(0L)
            val proc = activeAptProcess.getAndSet(null)
            repo.scope.launch(kotlinx.coroutines.Dispatchers.IO) { killAptProcessGroup(pgid, proc) }
            return
        }
        if (packet.has("id") && method == "toolchains/aptExec") {
            val reqId = packet.get("id")
            repo.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val isRootChroot = runtime.snapshot.value.mode != RUNTIME_MODE_PROOT &&
                        java.io.File(runtime.app.filesDir, "linux/.galiais-ready").isFile
                    if (!isRootChroot) {
                        runCatching { runtime.hubRespond(reqId, JSONObject().put("ok", false).put("error", "当前为免 Root 模式，无系统 APT 写入权限")) }
                        return@launch
                    }
                    val act = params.optString("action").lowercase()
                    if (act !in setOf("update", "install", "remove", "clean")) {
                        runCatching { runtime.hubRespond(reqId, JSONObject().put("ok", false).put("error", "不允许的 APT 动作：$act")) }
                        return@launch
                    }
                    val pkgRe = Regex("^[a-z0-9][a-z0-9.+-]{0,80}$", RegexOption.IGNORE_CASE)
                    val pkgArr = params.optJSONArray("packages")
                    val pkgs = buildList {
                        if (pkgArr != null) {
                            for (i in 0 until pkgArr.length()) {
                                val p = pkgArr.optString(i).trim()
                                if (pkgRe.matches(p)) add(p)
                            }
                        }
                    }
                    if (act in setOf("install", "remove") && pkgs.isEmpty()) {
                        runCatching { runtime.hubRespond(reqId, JSONObject().put("ok", false).put("error", "缺少合法软件包名")) }
                        return@launch
                    }
                    if (act == "remove") {
                        val blocked = pkgs.filter { it.lowercase() in PROTECTED_APT_PKGS }
                        if (blocked.isNotEmpty()) {
                            runCatching {
                                runtime.hubRespond(
                                    reqId,
                                    JSONObject().put("ok", false).put("error", "安全拦截：禁止卸载核心系统包（${blocked.joinToString(", ")}）"),
                                )
                            }
                            return@launch
                        }
                    }
                    val linuxRoot = java.io.File(runtime.app.filesDir, "linux").absolutePath
                    val qRoot = "'" + linuxRoot.replace("'", "'\"'\"'") + "'"
                    val downloadConfig = settings.state.value.downloadNetwork.validated()
                    val configuredProxy = downloadConfig.resolvedProxyUrl(detectSystemProxy(runtime.app))
                    val aptProxy = if (downloadConfig.proxyMode == "none") "DIRECT" else configuredProxy.replaceFirst(Regex("^socks5:"), "socks5h:")
                    val networkArgs = buildList {
                        if (downloadConfig.preferIpv4) add("Acquire::ForceIPv4=true")
                        if (aptProxy.isNotBlank()) {
                            add("Acquire::http::Proxy=$aptProxy")
                            add("Acquire::https::Proxy=$aptProxy")
                        }
                    }.joinToString(" ") { "-o '" + it.replace("'", "'\"'\"'") + "'" }
                    val apt = "apt-get $networkArgs".trimEnd()
                    val aptCmd = when (act) {
                        "update" -> "$apt update -qq"
                        "clean" -> "$apt clean"
                        "install" -> "$apt install -y --no-install-recommends ${pkgs.joinToString(" ")}"
                        else -> "$apt remove -y ${pkgs.joinToString(" ")}"
                    }
                    val res = aptMutex.withLock {
                        val started = System.currentTimeMillis()
                        val pgidMarker = "__SOLBRAID_APT_PGID__:"
                        val body = "printf '%s%s\\n' '$pgidMarker' \"\$\$\"; exec chroot $qRoot /usr/bin/env DEBIAN_FRONTEND=noninteractive PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin $aptCmd"
                        val proc = com.galiais.agent.RootShell.process(com.galiais.agent.RootShell.cleanCommand(body, ownGroup = true))
                            .redirectErrorStream(true)
                            .start()
                        activeAptProcess.set(proc)
                        activeAptPgid.set(0L)
                        try {
                            val ring = StringBuilder()
                            val maxKeep = 65_536
                            val readerThread = Thread({
                                runCatching {
                                    proc.inputStream.bufferedReader(Charsets.UTF_8).use { br ->
                                        var firstLineChecked = false
                                        var aptPct = 25
                                        var lastEmitMs = 0L
                                        val tcRepo = (runtime.app as? com.galiais.agent.GaliaisApplication)?.toolchains
                                        while (true) {
                                            val line = br.readLine() ?: break
                                            if (!firstLineChecked && line.startsWith(pgidMarker)) {
                                                firstLineChecked = true
                                                val parsed = line.removePrefix(pgidMarker).trim().toLongOrNull() ?: 0L
                                                if (parsed > 1L) activeAptPgid.set(parsed)
                                                continue
                                            }
                                            firstLineChecked = true
                                            synchronized(ring) {
                                                if (ring.isNotEmpty()) ring.append('\n')
                                                ring.append(line)
                                                if (ring.length > maxKeep) {
                                                    ring.delete(0, ring.length - maxKeep)
                                                }
                                            }
                                            val cleanLine = line.trim()
                                            val nowMs = System.currentTimeMillis()
                                            if (cleanLine.isNotEmpty() && tcRepo != null && nowMs - lastEmitMs >= 300L) {
                                                lastEmitMs = nowMs
                                                aptPct = when {
                                                    cleanLine.startsWith("Setting up ") -> maxOf(aptPct, 82)
                                                    cleanLine.startsWith("Unpacking ") -> maxOf(aptPct, 62)
                                                    cleanLine.startsWith("Get:") -> (aptPct + 3).coerceAtMost(58)
                                                    else -> (aptPct + 2).coerceAtMost(90)
                                                }
                                                tcRepo.onProgressEvent(
                                                    JSONObject()
                                                        .put("id", "apt")
                                                        .put("stage", "apt")
                                                        .put("percent", aptPct)
                                                        .put("message", "apt-get $act…")
                                                        .put("logLine", cleanLine.take(180)),
                                                )
                                            }
                                        }
                                    }
                                }
                            }, "solbraid-apt-reader").apply { isDaemon = true; start() }
                            val finished = proc.waitFor(300L, java.util.concurrent.TimeUnit.SECONDS)
                            if (!finished) {
                                killAptProcessGroup(activeAptPgid.getAndSet(0L), proc)
                                runCatching { readerThread.join(1500L) }
                                JSONObject()
                                    .put("ok", false)
                                    .put("exitCode", -1)
                                    .put("ms", System.currentTimeMillis() - started)
                                    .put("error", "APT 执行超时（超过 300 秒），已自动中止并清理子进程组")
                                    .put("stderr", "APT 执行超时（超过 300 秒），已自动中止并清理子进程组")
                            } else {
                                runCatching { readerThread.join(1500L) }
                                val code = proc.exitValue()
                                val out = synchronized(ring) { ring.toString().takeLast(16_000) }
                                JSONObject()
                                    .put("ok", code == 0)
                                    .put("exitCode", code)
                                    .put("ms", System.currentTimeMillis() - started)
                                    .put("stdout", out)
                                    .put("stderr", if (code == 0) "" else out)
                            }
                        } finally {
                            val remainPgid = activeAptPgid.getAndSet(0L)
                            activeAptProcess.compareAndSet(proc, null)
                            if (proc.isAlive || remainPgid > 1L) killAptProcessGroup(remainPgid, proc)
                        }
                    }
                    runCatching { runtime.hubRespond(reqId, res) }
                } catch (err: Exception) {
                    runCatching { runtime.hubRespond(reqId, JSONObject().put("ok", false).put("error", err.message ?: "Root APT 执行失败")) }
                }
            }
            return
        }
        if (packet.has("id") && method in setOf("selfBuild/installApk", "selfBuild/hostStatus", "selfBuild/hostRollback", "selfBuild/requestRollback", "selfBuild/hostCleanup")) {
            val reqId = packet.get("id")
            val apkPath = params.optString("apkPath")
            repo.scope.launch {
                try {
                    val mobile = (runtime.app as com.galiais.agent.GaliaisApplication).mobileUse
                    val result = when (method) {
                        "selfBuild/hostStatus" -> mobile.selfBuildHostStatus()
                        "selfBuild/hostRollback" -> mobile.rollbackSelfBuildApk()
                        "selfBuild/requestRollback" -> mobile.rollbackSelfBuildApk(requireConfirmation = true)
                        "selfBuild/hostCleanup" -> mobile.cleanupSelfBuildWatchdog()
                        else -> mobile.installSelfBuildApk(
                            guestApkPath = apkPath,
                            requireConfirmation = params.optBoolean("requireConfirmation", false),
                            details = params.str("details"),
                            deferUntilIdle = params.optBoolean("deferUntilIdle", false),
                        )
                    }
                    runCatching { runtime.hubRespond(reqId, result) }
                } catch (cancel: CancellationException) {
                    runCatching { runtime.hubReject(reqId, -32000, "调起系统安装器已取消") }
                    throw cancel
                } catch (err: Exception) {
                    runCatching { runtime.hubReject(reqId, -32000, err.message ?: "调起系统安装器失败") }
                }
            }
            return
        }
        if (packet.has("id") && method == "agent/delegate") {
            val reqId = packet.get("id")
            val fromKind = EngineKind.of(params.optString("agentId"))
            val sessionKey = params.str("sessionId")?.let { ConversationKey(fromKind, it) }
            val rawTarget = params.str("targetAgent")?.trim()?.lowercase()
                ?.takeIf { it.isNotEmpty() && it != "inherit" && it != "self" }
            repo.delegation.requested(
                from = fromKind,
                requestId = reqId,
                parent = sessionKey,
                target = rawTarget?.let(EngineKind::of),
                task = params.optString("task"),
                cwd = params.str("cwd"),
                description = params.str("description"),
                model = params.str("model"),
                effort = params.str("effort"),
                serviceTier = params.str("serviceTier") ?: params.str("service_tier"),
                resumeSessionId = params.str("resumeSessionId"),
            )
            return
        }
        if (packet.has("id") && method == "agent/requestPermission") {
            val reqId = packet.get("id")
            val agentId = params.optString("agentId")
            val sessionId = params.str("sessionId")
            val kind = EngineKind.of(agentId)
            val key = sessionId?.let { ConversationKey(kind, it) }
            val toolCall = params.optJSONObject("toolCall") ?: JSONObject()
            val title = toolCall.str("title") ?: params.str("title") ?: "Agent 工具调用"
            val toolKind = toolCall.str("kind")?.lowercase().orEmpty()
            val rawInput = toolCall.optJSONObject("rawInput") ?: params
            val options = params.arr("options").objects().mapNotNull { option ->
                val id = option.str("optionId")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                PermissionOption(id, option.str("name") ?: id, option.optString("kind"))
            }
            val planMd = rawInput.str("plan")
                ?: rawInput.str("planMarkdown")
                ?: rawInput.str("Content")?.takeIf { isPlanArtifactPath(rawInput.str("Path") ?: rawInput.str("path")) }
            val planPath = rawInput.str("Path") ?: rawInput.str("path") ?: rawInput.str("planPath")
            val isPlanReview = toolKind == "plan" || title.equals("ExitPlanMode", ignoreCase = true) ||
                title.contains("plan", ignoreCase = true) && !planMd.isNullOrBlank() ||
                rawInput.optBoolean("RequestFeedback", false)
            if (isPlanReview && key != null && !planMd.isNullOrBlank()) {
                repo.upsertItem(key, TimelineItem.Plan(
                    id = "acp-plan-$reqId",
                    text = planMd,
                    title = extractPlanTitle(planMd, planPath),
                    filePath = planPath,
                    status = ItemStatus.RUNNING,
                ))
            }
            val diffChanges = acpFileDiffs(toolKind, rawInput, toolCall.arr("content").objects())
            repo.addRequest(PendingRequest.ToolApproval(
                engine = kind,
                requestId = reqId,
                conversation = key,
                toolName = title,
                input = rawInput,
                reason = toolCall.str("kind"),
                changes = diffChanges,
                permissionOptions = options,
                isExitPlanMode = isPlanReview,
                planMarkdown = planMd,
                planFilePath = planPath,
            ))
            return
        }
        if (packet.has("id") && method == "agent/requestUserInput") {
            val reqId = packet.get("id")
            val agentId = params.optString("agentId")
            val sessionId = params.str("sessionId")
            val kind = EngineKind.of(agentId)
            val key = sessionId?.let { ConversationKey(kind, it) }
            val rawQuestions = params.arr("questions").objects().ifEmpty {
                if (params.str("question") != null || params.str("prompt") != null) listOf(params) else emptyList()
            }
            val qs = rawQuestions.mapIndexed { idx, q ->
                val rawOpts = q.optJSONArray("options")
                val labels = mutableListOf<String>()
                val descs = mutableListOf<String>()
                val previews = mutableListOf<String>()
                if (rawOpts != null) {
                    for (i in 0 until rawOpts.length()) {
                        val el = rawOpts.opt(i)
                        when (el) {
                            is JSONObject -> {
                                labels += el.optString("label").ifBlank { el.optString("title").ifBlank { el.optString("value") } }
                                descs += el.optString("description")
                                previews += el.optString("markdown").ifBlank { el.optString("preview") }
                            }
                            is String -> {
                                labels += el
                                descs += ""
                                previews += ""
                            }
                        }
                    }
                }
                val isMulti = q.optBoolean(
                    "multiSelect",
                    q.optBoolean(
                        "is_multi_select",
                        q.optBoolean("isMultiSelect", q.optBoolean("multiple", q.optBoolean("allowMultiple", false))),
                    ),
                )
                Question(
                    id = q.optString("id").ifBlank { q.optString("question").ifBlank { "q_$idx" } },
                    header = q.optString("header"),
                    text = q.optString("question").ifBlank { q.optString("prompt").ifBlank { q.optString("title") } },
                    options = labels,
                    allowOther = q.optBoolean("allowOther", q.optBoolean("isOther", true)),
                    secret = q.optBoolean("secret", q.optBoolean("isSecret", false)),
                    optionDescriptions = descs,
                    multiSelect = isMulti,
                    optionPreviews = previews,
                )
            }
            if (qs.isNotEmpty()) {
                repo.addRequest(PendingRequest.UserInput(kind, reqId, key, qs, protocol = "acp_question"))
            } else {
                runtime.hubRespond(reqId, jsonOf("cancelled" to true, "answers" to JSONObject()))
            }
            return
        }
        if (packet.has("id") && method == "agent/requestElicitation") {
            val reqId = packet.get("id")
            val agentId = params.optString("agentId")
            val sessionId = params.str("sessionId")
            val kind = EngineKind.of(agentId)
            val key = sessionId?.let { ConversationKey(kind, it) }
            repo.addRequest(PendingRequest.Elicitation(
                engine = kind,
                requestId = reqId,
                conversation = key,
                message = listOfNotNull(params.str("title"), params.str("message") ?: params.str("description")).joinToString("\n"),
                raw = params,
                schemaFields = parseElicitationSchema(params),
                url = params.str("url"),
                serverName = params.str("serverName"),
                mode = params.str("mode") ?: if (params.str("url") != null) "url" else "form",
            ))
            return
        }
        when (method) {
            "hub/disconnected" -> {
                val message = params.optString("message", "外部 Agent 服务已断开")
                turnTracker.failAll(IllegalStateException(message))
                reset()
                repo.requests.value.filter { restartAffects(EngineKind.HUB, it.engine) }.forEach { repo.removeRequest(it.engine, it.requestId) }
                repo.conversations.value.keys.filter { restartAffects(EngineKind.HUB, it.engine) }.forEach { key ->
                    repo.update(key) { it.copy(running = false, loaded = false, turnStartedAt = null) }
                    repo.upsertItem(key, TimelineItem.Notice("hub-disconnected", message, error = true))
                }
                repo.notify("外部 Agent 服务已断开，请重启运行环境")
            }
            "galiais/requestResolved" -> params.opt("id")?.let { id ->
                repo.requests.value.filter { restartAffects(EngineKind.HUB, it.engine) && it.requestId.toString() == id.toString() }
                    .forEach { repo.removeRequest(it.engine, id) }
            }
            "usage/updated" -> {
                usageLedgerVersionFlow.value += 1L
            }
            "accounts/changed" -> {
                val changedAgent = params.optString("agentId").trim().lowercase()
                val switched = params.optBoolean("switched", false)
                if (switched && changedAgent == "antigravity") {
                    invalidateAntigravityOfficialModelCaches()
                    applyAntigravityAccountModelSync(params)
                }
                accountSwitchVersionFlow.value += 1L
            }
            "sessions/modelSynced" -> {
                val agId = params.cleanStr("agentId") ?: return
                val sid = params.cleanStr("sessionId") ?: return
                val kind = EngineKind.of(agId)
                val key = ConversationKey(kind, sid)
                val parsedModels = parseHubModelOptions(params.optJSONArray("availableModels"), isAgyOfficial = kind.isAntigravityFamily)
                val parsedConfigs = parseConfigOptions(params.optJSONArray("configOptions"))
                applyHubSessionModelUpdate(
                    key = key,
                    model = params.cleanStr("model"),
                    effort = params.cleanStr("effort"),
                    models = parsedModels,
                    configs = parsedConfigs,
                    contextWindow = params.optLong("contextWindow", 0L).takeIf { it > 0L },
                )
            }
            "sessions/started", "sessions/completed", "sessions/failed" -> {
                val kind = EngineKind.of(params.getString("agentId"))
                val key = ConversationKey(kind, params.getString("sessionId"))
                val turnId = params.str("turnId")
                if (method == "sessions/started") {
                    val messageId = params.str("messageId")
                    if (!turnTracker.markAccepted(key, messageId, turnId)) return
                    repo.update(key) { state ->
                        state.copy(
                            running = true,
                            turnStartedAt = state.turnStartedAt ?: System.currentTimeMillis(),
                            turnDiff = null,
                        )
                    }
                } else {
                    if (!turnTracker.claimTerminal(key, turnId)) return
                    val ctxObj = params.optJSONObject("contextUsage")
                    val ctxUsed = ctxObj?.optLong("used", -1L)?.takeIf { it >= 0L }
                    val ctxSize = ctxObj?.optLong("size", -1L)?.takeIf { it > 0L }
                    params.optJSONObject("usage")?.let { u ->
                        val rawIn = u.optLong("inputTokens", 0L)
                        val outTok = u.optLong("outputTokens", 0L)
                        val cacheTok = u.optLong("cachedReadTokens", 0L)
                        val cacheWriteTok = u.optLong("cachedWriteTokens", 0L)
                        val thoughtTok = u.optLong("thoughtTokens", 0L)
                        val inTok = if (rawIn > 0L && rawIn < cacheTok + cacheWriteTok) rawIn + cacheTok + cacheWriteTok else rawIn.coerceAtLeast(cacheTok + cacheWriteTok)
                        val totalTok = u.optLong("totalTokens", inTok + outTok).coerceAtLeast(inTok + outTok)
                        if (ctxUsed != null || totalTok > 0L || inTok > 0L || outTok > 0L) {
                            repo.update(key) { st ->
                                val prev = st.tokenUsage
                                val resolvedWindow = ctxSize ?: prev?.contextWindow
                                    ?: contextWindowFor(st.providerId, st.model) ?: inferModelContextWindow(st.model)
                                // 优先保持 usage_update / contextUsage 上报的真实上下文窗口占用，绝不用本轮累计账单 totalTok 覆盖！
                                val currentContext = ctxUsed ?: prev?.totalTokens ?: totalTok
                                val nextSessionTotal = (prev?.sessionTotalTokens ?: 0L) + totalTok.coerceAtLeast(0L)
                                val hasTurnTokens = inTok > 0L || outTok > 0L
                                val resolvedIn = if (inTok > 0L) inTok else (prev?.inputTokens ?: currentContext)
                                val resolvedCacheRead = if (hasTurnTokens) cacheTok.coerceAtMost(resolvedIn) else (prev?.cachedInputTokens ?: 0L)
                                val resolvedCacheWrite = if (hasTurnTokens) cacheWriteTok.coerceAtMost((resolvedIn - resolvedCacheRead).coerceAtLeast(0L)) else (prev?.cacheWriteTokens ?: 0L)
                                st.copy(
                                    tokenUsage = TokenUsage(
                                        totalTokens = currentContext,
                                        inputTokens = resolvedIn,
                                        cachedInputTokens = resolvedCacheRead,
                                        cacheWriteTokens = resolvedCacheWrite,
                                        outputTokens = if (hasTurnTokens) outTok else (prev?.outputTokens ?: 0L),
                                        reasoningTokens = if (hasTurnTokens) thoughtTok else (prev?.reasoningTokens ?: 0L),
                                        contextWindow = resolvedWindow,
                                        sessionTotalTokens = nextSessionTotal.takeIf { it > 0L },
                                    ),
                                )
                            }
                        }
                    } ?: run {
                        if (ctxUsed != null || ctxSize != null) {
                            repo.update(key) { st ->
                                val prev = st.tokenUsage
                                st.copy(
                                    tokenUsage = TokenUsage(
                                        totalTokens = ctxUsed ?: (prev?.totalTokens ?: 0L),
                                        inputTokens = prev?.inputTokens ?: (ctxUsed ?: 0L),
                                        cachedInputTokens = prev?.cachedInputTokens ?: 0L,
                                        cacheWriteTokens = prev?.cacheWriteTokens ?: 0L,
                                        outputTokens = prev?.outputTokens ?: 0L,
                                        reasoningTokens = prev?.reasoningTokens ?: 0L,
                                        contextWindow = ctxSize ?: prev?.contextWindow
                                            ?: contextWindowFor(st.providerId, st.model) ?: inferModelContextWindow(st.model),
                                        sessionTotalTokens = prev?.sessionTotalTokens,
                                    ),
                                )
                            }
                        }
                    }
                    if (method == "sessions/completed") {
                        val stopReason = params.optString("stopReason", "end_turn")
                        val finalText = params.optString("text")
                        if (params.has("remoteSessionId")) params.str("remoteSessionId")?.let { remoteSessionId ->
                            repo.update(key) { it.copy(remoteSessionId = remoteSessionId) }
                        }
                        if (stopReason != "cancelled" && isSoftAgentErrorMessage(finalText)) {
                            val cleanErr = stripSoftErrorPrefix(finalText).ifBlank { "${kind.label} 执行失败" }
                            repo.findItem(key, "")
                            repo.update(key) { st ->
                                val cleaned = stripCurrentTurnSoftErrorAgentMessages(st.items, cleanErr)
                                if (cleaned === st.items) st else st.copy(items = cleaned)
                            }
                            finishTurn(key, params.str("turnDiff"))
                            addTurnNotice(key, TimelineItem.Notice("hub-failure-${turnId ?: newId()}", cleanErr, error = true))
                            turnTracker.failClaimed(key, EngineException(-32000, cleanErr))
                        } else {
                            if (shouldSynthesizeCompletedAgentMessage(repo.state(key)?.items.orEmpty(), finalText)) {
                                normalizeSoftErrorAgentMessage("agent-" + newId(), finalText).forEach { synthesized ->
                                    if (synthesized is TimelineItem.Notice) addTurnNotice(key, synthesized)
                                    else repo.upsertItem(key, synthesized)
                                }
                            }
                            finishTurn(key, params.str("turnDiff"))
                            if (stopReason == "cancelled") {
                                addTurnNotice(key, TimelineItem.Notice("cancelled-" + (turnId ?: newId()), "已中断"))
                            }
                            turnTracker.finishClaimed(key, HubTurnOutcome(turnId, stopReason, finalText))
                        }
                    } else {
                        val errMsg = stripSoftErrorPrefix(params.optString("message")).ifBlank { "${kind.label} 执行失败" }
                        repo.findItem(key, "")
                        repo.update(key) { st ->
                            val cleaned = stripCurrentTurnSoftErrorAgentMessages(st.items, errMsg)
                            if (cleaned === st.items) st else st.copy(items = cleaned)
                        }
                        finishTurn(key, null)
                        addTurnNotice(key, TimelineItem.Notice("hub-failure-${turnId ?: newId()}", errMsg, error = true))
                        turnTracker.failClaimed(key, EngineException(-32000, errMsg))
                    }
                }
            }
            "agents/installProgress" -> {
                val id = params.getString("agentId")
                val progress = AgentInstallProgress.fromJson(params.getJSONObject("installation"))
                val current = statusesFlow.value[id] ?: AgentRuntimeStatus(id)
                if (current.installation?.phase?.active == true && current.installation.operationId != progress.operationId) return
                statusesFlow.value = statusesFlow.value + (id to current.copy(installation = progress, installing = progress.phase.active,
                    installError = if (progress.phase == AgentInstallPhase.FAILED) params.str("error") else null))
            }
            "agents/installLog" -> {
                val id = params.optString("agentId")
                val line = params.optString("line")
                val prev = installLogsFlow.value[id].orEmpty()
                installLogsFlow.value = installLogsFlow.value + (id to (prev + line).takeLast(200))
                if (params.optBoolean("done")) {
                    val result = params.obj("status")?.let(::parseStatus)
                        ?: (statusesFlow.value[id] ?: AgentRuntimeStatus(id)).copy(installing = false,
                            installError = if (params.optBoolean("ok") || params.optBoolean("cancelled")) null else line)
                    val current = statusesFlow.value[id]
                    if (current?.installation?.phase?.active != true || current.installation.operationId == result.installation?.operationId)
                        statusesFlow.value = statusesFlow.value + (id to result)
                }
            }
            "agents/authEvent" -> {
                val id = params.optString("agentId")
                val line = params.optString("line")
                val url = params.str("url")
                val deviceCode = params.str("deviceCode")
                val needsInput = params.optBoolean("needsInput", false)
                val done = params.optBoolean("done", false)
                val ok = if (params.has("ok")) params.optBoolean("ok") else null
                if (done && ok == true) {
                    authStatesFlow.value = authStatesFlow.value - id
                    authCompletedVersionFlow.value++
                    val label = when (id) {
                        "claude" -> "Claude Code"
                        "codex" -> "Codex"
                        "antigravity" -> "Antigravity"
                        else -> AgentCatalog.find(id)?.name ?: id
                    }
                    repo.notify("$label 授权登录已完成")
                } else {
                    val prev = authStatesFlow.value[id] ?: AgentAuthState(id, running = true)
                    authStatesFlow.value = authStatesFlow.value + (id to prev.copy(
                        running = !done,
                        url = url ?: prev.url,
                        deviceCode = deviceCode ?: prev.deviceCode,
                        needsInput = if (done) false else (needsInput || prev.needsInput),
                        lines = (if (line.isNotBlank()) prev.lines + line else prev.lines).takeLast(80),
                        done = done,
                        ok = ok ?: prev.ok,
                    ))
                }
            }
            "agents/hibernated" -> {
                val id = params.optString("agentId")
                statusesFlow.value[id]?.let {
                    statusesFlow.value = statusesFlow.value + (id to it.copy(running = false))
                }
            }
            "pty/output", "pty/closed", "pty/sessionsChanged" -> terminals.onPacket(method, params)
            "git/cloneLog" -> {
                val line = params.optString("line")
                if (line.isNotBlank()) cloneLogsFlow.value = (cloneLogsFlow.value + line).takeLast(120)
            }

            "plugins/changed" -> {
                repo.scope.launch {
                    runCatching { repo.extensions.refreshHostPlugins() }
                    runCatching { repo.refresh() }
                }
            }
            "agent/event" -> handleAgentEvent(params)
        }
    }

    private fun handleAgentEvent(params: JSONObject) {
        val agentId = params.optString("agentId")
        val sessionId = params.optString("sessionId")
        if (agentId.isBlank() || sessionId.isBlank()) return
        val key = ConversationKey(EngineKind.of(agentId), sessionId)
        when (params.optString("kind")) {
            "session-title" -> params.str("title")?.takeIf { it.isNotBlank() && repo.state(key) != null }?.let { title ->
                repo.update(key) { it.copy(summary = it.summary.copy(title = title)) }
            }
            "notice" -> repo.upsertItem(key, TimelineItem.Notice("notice-" + newId(), params.optString("text"), params.optBoolean("error")))
            "thought-reset" -> {
                repo.findItem(key, "")
                val discardPartial = params.optBoolean("discardPartial", true)
                val discardUncommittedStep = params.optBoolean("discardUncommittedStep", discardPartial)
                val oldThoughtId = activeThoughtMsgId.remove(key)
                val oldStreamId = if (discardUncommittedStep) activeStreamMsgId.remove(key) else null
                val focus = params.str("focus")?.takeIf { it.isNotBlank() }
                val endedAt = System.currentTimeMillis()
                repo.update(key) { state ->
                    val rolledBack = if (discardPartial || discardUncommittedStep) {
                        discardUncommittedTurnStepItems(
                            state.items,
                            discardThought = discardPartial || discardUncommittedStep,
                            discardMessage = discardUncommittedStep,
                        )
                    } else state.items
                    val lastUserIdx = rolledBack.indexOfLast { it is TimelineItem.UserMessage }
                    val nextItems = rolledBack.mapIndexedNotNull { idx, item ->
                        if (idx <= lastUserIdx) return@mapIndexedNotNull item
                        when {
                            discardPartial && item is TimelineItem.Reasoning && (item.id == oldThoughtId || item.streaming) -> null
                            discardUncommittedStep && item is TimelineItem.AgentMessage && (item.id == oldStreamId || item.streaming) -> null
                            item is TimelineItem.Reasoning && (item.id == oldThoughtId || item.streaming) -> item.copy(
                                text = item.text.trimEnd(),
                                streaming = false,
                                completedAtMs = item.completedAtMs ?: endedAt,
                            )
                            else -> item
                        }
                    }
                    state.copy(items = nextItems, focusText = focus ?: state.focusText)
                }
            }
            "turn-retry" -> {
                // 先刷出已缓冲的流式分片，再回滚当前未提交步骤的全部思考块与半截回复文本，杜绝断连重连后重复推理和重复回复。
                repo.findItem(key, "")
                val oldStreamId = activeStreamMsgId.remove(key)
                val oldThoughtId = activeThoughtMsgId.remove(key)
                val clearPartialThought = params.optBoolean("clearPartialThought", true)
                val discardSoftReply = params.optBoolean("discardSoftReply", true)
                val discardUncommittedStep = params.optBoolean("discardUncommittedStep", clearPartialThought)
                val attempt = params.optInt("attempt", 1)
                val maxAttempts = params.optInt("maxAttempts", 3)
                val delaySec = ((params.optLong("delayMs", 2000L) + 500L) / 1000L).coerceAtLeast(1L)
                val reason = params.str("reason").orEmpty().ifBlank { "网络波动" }
                val statusText = params.str("focus") ?: "${reason}，${delaySec}秒后自动重试（第 ${attempt}/${maxAttempts} 次）…"
                val endedAt = System.currentTimeMillis()
                repo.update(key) { state ->
                    val rolledBack = if (clearPartialThought || discardUncommittedStep) {
                        discardUncommittedTurnStepItems(
                            state.items,
                            discardThought = clearPartialThought || discardUncommittedStep,
                            discardMessage = discardSoftReply || discardUncommittedStep,
                        )
                    } else state.items
                    val lastUserIdx = rolledBack.indexOfLast { it is TimelineItem.UserMessage }
                    val nextItems = rolledBack.mapIndexedNotNull { idx, item ->
                        if (idx <= lastUserIdx) return@mapIndexedNotNull item
                        when {
                            discardSoftReply && item is TimelineItem.AgentMessage && (item.id == oldStreamId || item.text.contains("network issue", ignoreCase = true) || item.text.trim().startsWith("⚠")) -> null
                            clearPartialThought && item is TimelineItem.Reasoning && (item.id == oldThoughtId || item.streaming) -> null
                            item is TimelineItem.Reasoning && item.streaming -> item.copy(
                                text = item.text.trimEnd(),
                                streaming = false,
                                completedAtMs = item.completedAtMs ?: endedAt,
                            )
                            item is TimelineItem.AgentMessage && item.streaming -> item.copy(streaming = false)
                            else -> item
                        }
                    }
                    state.copy(items = nextItems, focusText = statusText)
                }
            }
            "acp-update" -> handleAcpUpdate(key, params.optJSONObject("update") ?: return)
        }
    }

    private fun handleAcpUpdate(key: ConversationKey, update: JSONObject) {
        val type = update.optString("sessionUpdate")
        if (type in setOf("user_message_complete", "agent_message_chunk", "agent_thought_chunk", "tool_call", "plan")) {
            userStreams[key]?.boundary { id, text -> appendUserChunk(key, id, text) }
        }
        when (type) {
            "user_message_chunk" -> {
                val text = update.optJSONObject("content")?.optString("text") ?: update.optString("text")
                if (text.isEmpty()) return
                val id = update.cleanStr("itemId") ?: update.cleanStr("messageId") ?: update.cleanStr("clientMessageId")
                userStreams.getOrPut(key) { AcpUserStream() }.append(id, text, update.cleanStr("clientMessageId")) { target, delta ->
                    appendUserChunk(key, target, delta)
                }
            }
            "session_info_update" -> {
                val newTitle = update.cleanStr("title") ?: update.cleanStr("name")
                val newPreview = update.cleanStr("preview") ?: update.cleanStr("summary")
                if (newTitle != null || newPreview != null) {
                    repo.update(key) { st ->
                        st.copy(
                            summary = st.summary.copy(
                                title = newTitle ?: st.summary.title,
                                preview = newPreview ?: st.summary.preview,
                                updatedAt = System.currentTimeMillis(),
                            ),
                        )
                    }
                }
            }
            "agent_message_complete" -> closeActiveMessage(key)
            "agent_thought_complete" -> closeActiveThought(key)
            "agent_message_chunk" -> {
                val text = update.optJSONObject("content")?.optString("text") ?: update.optString("text")
                if (text.isEmpty()) return
                if (activeStreamMsgId[key] == null && isSoftAgentErrorMessage(text)) {
                    // 兜底拦截未升级或直连驱动发出的单块软错误文本，避免在正文区闪现黑色 `⚠ ...` 气泡。
                    return
                }
                if (text.isNotBlank() && !text.trim().startsWith("⚠")) {
                    clearTransientNetworkFocusIfPresent(repo, key)
                }
                closeActiveThought(key)
                val incomingId = update.str("itemId")?.takeIf { it.isNotBlank() }
                val prevId = activeStreamMsgId[key]
                if (incomingId != null && prevId != null && prevId != incomingId) {
                    closeActiveMessage(key)
                }
                val id = incomingId?.also { activeStreamMsgId[key] = it }
                    ?: activeStreamMsgId.getOrPut(key) { "agent-" + newId() }
                repo.appendStreamingDelta(key, id, text, "agent") { TimelineItem.AgentMessage(id, "", streaming = true) }
            }
            "agent_thought_chunk" -> {
                val raw = update.optJSONObject("content")?.optString("text") ?: update.optString("text")
                if (raw.isEmpty()) return
                if (raw.isNotBlank()) clearTransientNetworkFocusIfPresent(repo, key)
                closeActiveMessage(key)
                val incomingId = update.str("itemId")?.takeIf { it.isNotBlank() }
                val prevId = activeThoughtMsgId[key]
                if (incomingId != null && prevId != null && prevId != incomingId) {
                    closeActiveThought(key)
                }
                val id = incomingId?.also { activeThoughtMsgId[key] = it }
                    ?: activeThoughtMsgId.getOrPut(key) { "thought-" + newId() }
                val now = System.currentTimeMillis()
                val cleaned = if (raw.contains("\n\n\n")) raw.replace(MULTI_NL_RE, "\n\n") else raw
                repo.appendStreamingDelta(key, id, cleaned, "reasoning") { TimelineItem.Reasoning(id, "", streaming = true, startedAtMs = now) }
            }
            "tool_call", "tool_call_update" -> {
                clearTransientNetworkFocusIfPresent(repo, key)
                val callId = update.str("toolCallId") ?: ("tool-" + newId())
                val existing = repo.findItem(key, callId)
                val incomingTitle = update.str("title")?.takeIf { it.isNotBlank() }
                val title = incomingTitle ?: (existing as? TimelineItem.ToolCall)?.name.orEmpty()
                val kindStr = update.str("kind")?.takeIf { it.isNotBlank() }?.lowercase()
                    ?: (existing as? TimelineItem.ToolCall)?.kind.orEmpty()
                val rawInputObj = toolInputObject(update.opt("rawInput"))
                    ?: toolInputObject((existing as? TimelineItem.ToolCall)?.input)
                val metaTools = interceptedMetaTools.getOrPut(key) { AcpPlanToolTracker() }
                // 原生步骤清单与焦点状态工具拦截（兼容 Antigravity "Run update_steps" / "Run update_focus" / "Run task_boundary" 及其完成态更新）
                if (callId in metaTools || isAcpMetaToolTitle(title)) {
                    // 闭合当前思考/正文气泡避免跨元工具无缝粘连，但不插入已提交工具卡，保留断连回滚能力。
                    if (update.optString("sessionUpdate") == "tool_call") {
                        closeActiveMessage(key)
                        closeActiveThought(key)
                    }
                    metaTools.update(callId, title, rawInputObj, update.optString("status"))?.let { (metaTitle, input) ->
                        tryApplyAcpStepChecklist(key, metaTitle, input)
                    }
                    return
                }
                if (update.optString("sessionUpdate") == "tool_call") {
                    closeActiveMessage(key)
                    closeActiveThought(key)
                }
                val st = when (update.optString("status").lowercase()) {
                    "completed" -> ItemStatus.COMPLETED
                    "failed" -> ItemStatus.FAILED
                    "cancelled", "canceled", "declined" -> ItemStatus.DECLINED
                    "" -> when (existing) {
                        is TimelineItem.ToolCall -> existing.status
                        is TimelineItem.CommandRun -> existing.status
                        is TimelineItem.FileEdit -> existing.status
                        else -> ItemStatus.RUNNING
                    }
                    else -> ItemStatus.RUNNING
                }
                val input = update.opt("rawInput")?.takeUnless { it == JSONObject.NULL }?.toString()
                    ?: update.optJSONArray("locations")?.takeIf { it.length() > 0 }?.let { jsonOf("locations" to it).toString() }.orEmpty()
                val rawOutputAny = update.opt("rawOutput")?.takeUnless { it == JSONObject.NULL }
                val contentBlocks = update.arr("content").objects()
                val terminal = acpTerminalEvent(update, contentBlocks)
                val terminalCalls = terminalAcpCalls.getOrPut(key) { mutableSetOf() }
                if (terminal.isTerminal) terminalCalls.add(callId)
                val diffBlocks = acpFileDiffs(kindStr, rawInputObj, contentBlocks)
                val outputText = extractAcpOutputText(rawOutputAny, contentBlocks)

                // 原生计划 Artifact 文件识别（implementation_plan.md / plan.md / ArtifactMetadata 计划文档 / ACP locations）
                val locations = update.arr("locations").objects()
                val writtenPlan = extractAcpPlanArtifact(title, rawInputObj, diffBlocks, locations)
                if (writtenPlan != null) {
                    val reqFeedback = writtenPlan.requestFeedback
                    repo.upsertItem(key, TimelineItem.Plan(
                        id = writtenPlan.path?.let(::sanitizeBrainPlanId) ?: "plan-$callId",
                        text = writtenPlan.text,
                        title = extractPlanTitle(writtenPlan.text, writtenPlan.path),
                        streaming = st == ItemStatus.RUNNING,
                        filePath = writtenPlan.path,
                        status = if (st == ItemStatus.RUNNING || reqFeedback) ItemStatus.RUNNING else st,
                        requestFeedback = reqFeedback,
                        summary = writtenPlan.summary,
                        artifactType = writtenPlan.artifactType,
                    ))
                }

                // Keep edit calls with no diff as tools so their parameters and errors remain visible.
                val isFileEdit = existing is TimelineItem.FileEdit || diffBlocks.isNotEmpty()
                val rawCommand = rawInputObj?.str("command") ?: rawInputObj?.str("cmd") ?: rawInputObj?.str("CommandLine")
                val hasOrchestrationScript = rawInputObj?.str("code")?.isNotBlank() == true || rawInputObj?.str("script")?.isNotBlank() == true
                val isCommand = existing is TimelineItem.CommandRun || (!isFileEdit && (rawCommand != null || terminal.isTerminal || (kindStr == "execute" && !hasOrchestrationScript)))

                when {
                    isFileEdit -> {
                        repo.upsertItem(key, TimelineItem.FileEdit(callId, diffBlocks, st).preserveToolDetails(existing))
                    }
                    isCommand -> {
                        commandStartedAt.putIfAbsent(callId, System.currentTimeMillis())
                        val titleCommand = if (terminal.isTerminal || callId in terminalCalls) {
                            acpCommandTitle(incomingTitle, rawCommand?.isNotBlank() == true)
                        } else null
                        val previousCommand = (existing as? TimelineItem.CommandRun)?.command?.takeIf { it.isNotBlank() }
                        val cmd = rawCommand?.takeIf { it.isNotBlank() } ?: titleCommand ?: previousCommand
                            ?: title.ifBlank { "执行命令" }
                        val cmdCwd = rawInputObj?.str("cwd") ?: rawInputObj?.str("Cwd") ?: terminal.cwd
                            ?: (existing as? TimelineItem.CommandRun)?.cwd
                        val exitCode = terminal.exitCode ?: (rawOutputAny as? JSONObject)?.let { o ->
                            if (o.has("exitCode")) o.optInt("exitCode") else if (o.has("exit_code")) o.optInt("exit_code") else null
                        } ?: if (st == ItemStatus.COMPLETED) 0 else null
                        val durMs = if (st == ItemStatus.COMPLETED || st == ItemStatus.FAILED) {
                            commandStartedAt.remove(callId)?.let { (System.currentTimeMillis() - it).coerceAtLeast(0L) }
                        } else null
                        val previousOutput = (existing as? TimelineItem.CommandRun)?.output.orEmpty()
                        // Legacy pi-acp sessions stream bash output as `_meta.terminal_output.data` deltas.
                        val output = when {
                            terminal.outputDelta != null -> (previousOutput + terminal.outputDelta).takeLast(200_000)
                            outputText != null -> outputText
                            else -> previousOutput.ifBlank { (existing as? TimelineItem.ToolCall)?.result.orEmpty() }
                        }
                        repo.upsertItem(key, TimelineItem.CommandRun(callId, cmd, cmdCwd,
                            output, exitCode, st, durationMs = durMs).preserveToolDetails(existing))
                        if (st == ItemStatus.COMPLETED || st == ItemStatus.FAILED || st == ItemStatus.DECLINED) {
                            terminalCalls.remove(callId)
                        }
                    }
                    else -> {
                        val normalizedName = when (kindStr) {
                            "read" -> title.ifBlank { "Read" }
                            "search" -> title.ifBlank { "Grep" }
                            "fetch" -> title.ifBlank { "WebFetch" }
                            else -> title.ifBlank { "工具调用" }
                        }
                        val preservedKind = kindStr.takeIf { it.isNotBlank() }
                        repo.upsertItem(key, TimelineItem.ToolCall(callId, normalizedName, input, outputText, st,
                            kind = preservedKind).preserveToolDetails(existing))
                    }
                }
            }
            "plan" -> {
                clearTransientNetworkFocusIfPresent(repo, key)
                val steps = parsePlanSteps(update.arr("entries"))
                val explanation = update.str("explanation") ?: update.str("title")
                if (update.optJSONArray("entries") != null || update.optBoolean("clear", false)) {
                    repo.update(key) { it.copy(plan = steps, planExplanation = if (steps.isEmpty()) null else explanation ?: it.planExplanation) }
                }
                val planMd = update.str("markdown") ?: update.str("text") ?: update.str("plan")
                if (!planMd.isNullOrBlank()) {
                    val planPath = update.str("path")
                    val planId = update.str("id") ?: planPath?.let(::sanitizeBrainPlanId) ?: "acp-plan-${key.id}"
                    val reqFeedback = update.optBoolean("requestFeedback", false)
                    val artType = update.str("artifactType") ?: inferPlanArtifactType(planPath)
                    if (artType == "task" && update.optJSONArray("entries") == null && !update.optBoolean("clear")) {
                        val checklist = parsePlanChecklist(planMd)
                        repo.update(key) { it.copy(plan = checklist, planExplanation = if (checklist.isEmpty()) null else "执行步骤") }
                    }
                    repo.upsertItem(key, TimelineItem.Plan(
                        id = planId,
                        text = planMd,
                        title = update.str("title") ?: extractPlanTitle(planMd, planPath),
                        filePath = planPath,
                        status = if (reqFeedback) ItemStatus.RUNNING else ItemStatus.COMPLETED,
                        requestFeedback = reqFeedback,
                        summary = update.str("summary"),
                        artifactType = artType,
                    ))
                }
            }
            "focus_update" -> {
                val focus = update.str("focus") ?: update.str("text")
                if (!focus.isNullOrBlank()) {
                    repo.update(key) { it.copy(focusText = focus) }
                }
            }
            "available_commands_update" -> {
                dynamicCommands[key] = update.arr("availableCommands").objects().mapNotNull(::parseAgentSlashCommand)
            }
            "current_mode_update" -> {
                update.str("currentModeId")?.let { m -> repo.update(key) { it.copy(permissionMode = m) } }
            }
            "config_option_update" -> {
                val arr = update.optJSONArray("configOptions")
                updateConfigOptions(key, arr)
                normalizeEffortValue(parseConfigOptions(arr).firstOrNull { it.id == "thought_level" }?.currentValue)?.let { eff ->
                    repo.update(key) { st -> st.copy(effort = clampEffort(settings, st.providerId, st.model, eff)) }
                }
            }
            "usage_update" -> {
                val used = update.optLong("used", -1L)
                val size = update.optLong("size", -1L).takeIf { it > 0L }
                if (used >= 0L || size != null) {
                    repo.update(key) { state ->
                        val prev = state.tokenUsage
                        state.copy(
                            tokenUsage = TokenUsage(
                                totalTokens = if (used >= 0L) used else (prev?.totalTokens ?: 0L),
                                inputTokens = prev?.inputTokens ?: if (used >= 0L) used else 0L,
                                cachedInputTokens = prev?.cachedInputTokens ?: 0L,
                                cacheWriteTokens = prev?.cacheWriteTokens ?: 0L,
                                outputTokens = prev?.outputTokens ?: 0L,
                                reasoningTokens = prev?.reasoningTokens ?: 0L,
                                contextWindow = size ?: prev?.contextWindow
                                    ?: contextWindowFor(state.providerId, state.model) ?: inferModelContextWindow(state.model),
                                sessionTotalTokens = prev?.sessionTotalTokens,
                            ),
                        )
                    }
                }
            }
            "available_models_update" -> {
                val rawModels = update.arr("availableModels").objects().mapNotNull { m ->
                    val id = m.str("modelId") ?: m.str("id") ?: return@mapNotNull null
                    ModelOption(
                        id = id,
                        label = m.str("name") ?: id,
                        description = m.optString("description"),
                        efforts = m.arr("efforts").strings(),
                    )
                }
                val models = if (key.engine.isAntigravityFamily) canonicalizeAgyModels(rawModels) else rawModels
                if (models.isNotEmpty()) availableModels[key] = models
            }
        }
    }

    internal fun sanitizeBrainPlanId(path: String): String =
        "brain-" + path.substringAfterLast('/').replace(Regex("[^a-zA-Z0-9._-]"), "_")

    private data class ExtractedPlanArtifact(
        val path: String?,
        val text: String,
        val requestFeedback: Boolean,
        val summary: String?,
        val artifactType: String,
    )

    private fun inferPlanArtifactType(path: String?): String {
        val file = path?.lowercase()?.replace('\\', '/')?.substringAfterLast('/').orEmpty()
        return when {
            file == "implementation_plan.md" || file == "plan.md" -> "implementation_plan"
            file == "walkthrough.md" -> "walkthrough"
            file == "task.md" -> "task"
            else -> "plan"
        }
    }

    private fun isPlanArtifactPath(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val lower = path.lowercase().replace('\\', '/')
        val file = lower.substringAfterLast('/')
        return file == "implementation_plan.md" || file == "plan.md" ||
            (lower.contains("/brain/") && file.endsWith(".md") && (file.contains("plan") || file.contains("walkthrough") || file == "task.md")) ||
            (lower.contains("/.claude/plans/") && file.endsWith(".md"))
    }

    private fun extractAcpPlanArtifact(
        title: String,
        rawInput: JSONObject?,
        diffs: List<FileDiff>,
        locations: List<JSONObject> = emptyList(),
    ): ExtractedPlanArtifact? {
        val locPath = locations.firstNotNullOfOrNull { it.str("path") ?: it.str("uri")?.removePrefix("file://") }
        val path = rawInput?.str("Path") ?: rawInput?.str("TargetFile") ?: rawInput?.str("path")
            ?: rawInput?.str("file_path") ?: rawInput?.str("filePath") ?: locPath
        val artifactMeta = rawInput?.optJSONObject("ArtifactMetadata")
        val hasArtifactMeta = artifactMeta != null
        val lowerTitle = title.lowercase()
        val isPlanTool = lowerTitle == "exitplanmode" || lowerTitle.contains("plan_artifact") || isPlanArtifactPath(path) ||
            (hasArtifactMeta && path?.endsWith(".md", ignoreCase = true) == true)
        if (!isPlanTool) return null
        val text = rawInput?.str("Content")
            ?: rawInput?.str("CodeContent")
            ?: rawInput?.str("content")
            ?: rawInput?.str("plan")
            ?: diffs.firstOrNull()?.let { d ->
                d.diff.lineSequence().filter { it.startsWith("+") && !it.startsWith("+++") }.map { it.substring(1) }.joinToString("\n")
            }
        val cleanText = text?.takeIf { it.isNotBlank() } ?: return null
        val artType = inferPlanArtifactType(path)
        val reqFeedback = artifactMeta?.let { m ->
            if (m.has("RequestFeedback")) m.optBoolean("RequestFeedback", false)
            else if (m.has("requestFeedback")) m.optBoolean("requestFeedback", false)
            else artType == "implementation_plan"
        } ?: (artType == "implementation_plan")
        val summary = artifactMeta?.str("Summary") ?: artifactMeta?.str("summary")
        return ExtractedPlanArtifact(path, cleanText, reqFeedback, summary, artType)
    }

    private fun tryApplyAcpStepChecklist(key: ConversationKey, title: String, rawInput: JSONObject): Boolean {
        val norm = normalizeAcpMetaToolName(title)
        if (norm == "update_focus") {
            val focus = rawInput.str("focus") ?: rawInput.str("status")
            if (!focus.isNullOrBlank()) {
                repo.update(key) { it.copy(focusText = focus) }
            }
            return true
        }
        val stepArray = when {
            norm in setOf("update_steps", "update_plan", "todowrite", "todo_write", "set_plan") ->
                rawInput.optJSONArray("steps") ?: rawInput.optJSONArray("plan") ?: rawInput.optJSONArray("todos") ?: rawInput.optJSONArray("entries")
            else -> null
        }
        if (stepArray != null) {
            val steps = parsePlanSteps(stepArray)
            val explanation = rawInput.str("explanation") ?: rawInput.str("summary") ?: "${key.engine.label} 执行步骤"
            repo.update(key) { it.copy(plan = steps, planExplanation = if (steps.isEmpty()) null else explanation) }
            return true
        }
        if (norm == "task_boundary") {
            val taskName = rawInput.str("TaskName") ?: return false
            val taskStatus = rawInput.str("TaskStatus")
            val mode = rawInput.str("Mode")
            repo.update(key) { st ->
                st.copy(plan = st.plan.advancePlanFocus(taskName, taskStatus, mode),
                    planExplanation = taskStatus ?: mode ?: "${key.engine.label} 当前任务")
            }
            return true
        }
        return false
    }

    private fun extractAcpOutputText(rawOutput: Any?, contentBlocks: List<JSONObject>): String? =
        toolOutputText(rawOutput, JSONArray(contentBlocks))

    /** Antigravity / 外部 Agent 的 `/usage` 本地实时统计与官方云端限额窗口查询。 */
    suspend fun usageReport(key: ConversationKey): EngineUsageReport {
        val st = repo.state(key)
        val u = st?.tokenUsage
        val isAgy = key.engine.isAntigravityFamily
        val auth = if (isAgy) {
            runCatching { runtime.hubRequest("agents/authStatus", jsonOf("agentId" to key.engine.id), timeoutMs = 10_000) }.getOrNull()
        } else null
        val liveQuota = if (isAgy) {
            runCatching { runtime.hubRequest("agy/usage", jsonOf("force" to true), timeoutMs = 25_000).optJSONObject("quota") }.getOrNull()
        } else null
        val windows = parseAntigravityUsageWindows(liveQuota)
        val g1 = liveQuota?.optJSONObject("g1Credits")
        val promptCredits = g1?.takeIf { it.has("availablePromptCredits") && !it.isNull("availablePromptCredits") }
            ?.optDouble("availablePromptCredits", Double.NaN)?.takeIf { !it.isNaN() }
        val flowCredits = g1?.takeIf { it.has("availableFlowCredits") && !it.isNull("availableFlowCredits") }
            ?.optDouble("availableFlowCredits", Double.NaN)?.takeIf { !it.isNaN() }
        val flexCredits = g1?.takeIf { it.has("availableFlexCredits") && !it.isNull("availableFlexCredits") }
            ?.optDouble("availableFlexCredits", Double.NaN)?.takeIf { !it.isNaN() }
        val topUpStatus = g1?.cleanStr("topUpStatus")
        return EngineUsageReport(
            engine = key.engine,
            planLabel = liveQuota?.cleanStr("tier") ?: auth?.cleanStr("subscriptionType") ?: auth?.cleanStr("authMethod")?.takeIf { it != "none" },
            accountLabel = auth?.cleanStr("email"),
            rateLimitsAvailable = windows.isNotEmpty(),
            windows = windows,
            sessionTokens = u?.sessionTotalTokens ?: u?.totalTokens,
            note = when {
                isAgy && windows.isNotEmpty() ->
                    "以上为 Antigravity CLI 实时返回的各模型组 5 小时 / 7 天滚动限额窗口。"
                isAgy ->
                    "当前已展示本地实时上下文/Token 统计。未获取到云端配额（可能未登录官方账号或使用自定义服务商）。"
                else ->
                    "当前展示该外部 Agent 会话的本地累计 Token 统计。"
            },
            tuiHint = if (isAgy && windows.isEmpty()) {
                "点击下方按钮将以同一会话 ID 打开内置原生 agy TUI，输入 /usage 即可核对实时云端配额，退出后自动回到本会话。"
            } else null,
            g1PromptCredits = promptCredits,
            g1FlowCredits = flowCredits,
            g1FlexCredits = flexCredits,
            g1TopUpStatus = topUpStatus,
        )
    }

    /** Antigravity `/doctor` 环境与认证自检。 */
    suspend fun diagnosticsReport(key: ConversationKey): EngineDiagnosticsReport {
        if (!key.engine.isAntigravityFamily) {
            val st = statusesFlow.value[key.engine.id]
            return EngineDiagnosticsReport(
                engine = key.engine,
                ok = st?.installed == true,
                version = st?.version,
                summary = if (st?.installed == true) "${key.engine.label} 运行正常" else "${key.engine.label} 未安装或未就绪",
                metrics = listOfNotNull(
                    st?.version?.let { "版本" to it },
                    st?.binaryPath?.let { "路径" to it },
                ),
            )
        }
        val res = runtime.hubRequest("agy/doctor", jsonOf(), timeoutMs = 30_000)
        val auth = res.optJSONObject("auth")
        val loggedIn = auth?.optBoolean("loggedIn", false) == true
        val method = auth?.optString("authMethod", "none").orEmpty()
        val email = auth?.str("email")
        val raw = buildString {
            appendLine("=== Version ===")
            appendLine(res.optString("versionOutput"))
            appendLine("\n=== Agents ===")
            appendLine(res.optString("agentsOutput").ifBlank { "(none)" })
            appendLine("\n=== MCP ===")
            appendLine(res.optString("mcpOutput").ifBlank { "(none)" })
            appendLine("\n=== Plugins ===")
            appendLine(res.optString("pluginsOutput").ifBlank { "(none)" })
            val convs = res.optString("conversationsOutput").trim()
            if (convs.isNotEmpty()) {
                appendLine("\n=== Conversations ===")
                appendLine(convs)
            }
        }.trim()
        return EngineDiagnosticsReport(
            engine = key.engine,
            ok = res.optBoolean("ok", false),
            version = res.str("version"),
            summary = if (res.optBoolean("ok", false)) {
                "Antigravity CLI 正常" + if (loggedIn) "（已登录：$method）" else "（未登录或使用自定义网关）"
            } else "Antigravity CLI 体检异常",
            metrics = listOfNotNull(
                res.str("version")?.let { "CLI 版本" to it },
                "认证状态" to if (loggedIn) (email ?: method) else "未登录",
                res.str("binary")?.let { "可执行文件" to it },
            ),
            rawOutput = raw,
        )
    }

    /** Antigravity / 外部 Agent 会话分叉（保留上下文至可选消息节点）。 */
    suspend fun forkSession(key: ConversationKey, upToMessageId: String? = null, title: String? = null): ConversationKey {
        val params = jsonOf("agentId" to key.engine.id, "sessionId" to key.id)
        if (upToMessageId != null) {
            requireForkTarget(upToMessageId) { cursor ->
                val page = runtime.historyRequest(key, null, cursor)
                val messages = page.getJSONObject("session").arr("messages").objects()
                messages.firstOrNull { it.str("id") == upToMessageId } to page.str("nextCursor")
            }
            params.put("upToMessageId", upToMessageId)
        }
        if (!title.isNullOrBlank()) params.put("title", title)
        val res = runtime.hubRequest("sessions/fork", params)
        val session = res.getJSONObject("session")
        val newId = session.getString("id")
        val newKey = ConversationKey(key.engine, newId)
        updateSessionMetadata(newKey, session)
        val current = repo.state(key)
        repo.update(newKey) {
            ConversationState(
                summary = ConversationSummary(
                    key = newKey,
                    title = session.str("title") ?: "分支会话",
                    preview = session.optString("preview"),
                    cwd = session.str("cwd") ?: current?.summary?.cwd,
                    updatedAt = System.currentTimeMillis(),
                    parent = key,
                    parentKind = ConversationParentKind.FORK,
                ),
                loaded = false,
                providerId = current?.providerId,
                model = session.str("model") ?: current?.model,
                effort = session.str("effort") ?: current?.effort,
                permissionMode = session.str("mode") ?: current?.permissionMode ?: "default",
                bypassPermissions = session.optBoolean("bypassPermissions",
                    session.optJSONObject("launchOpts")?.optBoolean("bypassPermissions") == true || current?.bypassPermissions == true),
                additionalDirectories = session.arr("additionalDirectories").strings(),
            )
        }
        repo.persistOptions(newKey)
        return newKey
    }

    /** 为 Antigravity / ACP 会话动态附加工作区目录（`/add-dir`）。 */
    suspend fun addAdditionalDirectory(key: ConversationKey, dir: String) {
        val res = runtime.hubRequest("sessions/addDir", jsonOf("agentId" to key.engine.id, "sessionId" to key.id, "dir" to dir))
        val updated = res.arr("additionalDirectories").strings()
        repo.update(key) { it.copy(additionalDirectories = updated) }
        repo.notify("已附加工作区目录 $dir（下次发送自动生效）")
    }

    /** 同步原生 `agy` TUI 创建的持久化会话到 Solbraid 列表。 */
    suspend fun syncAgyNativeSessions(cwd: String? = null, agentId: String = "antigravity"): Int {
        val res = runtime.hubRequest("sessions/syncAcp", jsonOf("agentId" to agentId, "cwd" to cwd), timeoutMs = 30_000)
        return res.optInt("imported", 0)
    }

    /** 列举 Antigravity 当前会话关联的子代理会话（`conversation_parents` / 索引库）。 */
    suspend fun listAgySubagents(key: ConversationKey): List<Pair<String, String>> =
        listAgySubagentDescriptors(key).map { it.id to it.title }

    /** 列举 Antigravity 当前会话（含历史轮转远端会话）关联的子代理完整描述符。 */
    suspend fun listAgySubagentDescriptors(key: ConversationKey): List<SubagentDescriptor> {
        val remoteId = repo.state(key)?.remoteSessionId
        val res = runtime.hubRequest(
            "agy/subagents",
            jsonOf("agentId" to key.engine.id, "sessionId" to key.id, "remoteSessionId" to remoteId),
            timeoutMs = 15_000,
        )
        return res.arr("subagents").objects().mapNotNull { item ->
            val id = item.cleanStr("id") ?: return@mapNotNull null
            val role = item.cleanStr("role")
            val agentName = item.cleanStr("agentName")
            val title = item.cleanStr("title") ?: role ?: agentName ?: id.take(12)
            SubagentDescriptor(
                id = id,
                title = title,
                role = role,
                agentType = agentName,
                status = item.cleanStr("status"),
                preview = item.cleanStr("preview"),
                promptPreview = item.cleanStr("promptPreview") ?: item.cleanStr("preview"),
                remoteId = id,
                updatedAt = item.optLong("updatedAt", 0L),
            )
        }
    }

    /** 读取 Antigravity 单个子代理原生会话轨迹消息（支持传 conversationId，或凭 role/prompt 在当前与历史远端会话中解析）。 */
    suspend fun agySubagentMessages(
        key: ConversationKey,
        subagentId: String?,
        role: String? = null,
        prompt: String? = null,
        includeThoughts: Boolean = true,
    ): List<SubagentMessageEntry> {
        val remoteId = repo.state(key)?.remoteSessionId
        val params = jsonOf(
            "agentId" to key.engine.id,
            "sessionId" to key.id,
            "remoteSessionId" to remoteId,
            "includeThoughts" to includeThoughts,
            "limit" to 200,
        )
        subagentId?.trim()?.takeIf(String::isNotBlank)?.let { params.put("subagentId", it) }
        role?.trim()?.takeIf(String::isNotBlank)?.let { params.put("role", it) }
        prompt?.trim()?.takeIf(String::isNotBlank)?.let { params.put("prompt", it.take(1600)) }
        val res = runtime.hubRequest("agy/subagentMessages", params, timeoutMs = 20_000)
        return res.arr("messages").objects().mapNotNull { m ->
            val roleName = m.cleanStr("role") ?: "assistant"
            val body = m.optString("text").trim()
            if (body.isEmpty()) return@mapNotNull null
            val customName = m.cleanStr("name")
            val title = when (roleName) {
                "user" -> customName ?: "任务指令"
                "thought" -> customName ?: "推理过程"
                "tool" -> customName?.let { "工具 · $it" } ?: "工具输出"
                else -> customName ?: "子代理回复"
            }
            SubagentMessageEntry(role = roleName, title = title, body = body)
        }
    }

    /** 列举 OpenCode / OMP 等 ACP Agent 的原生子代理会话（含克隆 Agent 的隔离目录）。 */
    suspend fun listNativeSubagentDescriptors(key: ConversationKey): List<SubagentDescriptor> {
        val remoteId = repo.state(key)?.remoteSessionId
        val res = runtime.hubRequest(
            "subagents/list",
            jsonOf(
                "agentId" to key.engine.id,
                "sessionId" to key.id,
                "remoteSessionId" to remoteId,
                "limit" to 100,
            ),
            timeoutMs = 15_000,
        )
        return res.arr("subagents").objects().mapNotNull { item ->
            val id = item.cleanStr("id") ?: return@mapNotNull null
            val role = item.cleanStr("role")
            val agentName = item.cleanStr("agentType")
            val title = item.cleanStr("title") ?: role ?: id.take(12)
            SubagentDescriptor(
                id = id,
                title = title,
                role = role,
                agentType = agentName,
                status = item.cleanStr("status"),
                preview = item.cleanStr("preview"),
                promptPreview = item.cleanStr("promptPreview") ?: item.cleanStr("preview"),
                toolCallId = item.cleanStr("toolCallId"),
                remoteId = item.cleanStr("remoteId") ?: id,
                updatedAt = item.optLong("updatedAt", 0L),
            )
        }
    }

    /** 读取 OpenCode / OMP 原生子代理的完整轨迹；缺少 ID 时由 hub 按角色或首条指令回退匹配。 */
    suspend fun nativeSubagentMessages(
        key: ConversationKey,
        subagentId: String?,
        role: String?,
        prompt: String?,
        title: String?,
        includeThoughts: Boolean,
    ): List<SubagentMessageEntry> {
        val remoteId = repo.state(key)?.remoteSessionId
        val params = jsonOf(
            "agentId" to key.engine.id,
            "sessionId" to key.id,
            "remoteSessionId" to remoteId,
            "includeThoughts" to includeThoughts,
            "limit" to 240,
        )
        subagentId?.trim()?.takeIf(String::isNotBlank)?.let { params.put("subagentId", it) }
        role?.trim()?.takeIf(String::isNotBlank)?.let { params.put("role", it) }
        prompt?.trim()?.takeIf(String::isNotBlank)?.let { params.put("prompt", it.take(1600)) }
        title?.trim()?.takeIf(String::isNotBlank)?.let { params.put("title", it) }
        val res = runtime.hubRequest("subagents/messages", params, timeoutMs = 20_000)
        return res.arr("messages").objects().mapNotNull { m ->
            val roleName = m.cleanStr("role") ?: "assistant"
            if (!includeThoughts && roleName == "thought") return@mapNotNull null
            val body = m.optString("text").trim()
            if (body.isEmpty()) return@mapNotNull null
            val customName = m.cleanStr("name")
            val entryTitle = when (roleName) {
                "user" -> customName ?: "任务指令"
                "thought" -> customName ?: "推理过程"
                "tool" -> customName ?: "工具输出"
                else -> customName ?: "子代理回复"
            }
            SubagentMessageEntry(role = roleName, title = entryTitle, body = body)
        }
    }

    /** 对 Antigravity 原生 SQLite 会话库执行离线瘦身 / 撤销 / 清理备份。 */
    suspend fun compactAgyDb(
        agentId: String = "antigravity",
        dryRun: Boolean = false,
        deleteBackups: Boolean = false,
        undo: Boolean = false,
    ): String {
        val res = runtime.hubRequest(
            "agy/compactDb",
            jsonOf("agentId" to agentId, "dryRun" to dryRun, "deleteBackups" to deleteBackups, "undo" to undo),
            timeoutMs = 65_000,
        )
        return res.optString("output").ifBlank { "已完成会话库维护" }
    }

    /** 清理 Antigravity 旧会话（`agy conversations clean`）。 */
    suspend fun cleanAgyConversations(
        agentId: String = "antigravity",
        dryRun: Boolean = true,
        olderThan: String? = null,
        keepRecent: Int = 20,
    ): String {
        val res = runtime.hubRequest(
            "agy/conversationsClean",
            jsonOf("agentId" to agentId, "dryRun" to dryRun, "olderThan" to olderThan, "keepRecent" to keepRecent),
            timeoutMs = 65_000,
        )
        return res.optString("output").ifBlank { "清理检查完成" }
    }

    /** 获取官方 `agy changelog`。 */
    suspend fun fetchAgyChangelog(): String =
        runtime.hubRequest("agy/changelog", jsonOf(), timeoutMs = 25_000).optString("text")

    /** 通过 ACP `auth/logout` 登出 Antigravity 账号。 */
    suspend fun logoutAgyAccount() {
        runtime.hubRequest("agy/authLogout", jsonOf(), timeoutMs = 20_000)
        authStatesFlow.value = authStatesFlow.value - "antigravity"
        accountSwitchVersionFlow.value += 1L
    }

    /** 通过 ACP `authenticate(methodId)` 切换官方 4 类认证方式（oauth-personal / oauth-business / gemini-api-key / agent-platform）。 */
    suspend fun authenticateAgyMethod(methodId: String): JSONObject =
        runtime.hubRequest(
            "agy/authenticate",
            jsonOf("methodId" to methodId, "apiKey" to settings.antigravityApiKey()),
            timeoutMs = 35_000,
        )

    /** 读取 Antigravity 已保存的持久化权限授权及配置修订版本（`~/.gemini/config/config.json`）。 */
    suspend fun listAgyGrants(agentId: String = "antigravity"): AgyGrantsSnapshot {
        val res = runtime.hubRequest("agy/grantsList", jsonOf("agentId" to agentId), timeoutMs = 15_000)
        return AgyGrantsSnapshot(
            revision = res.cleanStr("revision") ?: "missing",
            rules = parseAgyGrantRules(res),
        )
    }

    /** 撤销单条或全部 Antigravity 持久化权限授权（携带 revision 与 fingerprint 防并发误删）。 */
    suspend fun revokeAgyGrant(
        agentId: String = "antigravity",
        bucket: String? = null,
        rule: String? = null,
        fingerprint: String? = null,
        index: Int? = null,
        expectedRevision: String? = null,
        clearAll: Boolean = false,
    ): AgyGrantsSnapshot {
        val payload = jsonOf("agentId" to agentId, "clearAll" to clearAll)
        if (!expectedRevision.isNullOrBlank()) payload.put("expectedRevision", expectedRevision)
        if (!bucket.isNullOrBlank() && !rule.isNullOrBlank()) {
            payload.put("bucket", bucket).put("rule", rule)
        } else if (!fingerprint.isNullOrBlank()) {
            payload.put("fingerprint", fingerprint)
        } else if (index != null) {
            payload.put("index", index)
        }
        val res = runtime.hubRequest("agy/grantsRevoke", payload, timeoutMs = 15_000)
        return AgyGrantsSnapshot(
            revision = res.cleanStr("revision") ?: "missing",
            rules = parseAgyGrantRules(res),
        )
    }
}

@androidx.compose.runtime.Immutable
data class AgyGrantsSnapshot(
    val revision: String = "missing",
    val rules: List<AgyGrantRule> = emptyList(),
)

@androidx.compose.runtime.Immutable
data class AgyGrantRule(
    val id: String,
    val label: String,
    val detail: String,
    val bucket: String? = null,
    val rule: String? = null,
    val fingerprint: String? = null,
    val grantV2Index: Int? = null,
)

internal fun parseAgyGrantRules(res: JSONObject): List<AgyGrantRule> = buildList {
    val perms = res.optJSONObject("permissions")
    if (perms != null) {
        perms.keys().forEach { bucket ->
            val arr = perms.optJSONArray(bucket) ?: return@forEach
            for (i in 0 until arr.length()) {
                val raw = arr.optString(i).trim()
                if (raw.isEmpty() || raw.equals("null", ignoreCase = true)) continue
                add(
                    AgyGrantRule(
                        id = "perm:$bucket:$i:$raw",
                        label = bucket,
                        detail = raw,
                        bucket = bucket,
                        rule = raw,
                    ),
                )
            }
        }
    }
    val grantsV2 = res.optJSONArray("grantsV2") ?: res.optJSONArray("grants_v2")
    val fingerprints = res.optJSONArray("grantFingerprints")
    if (grantsV2 != null) {
        for (i in 0 until grantsV2.length()) {
            val item = grantsV2.opt(i) ?: continue
            val fp = fingerprints?.optString(i)?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
            val (label, detail) = if (item is JSONObject) {
                val tool = item.cleanStr("tool") ?: item.cleanStr("kind") ?: item.cleanStr("action") ?: "授权规则"
                val pattern = item.cleanStr("pattern") ?: item.cleanStr("path") ?: item.cleanStr("command") ?: item.toString()
                tool to pattern
            } else {
                "授权规则" to item.toString()
            }
            if (detail.isBlank() || detail.equals("null", ignoreCase = true)) continue
            add(
                AgyGrantRule(
                    id = fp?.let { "v2:$it:$i" } ?: "v2:$i:$label:$detail",
                    label = label,
                    detail = detail,
                    fingerprint = fp,
                    grantV2Index = i,
                ),
            )
        }
    }
}

/** 单个外部 Agent 的通用协议适配器：将 `EngineAdapter` 全部方法路由到 `agent-hub.mjs`。 */
class UniversalAgentAdapter(private val hub: AgentHubController, override val kind: EngineKind) : EngineAdapter {
    private val pendingSubmits = mutableMapOf<ConversationKey, PendingSubmit>()
    private val repo get() = hub.repo
    private val runtime get() = repo.runtime
    private val settings get() = repo.settings

    override suspend fun list(): List<ConversationSummary> {
        if (!runtime.hubAvailable) return emptyList()
        val res = runtime.hubRequest("sessions/list", jsonOf("agentId" to kind.id))
        return res.arr("sessions").objects().map { s ->
            val id = s.optString("id")
            val delegatedHint = s.has("allowDelegation") && !s.optBoolean("allowDelegation", true)
            val parentId = s.str("parentSessionId")?.takeIf { it.isNotBlank() && it != id }
            val explicitParentKind = ConversationParentKind.fromWire(s.str("parentKind"))
            val resolvedParentKind = explicitParentKind ?: if (delegatedHint) ConversationParentKind.DELEGATION else null
            ConversationSummary(
                key = ConversationKey(kind, id),
                title = s.str("title") ?: "新会话",
                preview = s.optString("preview"),
                cwd = s.str("cwd") ?: DEFAULT_WORKSPACE,
                updatedAt = normalizeTime(s.optLong("updatedAt", System.currentTimeMillis())),
                running = s.optBoolean("running"),
                parent = parentId?.let { ConversationKey(kind, it) },
                parentKind = resolvedParentKind,
            )
        }
    }

    override suspend fun load(key: ConversationKey) {
        val before = repo.state(key)
        val res = runtime.historyRequest(key, null, null)
        val session = res.getJSONObject("session")
        val (items, restoredSteps) = mapHistory(key, session)
        val restoredPlanExpl = session.str("planExplanation")
        // 会话记录是服务商与模型的唯一来源，不用当前全局默认值冒充历史会话的配置。
        val providerId = session.str("providerId")
        val rawModel = session.str("model")
        val (model, splitEff) = if (kind.isAntigravityFamily && providerId == null) hub.splitAgyModelEffort(rawModel) else rawModel to null
        val mode = session.str("mode") ?: if (kind.isAntigravityFamily) settings.state.value.antigravityPermissionMode else "default"
        val effort = normalizeEffortValue(session.str("effort") ?: splitEff ?: hub.configOptionsOf(key).firstOrNull { it.id == "thought_level" }?.currentValue)
        hub.updateSessionMetadata(key, session)
        val resolvedEffort = normalizeEffortValue(effort ?: hub.configOptionsOf(key).firstOrNull { it.id == "thought_level" }?.currentValue)
        val telem = session.optJSONObject("telemetry")
        val restoredContextUsed = session.optLong("lastContextUsed", 0L).takeIf { it > 0L }
            ?: telem?.optLong("contextUsed", 0L)?.takeIf { it > 0L }
        val restoredContextWindow = session.optLong("lastContextWindow", 0L).takeIf { it > 0L }
            ?: telem?.optLong("contextWindow", 0L)?.takeIf { it > 0L }
        val capabilityWindow = contextWindowFor(providerId, model)
        val restoredUsage = if (restoredContextUsed != null && restoredContextUsed > 0L) {
            TokenUsage(
                totalTokens = restoredContextUsed,
                inputTokens = telem?.optLong("totalInputTokens", 0L)?.takeIf { it > 0L } ?: restoredContextUsed,
                cachedInputTokens = telem?.optLong("cachedInputTokens", 0L) ?: 0L,
                cacheWriteTokens = telem?.optLong("cacheWriteTokens", 0L) ?: 0L,
                outputTokens = telem?.optLong("totalOutputTokens", 0L) ?: 0L,
                contextWindow = restoredContextWindow,
                sessionTotalTokens = telem?.optLong("totalTokens", 0L)?.takeIf { it > 0L },
            )
        } else null
        repo.update(key, restoringHistory = true) { state ->
            state.copy(
                summary = state.summary.copy(
                    title = if (before?.summary?.title == state.summary.title) session.str("title") ?: state.summary.title else state.summary.title,
                    cwd = session.str("cwd") ?: state.summary.cwd,
                ),
                items = state.mergeHistoryItems(before, items),
                historyCursor = res.str("nextCursor"),
                plan = if (before?.plan !== state.plan) state.plan else if (session.has("plan") || restoredSteps.isNotEmpty()) restoredSteps else state.plan,
                planExplanation = if (before?.plan !== state.plan) state.planExplanation else if (session.has("plan")) restoredPlanExpl else restoredPlanExpl ?: state.planExplanation,
                loaded = true,
                running = if (before?.running != state.running) state.running else session.optBoolean("running"),
                providerId = providerId,
                model = model,
                effort = clampEffort(settings, providerId, model, if (providerId != null) normalizeEffortValue(session.str("effort")) else resolvedEffort),
                permissionMode = mode,
                bypassPermissions = session.optBoolean("bypassPermissions",
                    session.optJSONObject("launchOpts")?.optBoolean("bypassPermissions") == true || state.bypassPermissions),
                remoteSessionId = session.str("remoteSessionId"),
                additionalDirectories = session.arr("additionalDirectories").strings().ifEmpty { state.additionalDirectories },
                tokenUsage = if (before?.tokenUsage !== state.tokenUsage && state.tokenUsage != null) state.tokenUsage
                    else (restoredUsage ?: state.tokenUsage)?.let { usage ->
                        if (usage.contextWindow == null && capabilityWindow != null) usage.copy(contextWindow = capabilityWindow) else usage
                    } ?: capabilityWindow?.let { TokenUsage(totalTokens = 0, inputTokens = 0, contextWindow = it) },
            )
        }
    }

    override suspend fun loadEarlier(key: ConversationKey, cursor: String): ConversationHistoryPage {
        val response = runtime.historyRequest(key, null, cursor)
        val (items, _) = mapHistory(key, response.getJSONObject("session"))
        return ConversationHistoryPage(items, response.str("nextCursor"))
    }

    private suspend fun mapHistory(key: ConversationKey, session: JSONObject): Pair<List<TimelineItem>, List<PlanStep>> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            val builtItems = buildList {
                session.arr("messages").objects().forEach { m ->
                    val id = m.str("id") ?: newId()
                    val text = m.optString("text")
                    when (m.optString("role")) {
                        "user" -> {
                            if (!isSyntheticNetworkContinuationPrompt(text)) {
                                add(repo.restoreHistoryMessage(key, hubUserMessage(m)))
                            }
                        }
                        "thought" -> add(TimelineItem.Reasoning(
                            id = id,
                            text = text,
                            streaming = false,
                            startedAtMs = m.optLong("startedAtMs", 0L).takeIf { it > 0L },
                            completedAtMs = m.optLong("completedAtMs", 0L).takeIf { it > 0L },
                        ))
                        "tool" -> {
                            val toolName = m.optString("name", "工具调用")
                            if (isAcpMetaToolTitle(toolName)) return@forEach
                            val st = when (m.optString("status").lowercase()) {
                                "failed" -> ItemStatus.FAILED
                                "declined" -> ItemStatus.DECLINED
                                else -> ItemStatus.COMPLETED
                            }
                            val kindStr = m.optString("kind").lowercase()
                            val diffs = m.arr("diffs").objects().mapNotNull { d ->
                                val p = d.str("path") ?: return@mapNotNull null
                                val dk = d.optString("kind", "update")
                                val diffText = d.str("diff") ?: unifiedDiff(p, d.optString("oldText"), d.optString("newText"))
                                FileDiff(p, dk, diffText)
                            }.ifEmpty {
                                // Old Pi/OMP records predate diff forwarding: rebuild the card from the tool input.
                                if (st == ItemStatus.COMPLETED) acpFileDiffs(kindStr, toolInputObject(m.str("input")), emptyList()) else emptyList()
                            }
                            val cmd = m.str("command")
                            val historyInput = toolInputObject(m.str("input"))
                            val historyHasScript = historyInput?.str("code")?.isNotBlank() == true || historyInput?.str("script")?.isNotBlank() == true
                            when {
                                diffs.isNotEmpty() -> add(TimelineItem.FileEdit(id, diffs, st))
                                !cmd.isNullOrBlank() || (kindStr == "execute" && !historyHasScript) -> add(TimelineItem.CommandRun(
                                    id = id,
                                    command = cmd ?: toolName.ifBlank { "执行命令" },
                                    cwd = m.str("cwd"),
                                    output = m.optString("result"),
                                    exitCode = if (m.has("exitCode")) m.optInt("exitCode") else if (st == ItemStatus.COMPLETED) 0 else null,
                                    status = st,
                                    durationMs = m.optLong("durationMs", 0L).takeIf { it > 0L },
                                ))
                                else -> add(TimelineItem.ToolCall(
                                    id = id,
                                    name = toolName,
                                    input = m.optString("input"),
                                    result = m.str("result"),
                                    status = st,
                                    kind = kindStr.takeIf { it.isNotBlank() },
                                ))
                            }
                        }
                        "plan" -> {
                            if (text.isNotBlank()) {
                                val reqFb = m.optBoolean("requestFeedback", false)
                                val st = when (m.optString("status").lowercase()) {
                                    "running" -> ItemStatus.RUNNING
                                    "failed" -> ItemStatus.FAILED
                                    "declined" -> ItemStatus.DECLINED
                                    else -> if (reqFb) ItemStatus.RUNNING else ItemStatus.COMPLETED
                                }
                                add(TimelineItem.Plan(
                                    id = id,
                                    text = text,
                                    title = m.str("title") ?: extractPlanTitle(text, m.str("filePath")),
                                    streaming = false,
                                    filePath = m.str("filePath"),
                                    status = st,
                                    requestFeedback = reqFb,
                                    summary = m.str("summary"),
                                    artifactType = m.str("artifactType") ?: "plan",
                                ))
                            }
                        }
                        "receipt" -> {
                            val entries = m.arr("entries").objects().mapNotNull { e ->
                                val lbl = e.optString("label")
                                val v = e.optString("value")
                                if (lbl.isBlank() && v.isBlank()) null else lbl to v
                            }
                            val st = if (m.optString("status").equals("declined", true)) ItemStatus.DECLINED else ItemStatus.COMPLETED
                            add(TimelineItem.InteractionReceipt(
                                id = id,
                                kind = m.optString("kind", "question"),
                                title = m.optString("title", "交互记录"),
                                entries = entries,
                                status = st,
                            ))
                        }
                        "agent" -> addAll(normalizeSoftErrorAgentMessage(id, text))
                        "notice" -> {
                            val isErr = m.optBoolean("error")
                            add(TimelineItem.Notice(id, if (isErr) stripSoftErrorPrefix(text).ifBlank { text } else text, isErr))
                        }
                    }
                }
                val existingPlanPaths = filterIsInstance<TimelineItem.Plan>().mapNotNull { it.filePath }.toSet()
                session.arr("brainPlans").objects().forEach { bp ->
                    val p = bp.str("path")
                    val md = bp.optString("markdown")
                    if (md.isBlank() || (p != null && p in existingPlanPaths)) return@forEach
                    val reqFb = bp.optBoolean("requestFeedback", false)
                    add(TimelineItem.Plan(
                        id = bp.str("id") ?: p?.let { hub.sanitizeBrainPlanId(it) } ?: "brain-${newId()}",
                        text = md,
                        title = bp.str("title") ?: extractPlanTitle(md, p),
                        streaming = false,
                        filePath = p,
                        status = ItemStatus.COMPLETED,
                        requestFeedback = reqFb,
                        summary = bp.str("summary"),
                        artifactType = bp.str("artifactType") ?: "plan",
                    ))
                }
            }
            val steps = session.optJSONArray("plan")?.let(::parsePlanSteps)
                ?: builtItems.filterIsInstance<TimelineItem.Plan>().lastOrNull { it.artifactType == "task" }?.text?.let(::parsePlanChecklist)
                ?: emptyList()
            normalizeSoftErrorTimelineItems(deduplicateTurnReasoningAndReplies(builtItems, allTurns = true), allTurns = true) to steps
        }
    override suspend fun create(cwd: String, options: CreateOptions): ConversationKey {
        check(runtime.hubAvailable) { "Agent 服务未就绪" }
        val normCwd = cwd.trim().trimEnd('/').ifEmpty { "/" }
        val st = settings.state.value
        val resolvedProviderId = when (options.providerId) {
            null -> st.agentProviders[kind.id]
            "" -> null
            else -> options.providerId
        }
        val resolvedModel = options.model
            ?: st.agentModels[kind.id].takeIf { !options.inheritConfiguration && resolvedProviderId == st.agentProviders[kind.id] }
            ?: st.provider(resolvedProviderId)?.models?.firstOrNull()
        if (resolvedProviderId != null) {
            require(!resolvedModel.isNullOrBlank()) { "请填写服务商的模型 ID" }
            repo.syncProvidersNow()
        }
        repo.envSsh.syncBeforeLaunch()
        val isAgy = kind.isAntigravityFamily
        val directApiKey = if (resolvedProviderId == null && isAgy) settings.antigravityApiKey() else null
        val defaultMode = options.permissionMode ?: if (isAgy) st.antigravityPermissionMode else null
        val rawEffort = options.effort ?: if (!options.inheritConfiguration && isAgy) st.antigravityEffort else null
        val defaultEffort = rawEffort?.takeIf { effort ->
            val provider = st.provider(resolvedProviderId)
            if (provider == null) effort in REASONING_EFFORT_VALUES
            else effort in provider.reasoningEffortsFor(resolvedModel.orEmpty(), extraCustomEfforts = st.customReasoningEfforts)
        }
        require(options.effort == null || defaultEffort == options.effort) { "当前模型不支持所选推理强度" }
        val requestedBypass = options.bypassPermissions || (isAgy && defaultMode == "bypass")
        val res = runtime.hubRequest("sessions/create", jsonOf(
            "agentId" to kind.id,
            "cwd" to normCwd,
            "model" to resolvedModel,
            "mode" to defaultMode,
            "effort" to defaultEffort,
            "sandbox" to (isAgy && st.antigravitySandbox),
            "bypassPermissions" to requestedBypass,
            "agentName" to if (isAgy) st.antigravityAgent else null,
            "transport" to if (isAgy) st.antigravityTransport else "acp",
            "allowDelegation" to options.allowDelegation,
            "webSearchEnabled" to st.webSearchEnabled,
            "webSearchConfig" to settings.webSearchProxyConfig(),
            "provider" to hub.providerPayload(kind.id, resolvedProviderId, resolvedModel),
            "apiKey" to directApiKey,
        ))
        val session = res.getJSONObject("session")
        val id = session.getString("id")
        val key = ConversationKey(kind, id)
        hub.updateSessionMetadata(key, session)
        val initialEffort = clampEffort(settings, resolvedProviderId, resolvedModel, normalizeEffortValue(session.str("effort")) ?: normalizeEffortValue(hub.configOptionsOf(key).firstOrNull { it.id == "thought_level" }?.currentValue) ?: defaultEffort)
        val initialWindow = st.provider(resolvedProviderId)?.capabilityFor(resolvedModel.orEmpty())?.contextWindow
        repo.update(key) {
            ConversationState(
                summary = ConversationSummary(key, session.str("title") ?: "新会话", "", normCwd, System.currentTimeMillis(), parent = options.parent, parentKind = options.parentKind),
                loaded = true,
                providerId = resolvedProviderId,
                model = session.str("model") ?: resolvedModel,
                effort = initialEffort,
                permissionMode = session.str("mode") ?: defaultMode ?: "default",
                bypassPermissions = session.optBoolean("bypassPermissions", requestedBypass),
                remoteSessionId = session.str("remoteSessionId"),
                additionalDirectories = session.arr("additionalDirectories").strings(),
                tokenUsage = initialWindow?.let { TokenUsage(totalTokens = 0, inputTokens = 0, contextWindow = it) },
            )
        }
        return key
    }

    override suspend fun send(key: ConversationKey, text: String, attachments: List<ImageAttachment>) {
        startTurn(key, text, attachments)
    }

    override suspend fun sendPreInserted(
        key: ConversationKey,
        clientMessageId: String,
        text: String,
        attachments: List<ImageAttachment>,
    ) {
        startTurn(key, text, attachments, preInsertedClientId = clientMessageId)
    }

    override suspend fun steer(
        key: ConversationKey,
        expectedTurnId: String?,
        text: String,
        attachments: List<ImageAttachment>,
        clientId: String,
    ) {
        val current = repo.state(key)
        if (current?.running != true) {
            startTurn(key, text, attachments, preInsertedClientId = clientId)
            return
        }
        val alreadyInserted = current.items.any { it.id == clientId }
        val outgoing = if (alreadyInserted) null else repo.retainSentImages(key, clientId, text, attachments)
        if (outgoing != null) repo.upsertItem(key, outgoing)
        val imagesArr = JSONArray().apply {
            attachments.forEach { put(jsonOf("mimeType" to it.mimeType, "base64" to it.base64)) }
        }
        val directApiKey = if (current.providerId == null && kind.isAntigravityFamily) settings.antigravityApiKey() else null
        try {
            hub.expectUserEcho(key, clientId, text)
            val res = runtime.hubRequest("sessions/steer", jsonOf(
                "agentId" to kind.id,
                "sessionId" to key.id,
                "clientMessageId" to clientId,
                "text" to text,
                "images" to imagesArr,
                "provider" to hub.providerPayload(kind.id, current.providerId, current.model),
                "apiKey" to directApiKey,
            ), timeoutMs = 30_000)
            if (res.optBoolean("accepted", false)) {
                hub.turnTracker.markAccepted(key, clientId, res.str("turnId"))
            }
        } catch (e: Exception) {
            if (outgoing != null) {
                repo.update(key) { st -> st.copy(items = st.items.filterNot { it.id == clientId }) }
            }
            throw e
        }
    }

    override suspend fun runTask(key: ConversationKey, text: String): String {
        val waiter = CompletableDeferred<HubTurnOutcome>()
        check(hub.turnTracker.registerWaiter(key, waiter)) { "该会话已有任务正在等待完成" }
        try {
            val immediate = startTurn(key, text, emptyList())
            val outcome = immediate ?: waiter.await()
            check(outcome.stopReason == "end_turn") { "${kind.label} 任务未完成：${outcome.stopReason}" }
            if (isSoftAgentErrorMessage(outcome.text)) {
                throw EngineException(-32000, stripSoftErrorPrefix(outcome.text).ifBlank { "${kind.label} 执行失败" })
            }
            return outcome.text.ifBlank { latestTaskReply(repo.state(key)?.items.orEmpty()) }
        } finally {
            hub.turnTracker.unregisterWaiter(key, waiter)
        }
    }

    private suspend fun startTurn(
        key: ConversationKey,
        text: String,
        attachments: List<ImageAttachment>,
        preInsertedClientId: String? = null,
    ): HubTurnOutcome? {
        val current = repo.state(key)
        val alreadyInserted = preInsertedClientId != null && current?.items?.any { it.id == preInsertedClientId } == true
        if (!alreadyInserted) {
            check(current?.running != true) { "该会话正在执行，请先停止后重试" }
        }
        val previousSummary = current?.summary
        hub.clearTurnStream(key)
        hub.turnTracker.clearAccepted(key)
        val submission = PendingSubmit()
        check(pendingSubmits.putIfAbsent(key, submission) == null) { "会话正在提交" }
        val clientId = preInsertedClientId ?: ("user-" + newId())
        try {
            val isSynthetic = isSyntheticNetworkContinuationPrompt(text)
            if (!alreadyInserted && !isSynthetic) {
                val outgoing = repo.retainSentImages(key, clientId, text, attachments)
                repo.update(key) { st ->
                    val preview = text.lineSequence().firstOrNull { it.isNotBlank() }?.take(60) ?: st.summary.title
                    val existingIdx = st.items.indexOfLast { it.id == outgoing.id }
                    val nextItems = if (existingIdx >= 0) {
                        st.items.toMutableList().also { it[existingIdx] = outgoing }
                    } else st.items + outgoing
                    st.copy(
                        items = nextItems,
                        running = true,
                        paused = false,
                        pausedAtMs = null,
                        turnStartedAt = System.currentTimeMillis(),
                        focusText = if (st.remoteSessionId.isNullOrBlank()) "正在连接 ${kind.label}…" else null,
                        turnDiff = null,
                        summary = st.summary.copy(
                            title = if (!kind.isAntigravityFamily && st.summary.title in setOf("新会话", "未命名会话")) preview else st.summary.title,
                            updatedAt = System.currentTimeMillis(),
                        ),
                    )
                }
            } else if (current?.running != true || isSynthetic) {
                repo.update(key) { st ->
                    st.copy(
                        running = true,
                        paused = false,
                        pausedAtMs = null,
                        turnStartedAt = st.turnStartedAt ?: System.currentTimeMillis(),
                        focusText = if (st.remoteSessionId.isNullOrBlank()) "正在连接 ${kind.label}…" else if (isSynthetic) "正在恢复任务…" else st.focusText,
                        turnDiff = null,
                    )
                }
            }
            val imagesArr = JSONArray().apply {
                attachments.forEach { put(jsonOf("mimeType" to it.mimeType, "base64" to it.base64)) }
            }
            submission.checkPreparing()
            if (current?.providerId != null) repo.syncProvidersNow()
            submission.checkPreparing()
            repo.envSsh.syncBeforeLaunch()
            val directApiKey = if (current?.providerId == null && kind.isAntigravityFamily) settings.antigravityApiKey() else null
            val timeoutMs = resolvePromptHandshakeTimeoutMs(runtime.hubSupportsAsyncPrompt)
            submission.dispatch()
            hub.expectUserEcho(key, clientId, text)
            val res = runtime.hubRequest("sessions/prompt", jsonOf(
                "agentId" to kind.id,
                "sessionId" to key.id,
                "clientMessageId" to clientId,
                "text" to text,
                "images" to imagesArr,
                "provider" to hub.providerPayload(kind.id, current?.providerId, current?.model),
                "apiKey" to directApiKey,
                "async" to true,
            ), timeoutMs = timeoutMs)
            if (res.optBoolean("accepted", false)) {
                hub.turnTracker.markAccepted(key, clientId, res.str("turnId"))
                return null
            }
            if (res.has("remoteSessionId")) res.str("remoteSessionId")?.let { remoteSessionId ->
                repo.update(key) { it.copy(remoteSessionId = remoteSessionId) }
            }
            val turnId = res.str("turnId")
            val stopReason = res.optString("stopReason", "end_turn")
            val finalText = res.optString("text")
            if (stopReason != "cancelled" && isSoftAgentErrorMessage(finalText)) {
                val cleanErr = stripSoftErrorPrefix(finalText).ifBlank { "${kind.label} 执行失败" }
                repo.findItem(key, "")
                repo.update(key) { st ->
                    val cleaned = stripCurrentTurnSoftErrorAgentMessages(st.items, cleanErr)
                    if (cleaned === st.items) st else st.copy(items = cleaned)
                }
                hub.finishTurn(key, res.str("turnDiff"))
                hub.addTurnNotice(key, TimelineItem.Notice("hub-failure-${turnId ?: newId()}", cleanErr, error = true))
                throw TurnFailedAfterDeliveryException(cleanErr, EngineException(-32000, cleanErr))
            }
            if (shouldSynthesizeCompletedAgentMessage(repo.state(key)?.items.orEmpty(), finalText)) {
                normalizeSoftErrorAgentMessage("agent-" + newId(), finalText).forEach { synthesized ->
                    if (synthesized is TimelineItem.Notice) hub.addTurnNotice(key, synthesized)
                    else repo.upsertItem(key, synthesized)
                }
            }
            hub.finishTurn(key, res.str("turnDiff"))
            if (stopReason == "cancelled") {
                hub.addTurnNotice(key, TimelineItem.Notice("cancelled-" + (turnId ?: newId()), "已中断"))
            }
            return HubTurnOutcome(turnId, stopReason, finalText)
        } catch (cancel: CancellationException) {
            if (!hub.turnTracker.wasAccepted(key, clientId) && !hasTurnProgressedBeyond(repo.state(key)?.items.orEmpty(), clientId)) {
                rollbackUnacceptedTurn(key, clientId, previousSummary)
            }
            throw cancel
        } catch (deliveredFailure: TurnFailedAfterDeliveryException) {
            throw deliveredFailure
        } catch (e: Exception) {
            val alreadyAccepted = hub.turnTracker.wasAccepted(key, clientId) || hasTurnProgressedBeyond(repo.state(key)?.items.orEmpty(), clientId)
            val errMsg = e.message?.takeIf { it.isNotBlank() } ?: "${kind.label} 执行失败"
            when (classifyTurnSubmitFailure(alreadyAccepted, e)) {
                TurnSubmitFailureAction.HANDOFF_TO_EVENT_STREAM -> {
                    Log.w("GALIAIS", "${kind.label} 提示词已受理，请求超时后继续等待轮次事件", e)
                    return null
                }
                TurnSubmitFailureAction.FAIL_AFTER_DELIVERY -> {
                    hub.addTurnNotice(key, TimelineItem.Notice("error-" + newId(), errMsg, error = true))
                    if (repo.state(key)?.running == true) hub.finishTurn(key, null)
                    throw TurnFailedAfterDeliveryException(errMsg, e)
                }
                TurnSubmitFailureAction.ROLLBACK_AND_RESTORE_DRAFT -> {
                    rollbackUnacceptedTurn(key, clientId, previousSummary)
                    hub.addTurnNotice(key, TimelineItem.Notice("error-" + newId(), errMsg, error = true))
                    throw e
                }
            }
        } finally {
            pendingSubmits.remove(key, submission)
            submission.finish()
        }
    }

    private fun rollbackUnacceptedTurn(key: ConversationKey, clientMessageId: String, previousSummary: ConversationSummary?) {
        hub.clearTurnStream(key)
        hub.turnTracker.clearAccepted(key)
        repo.update(key) { state ->
            state.copy(
                items = state.items.filterNot { it.id == clientMessageId },
                summary = previousSummary ?: state.summary,
                running = false,
                turnStartedAt = null,
                focusText = null,
                turnDiff = null,
            )
        }
    }

    override fun cancelPreparation(key: ConversationKey) { pendingSubmits[key]?.requestCancel() }

    override suspend fun interrupt(key: ConversationKey) {
        if (pendingSubmits[key]?.cancelBeforeDispatch(waitForReceipt = runtime.hubSupportsAsyncPrompt) == true) return
        runtime.hubRequest("sessions/cancel", jsonOf("agentId" to kind.id, "sessionId" to key.id))
    }

    internal data class HubRevertResult(
        val mode: String,
        val remappedCursor: String?,
        val retainedCount: Int,
    )

    /** 截断持久化消息记录至指定用户消息之前，并复用热驱动会话在下次发送时桥接剩余上下文。 */
    internal suspend fun revertBeforeTurn(
        key: ConversationKey,
        userMessageId: String,
        userTurnIndex: Int,
        userTurnIndexFromTail: Int = -1,
        beforeText: String = "",
        currentCursor: String? = null,
    ): HubRevertResult {
        hub.clearTurnStream(key)
        val res = runtime.hubRequest(
            "sessions/revertBefore",
            jsonOf(
                "agentId" to kind.id,
                "sessionId" to key.id,
                "messageId" to userMessageId,
                "userTurnIndex" to userTurnIndex,
                "userTurnIndexFromTail" to userTurnIndexFromTail,
                "beforeText" to beforeText,
                "cursor" to currentCursor,
                "allowLocalFallback" to true,
            ),
        )
        return HubRevertResult(
            mode = res.optString("mode", "reverted"),
            remappedCursor = res.str("remappedCursor"),
            retainedCount = res.optInt("retainedCount", 0),
        )
    }

    override suspend fun rename(key: ConversationKey, title: String) {
        runtime.hubRequest("sessions/rename", jsonOf("agentId" to kind.id, "sessionId" to key.id, "title" to title))
        repo.update(key) { it.copy(summary = it.summary.copy(title = title)) }
    }

    override suspend fun delete(key: ConversationKey) {
        try {
            runtime.hubRequest("sessions/delete", jsonOf("agentId" to kind.id, "sessionId" to key.id))
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            // 兼容旧版守护进程或已移除插件残留会话：后端已不存在或未注册时允许本地彻底清理，不卡死删除动作
            val ignorable = "会话不存在" in msg || "未注册的 Agent" in msg || "已卸载" in msg || "ENOENT" in msg
            if (!ignorable) throw e
        }
        repo.remove(key)
    }

    override suspend fun compact(key: ConversationKey) {
        if (kind.isPiFamily) {
            val cur = repo.state(key)
            runtime.hubRequest("sessions/compact", jsonOf(
                "agentId" to kind.id,
                "sessionId" to key.id,
                "provider" to hub.providerPayload(kind.id, cur?.providerId, cur?.model),
            ), timeoutMs = 120_000)
            hub.addTurnNotice(key, TimelineItem.Notice("compact-" + newId(), "Pi 已完成上下文压缩"))
            return
        }
        send(key, "/compact")
    }

    override suspend fun fork(key: ConversationKey): ConversationKey = hub.forkSession(key)

    override suspend fun startReview(key: ConversationKey, instructions: String?) {
        val prompt = instructions?.takeIf { it.isNotBlank() } ?: "请审查当前工作区 git diff 的未提交改动并指出潜在问题。"
        send(key, prompt)
    }

    override suspend fun commands(key: ConversationKey): List<SlashCommand> = hub.commandsOf(key)

    override suspend fun models(key: ConversationKey?): List<ModelOption> {
        val pid = if (key != null) repo.state(key)?.providerId else settings.state.value.agentProviders[kind.id]
        if (pid != null) {
            val p = settings.state.value.provider(pid)?.takeIf { it.enabled } ?: return emptyList()
            return p.configuredModels()
        }
        val fromHub = hub.modelsOf(key)
        if (fromHub.isNotEmpty()) return fromHub
        if (kind.isAntigravityFamily) {
            val cached = hub.globalModelsOf("antigravity")
            if (cached.isNotEmpty()) return cached
            return runCatching { hub.fetchAgyCatalog() }.getOrDefault(emptyList())
        }
        return emptyList()
    }

    override suspend fun setProvider(key: ConversationKey, providerId: String?, model: String?): ConversationKey {
        check(repo.state(key)?.running != true) { "请先结束当前任务再切换服务商" }
        val targetProvider = providerId?.let {
            val p = settings.state.value.provider(it) ?: error("所选自定义服务商不存在")
            require(p.enabled) { "服务商「${p.name}」已停用，请先启用" }
            p
        }
        if (targetProvider != null) repo.syncProvidersNow()
        val resolvedModel = model?.takeIf { it.isNotBlank() } ?: targetProvider?.models?.firstOrNull()
        require(targetProvider == null || resolvedModel != null) { "请填写目标服务商的模型 ID" }
        val result = runtime.hubRequest("sessions/setProvider", jsonOf("agentId" to kind.id, "sessionId" to key.id,
            "providerId" to (providerId ?: JSONObject.NULL), "model" to (resolvedModel ?: JSONObject.NULL)))
        hub.clearSessionModelCache(key)
        val nextWin = contextWindowFor(providerId, resolvedModel) ?: inferModelContextWindow(resolvedModel)
        repo.update(key) { st ->
            st.copy(
                providerId = providerId,
                model = resolvedModel,
                effort = result.str("effort"),
                tokenUsage = st.tokenUsage?.let { u -> if (nextWin != null) u.copy(contextWindow = nextWin) else u },
            )
        }
        return key
    }

    private fun contextWindowFor(providerId: String?, model: String?): Long? =
        settings.state.value.provider(providerId)?.capabilityFor(model.orEmpty())?.contextWindow

    override suspend fun setModel(key: ConversationKey, model: String?) {
        val result = runtime.hubRequest("sessions/setModel", jsonOf("agentId" to kind.id, "sessionId" to key.id, "model" to model))
        val effectiveModel = if (result.has("model")) result.str("model") else model
        val nextWin = contextWindowFor(repo.state(key)?.providerId, effectiveModel) ?: inferModelContextWindow(effectiveModel)
        repo.update(key) { st ->
            st.copy(
                model = effectiveModel,
                effort = if (result.has("effort")) result.str("effort") else st.effort,
                tokenUsage = st.tokenUsage?.let { u -> if (nextWin != null) u.copy(contextWindow = nextWin) else u },
            )
        }
    }

    override suspend fun setEffort(key: ConversationKey, effort: String?) {
        val custom = settings.state.value.provider(repo.state(key)?.providerId)
        if (custom != null) {
            val model = repo.state(key)?.model ?: custom.models.firstOrNull().orEmpty()
            val allowed = custom.reasoningEffortsFor(model, extraCustomEfforts = settings.state.value.customReasoningEfforts)
            require(effort == null || effort in allowed) { "此服务商模型未启用所选推理档位，请在 Agent 管理中配置模型能力" }
            val previous = repo.state(key)?.effort
            repo.update(key) { it.copy(effort = effort) }
            try {
                val result = runtime.hubRequest("sessions/setConfigOption", jsonOf("agentId" to kind.id, "sessionId" to key.id,
                    "configId" to "thought_level", "value" to effort))
                hub.updateConfigOptions(key, result.optJSONArray("configOptions"))
            } catch (e: Exception) {
                repo.update(key) { it.copy(effort = previous) }
                throw e
            }
            return
        }
        val target = hub.configOptionsOf(key).firstOrNull { opt ->
            val probe = "${opt.category} ${opt.id} ${opt.name}".lowercase()
            "thought" in probe || "thinking" in probe || "effort" in probe || "reasoning" in probe
        }
        val configId = target?.id ?: if (kind.isAntigravityFamily || kind.isPiFamily) "thought_level" else error("当前会话未暴露思考/推理强度配置项")
        val value = effort ?: target?.options?.firstOrNull()?.value ?: "high"
        val previous = repo.state(key)?.effort
        repo.update(key) { it.copy(effort = value) }
        try {
            setConfigOption(key, configId, value)
        } catch (e: Exception) {
            repo.update(key) { it.copy(effort = previous) }
            throw e
        }
    }

    suspend fun setConfigOption(key: ConversationKey, configId: String, value: String) {
        val res = runtime.hubRequest("sessions/setConfigOption", jsonOf(
            "agentId" to kind.id,
            "sessionId" to key.id,
            "configId" to configId,
            "value" to value,
        ))
        hub.updateConfigOptions(key, res.optJSONArray("configOptions"))
        if (configId == "thought_level") repo.update(key) { it.copy(effort = value) }
        else if (configId == "model") repo.update(key) { it.copy(model = value) }
        else if (configId == "mode") repo.update(key) { it.copy(permissionMode = value) }
    }

    suspend fun setMode(key: ConversationKey, mode: String) {
        runtime.hubRequest("sessions/setMode", jsonOf("agentId" to kind.id, "sessionId" to key.id, "mode" to mode))
        repo.update(key) { it.copy(permissionMode = mode) }
    }

    override suspend fun setBypassPermissions(key: ConversationKey, enabled: Boolean) {
        runtime.hubRequest("sessions/setBypass", jsonOf("agentId" to kind.id, "sessionId" to key.id, "enabled" to enabled))
        repo.update(key) { it.copy(bypassPermissions = enabled) }
    }

    override fun onEvent(event: EngineEvent) { /* 外部 Agent 事件由 AgentHubController 经 runtime.hubEvents 统一分发 */ }

    override fun resolve(request: PendingRequest, decision: Decision) {
        when (request) {
            is PendingRequest.UserInput -> {
                when (decision) {
                    is Decision.Answers -> {
                        val answersObj = JSONObject()
                        decision.values.forEach { (qId, vals) ->
                            answersObj.put(qId, if (vals.size == 1) vals.first() else JSONArray(vals))
                        }
                        runtime.hubRespond(request.requestId, jsonOf("cancelled" to false, "answers" to answersObj))
                    }
                    is Decision.SkipQuestions -> {
                        val answersObj = JSONObject()
                        decision.values.forEach { (qId, vals) ->
                            answersObj.put(qId, if (vals.size == 1) vals.first() else JSONArray(vals))
                        }
                        runtime.hubRespond(request.requestId, jsonOf("cancelled" to decision.values.isEmpty(), "answers" to answersObj))
                    }
                    else -> {
                        runtime.hubRespond(request.requestId, jsonOf("cancelled" to true, "answers" to JSONObject()))
                    }
                }
                return
            }
            is PendingRequest.Elicitation -> {
                val res = when (decision) {
                    is Decision.FormSubmit -> jsonOf("action" to "accept", "content" to decision.content)
                    is Decision.Allow, is Decision.AllowStrictAutoReview, is Decision.AllowForSession, is Decision.AllowWithRule -> jsonOf("action" to "accept", "content" to JSONObject())
                    is Decision.Deny -> jsonOf("action" to if (decision.interrupt) "cancel" else "decline")
                    else -> jsonOf("action" to "decline")
                }
                runtime.hubRespond(request.requestId, res)
                return
            }
            else -> Unit
        }
        val options = (request as? PendingRequest.ToolApproval)?.permissionOptions.orEmpty()
        val selected = when (decision) {
            Decision.Allow, Decision.AllowStrictAutoReview -> options.firstOrNull { it.kind == "allow_once" }
                ?: error("该 Agent 未提供单次授权选项，请在应用内选择")
            Decision.AllowForSession, is Decision.AllowWithRule ->
                options.firstOrNull { it.kind == "allow_always" } ?: options.firstOrNull { it.kind == "allow_once" }
                    ?: error("该 Agent 未提供持久授权选项")
            is Decision.Answers -> options.firstOrNull { it.id == decision.values["optionId"]?.singleOrNull() }
                ?: error("审批选项已失效，请重新打开请求")
            is Decision.Deny -> {
                if (decision.interrupt) {
                    null
                } else {
                    val preferAlways = decision.reason.equals("always", ignoreCase = true)
                    if (preferAlways) {
                        options.firstOrNull { it.kind == "reject_always" } ?: options.firstOrNull { it.kind == "reject_once" }
                    } else {
                        options.firstOrNull { it.kind == "reject_once" } ?: options.firstOrNull { it.kind == "reject_always" }
                    }
                }
            }
            is Decision.SkipQuestions, is Decision.FormSubmit, is Decision.AllowDelegation -> null
        }
        val outcome = jsonOf("outcome" to if (selected == null) jsonOf("outcome" to "cancelled")
            else jsonOf("outcome" to "selected", "optionId" to selected.id))
        runtime.hubRespond(request.requestId, outcome)
    }

    override fun reset() { pendingSubmits.values.forEach { it.requestCancel() } }
}

internal fun reconcileOfficialConversationModelAfterAccountSwitch(
    state: ConversationState,
    newModels: List<ModelOption>,
    explicitDefaultModel: String? = null,
    explicitDefaultEffort: String? = null,
    forceAdoptDefault: Boolean = true,
): ConversationState? {
    if (state.providerId != null || state.running) return null
    val defaultOption = explicitDefaultModel?.let { id -> newModels.firstOrNull { it.id == id } }
        ?: newModels.firstOrNull { it.isDefault }
        ?: newModels.firstOrNull()
    val targetModel = explicitDefaultModel?.takeIf { it.isNotBlank() }
        ?: defaultOption?.id?.takeIf { it.isNotBlank() }
        ?: return null
    if (!forceAdoptDefault && state.model != null && newModels.any { it.id == state.model }) return null
    val supportedEfforts = defaultOption?.reasoningEfforts().orEmpty()
    val targetEffort = explicitDefaultEffort?.takeIf { it.isNotBlank() }
        ?: defaultOption?.defaultEffort?.takeIf { it.isNotBlank() }
        ?: state.effort?.takeIf { supportedEfforts.isEmpty() || it in supportedEfforts }
    val targetServiceTier = state.serviceTier?.takeIf { tier ->
        defaultOption == null || defaultOption.serviceTiers.any { it.id == tier }
    }
    val nextWindow = inferModelContextWindow(targetModel)
    val nextTokenUsage = state.tokenUsage?.let { usage ->
        if (nextWindow != null) usage.copy(contextWindow = nextWindow) else usage
    }
    if (state.model == targetModel && state.effort == targetEffort && state.serviceTier == targetServiceTier && state.tokenUsage == nextTokenUsage) {
        return null
    }
    return state.copy(
        model = targetModel,
        effort = targetEffort,
        serviceTier = targetServiceTier,
        tokenUsage = nextTokenUsage,
    )
}

internal fun parseAntigravityUsageWindows(quota: JSONObject?): List<RateLimitSummary> {
    if (quota == null) return emptyList()
    val arr = quota.optJSONArray("windows") ?: return emptyList()
    val out = mutableListOf<RateLimitSummary>()
    for (w in arr.objects()) {
        val label = w.cleanStr("label") ?: w.cleanStr("id") ?: continue
        val usedPrecise = if (w.has("usedPercentPrecise") && !w.isNull("usedPercentPrecise")) {
            w.optDouble("usedPercentPrecise", Double.NaN).takeIf { !it.isNaN() }?.coerceIn(0.0, 100.0)
        } else null
        val usedPct = w.optInt("usedPercent", -1).takeIf { it >= 0 }
            ?: usedPrecise?.let { kotlin.math.round(it).toInt() }
            ?: continue
        val resetRaw = w.cleanStr("resetTime")
            ?.takeIf { !it.startsWith("1970-01-01") }
            ?.replace('T', ' ')?.substringBefore('.')?.removeSuffix("Z")?.take(16)
        out += RateLimitSummary(
            label = label,
            usedPercent = usedPct.coerceIn(0, 100),
            resetsAt = resetRaw,
            usedPercentPrecise = usedPrecise,
        )
    }
    return out
}
