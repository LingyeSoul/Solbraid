package com.galiais.agent.engine

import kotlinx.coroutines.flow.receiveAsFlow

import androidx.compose.runtime.Immutable

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import com.galiais.agent.CliRpcException
import com.galiais.agent.EnvironmentStatus
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.KeepAliveDiagnostics
import com.galiais.agent.LinuxRuntime
import com.galiais.agent.RootAccessResult
import com.galiais.agent.RootAccessStatus
import com.galiais.agent.RuntimeKeepAliveManager
import com.galiais.agent.VmRuntimeService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/** 开放 Agent 标识：内置 Codex/Claude 为常量，第三方 ACP / CLI Bridge Agent 动态扩展。 */
@androidx.compose.runtime.Immutable
data class EngineKind(val id: String, val label: String) {
    val baseEngineId: String get() = AgentCatalog.baseEngineOf(id)
    val isCodexFamily: Boolean get() = baseEngineId == "codex"
    val isClaudeFamily: Boolean get() = baseEngineId == "claude"
    val isAntigravityFamily: Boolean get() = baseEngineId == "antigravity"
    val isPiFamily: Boolean get() = baseEngineId == "pi"
    val isOmpFamily: Boolean get() = baseEngineId == "omp"
    val isOpenCodeFamily: Boolean get() = baseEngineId == "opencode2"

    override fun equals(other: Any?): Boolean = other is EngineKind && other.id == id
    override fun hashCode(): Int = id.hashCode()

    companion object {
        val CODEX = EngineKind("codex", "Codex")
        val CLAUDE = EngineKind("claude", "Claude Code")
        val PI = EngineKind("pi", "Pi")
        val HUB = EngineKind("agent-hub", "Agent Hub")
        val entries: List<EngineKind> get() = AgentCatalog.allEngineKinds()
        fun of(id: String): EngineKind = AgentCatalog.engineKindOf(id)
    }
}

/** 运行环境快照；含运行模式、配置阶段与确定性进度（0f..1f）。 */
@Immutable
data class RuntimeSnapshot(
    val state: String,
    val message: String,
    val engineInfo: JSONObject? = null,
    val bound: Boolean = false,
    val reattached: Boolean = false,
    val mode: String = RUNTIME_MODE_ROOT,
    val progress: Float? = null,
    val stepIndex: Int = 0,
    val stepTotal: Int = 0,
    val stepLabel: String = "",
    val firstTimeSetup: Boolean = false,
) {
    val ready get() = state == "ready"
    val standby get() = state == "standby"
    val busy get() = state in setOf("preparing", "downloading", "starting-vm", "starting-engine", "backing-up", "stopping", "maintenance")
    val maintenance get() = state in setOf("maintenance", "backing-up")
    val idle get() = state == "stopped" || state == "standby" || state == "error"
}

/** 引擎发来的通知（无 id）或服务端请求（有 id，需要 respond/reject）。 */
@Immutable
data class EngineEvent(val engine: EngineKind, val data: JSONObject) {
    val method: String get() = data.optString("method")
    val params: JSONObject get() = data.optJSONObject("params") ?: JSONObject()
    val isRequest: Boolean get() = data.has("id") && data.has("method")
}

internal fun historyMethod(engine: EngineKind) = if (engine.isClaudeFamily) "session/history" else "sessions/load"

internal fun awaitingSubmitReceipt(method: String, cause: Throwable): Boolean =
    method in setOf("turn/start", "turn/steer") && cause !is CliRpcException &&
        cause !is IllegalArgumentException && cause.message?.startsWith("请求未发送") != true

class EngineException(val code: Int, message: String) : Exception(message)

/**
 * 应用级的运行服务客户端：绑定 VmRuntimeService、管理双模式（Root 优先 / 免 Root PRoot）、
 * 首次进入 Root 探测、环境巡检与维护操作。
 */
class RuntimeClient(val app: Application) {
    private val snapshotFlow = MutableStateFlow(RuntimeSnapshot("connecting", "正在连接本地运行服务"))
    val snapshot: StateFlow<RuntimeSnapshot> = snapshotFlow.asStateFlow()
    /**
     * 有界单消费者溢出缓冲：彻底取代“每溢出一条事件 launch 一个新协程”的无界协程积累模式；
     * 既保持严格 FIFO 有序且零主线程阻塞，又在慢消费者场景下通过硬上限保证内存严格有界。
     */
    private class BoundedOverflowBridge<T : Any>(
        private val name: String,
        private val target: Channel<T>,
        private val maxOverflow: Int,
        scope: CoroutineScope,
    ) {
        private val lock = Any()
        private val queue = ArrayDeque<T>()
        private val pendingCount = AtomicInteger(0)
        private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
        private val droppedCount = AtomicInteger(0)

        init {
            scope.launch {
                for (ignored in wakeSignal) {
                    while (true) {
                        val next = synchronized(lock) { queue.firstOrNull() } ?: break
                        target.send(next)
                        synchronized(lock) {
                            if (queue.isNotEmpty() && queue.first() === next) {
                                queue.removeFirst()
                                pendingCount.decrementAndGet()
                            }
                        }
                    }
                }
            }
        }

        fun offer(item: T) {
            if (pendingCount.get() == 0 && target.trySend(item).isSuccess) return
            var droppedNow = false
            synchronized(lock) {
                if (queue.isEmpty() && target.trySend(item).isSuccess) return
                if (queue.size >= maxOverflow) {
                    // 保留队头（可能正处于 drainer send 中），丢弃次旧项维持严格内存上界
                    if (queue.size > 1) {
                        queue.removeAt(1)
                        pendingCount.decrementAndGet()
                        droppedNow = true
                    } else {
                        droppedNow = true
                        return
                    }
                }
                queue.addLast(item)
                pendingCount.incrementAndGet()
            }
            if (droppedNow) {
                val total = droppedCount.incrementAndGet()
                if (total == 1 || total % 64 == 0) {
                    Log.w("GALIAIS", "$name 溢出缓冲达到上限($maxOverflow)，已丢弃过载旧事件(累计 $total)")
                }
            }
            wakeSignal.trySend(Unit)
        }
    }

    private val eventFlow = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 4096, onBufferOverflow = BufferOverflow.SUSPEND)
    val events: SharedFlow<EngineEvent> = eventFlow.asSharedFlow()
    private val engineEventQueue = Channel<EngineEvent>(4096)
    private val hubEventFlow = MutableSharedFlow<JSONObject>(extraBufferCapacity = 4096, onBufferOverflow = BufferOverflow.SUSPEND)
    val hubEvents: SharedFlow<JSONObject> = hubEventFlow.asSharedFlow()
    private val hubEventQueue = Channel<JSONObject>(4096)
    /** 高吞吐流式数据通道（pty/output），采用有界通道防止长时间背压引发 OOM，同时与审批/控制事件严格隔离。 */
    private val hubStreamChannel = Channel<JSONObject>(2048)
    private val pendingPtyFrames = AtomicInteger(0)
    private val hubStreamFlow = MutableSharedFlow<JSONObject>(extraBufferCapacity = 2048, onBufferOverflow = BufferOverflow.SUSPEND)
    val hubStreamEvents: SharedFlow<JSONObject> = hubStreamFlow.asSharedFlow()
    private val environmentFlow = MutableStateFlow(EnvironmentStatus())
    val environment: StateFlow<EnvironmentStatus> = environmentFlow.asStateFlow()
    private val rootAvailableFlow = MutableStateFlow<Boolean?>(null)
    /** 设备 Root 可用性探测结果：null 表示探测中。 */
    val rootAvailable: StateFlow<Boolean?> = rootAvailableFlow.asStateFlow()
    private val rootAccessFlow = MutableStateFlow<RootAccessResult?>(null)
    val rootAccess: StateFlow<RootAccessResult?> = rootAccessFlow.asStateFlow()
    private val requestingRootFlow = MutableStateFlow(false)
    val requestingRoot: StateFlow<Boolean> = requestingRootFlow.asStateFlow()
    private val keepAliveFlow = MutableStateFlow(KeepAliveDiagnostics())
    val keepAlive: StateFlow<KeepAliveDiagnostics> = keepAliveFlow.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Service notifications arrive on the main thread. Abort an overloaded connection without blocking it.
    private val tcpFrames = Channel<JSONObject>(256)
    @Volatile internal var onTcpOverflow: ((String) -> Unit)? = null
    internal val tcpEvents = tcpFrames.receiveAsFlow()
    private val hubEventOverflow = BoundedOverflowBridge("Agent Hub事件通道", hubEventQueue, maxOverflow = 2048, scope = scope)
    private val engineEventOverflow = BoundedOverflowBridge("引擎事件通道", engineEventQueue, maxOverflow = 2048, scope = scope)
    @Volatile private var lastAppForeground: Boolean = true
    private var inspectJob: Job? = null
    private var keepAliveInspectJob: Job? = null
    private var probeJob: Job? = null
    private val rootCheckMutex = Mutex()
    private val hubControlConsumerClaimed = java.util.concurrent.atomic.AtomicBoolean(false)
    /** 保证同一 RuntimeClient 上仅有一个主控制器消费反向 RPC（agent/delegate、审批、手机操控等），防止重复执行。 */
    internal fun claimPrimaryHubControlConsumer(): Boolean = hubControlConsumerClaimed.compareAndSet(false, true)
    @Volatile private var service: VmRuntimeService? = null
    private var observer: AutoCloseable? = null
    @Volatile private var autoStartRequested = false
    @Volatile private var autoStartHandled = false

    private val settingsState get() = (app as GaliaisApplication).settings.state.value

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val runtime = (binder as VmRuntimeService.LocalBinder).runtime
            service = runtime
            observer?.close()
            observer = runtime.observe(::receive)
            runtime.setAppForeground(lastAppForeground)
            maybeAutoStart()
        }
        override fun onServiceDisconnected(name: ComponentName) {
            observer?.close(); observer = null; service = null
            snapshotFlow.value = RuntimeSnapshot("error", "运行服务已断开，任务未自动重试。请重新连接后核对任务状态。")
        }
    }

    init {
        scope.launch {
            snapshot.map { it.state }.distinctUntilChanged().collect { state ->
                if (state in setOf("stopped", "ready", "error")) refreshEnvironment()
            }
        }
        scope.launch {
            for (packet in hubStreamChannel) {
                if (packet.optString("method") == "pty/output") {
                    pendingPtyFrames.decrementAndGet()
                }
                hubStreamFlow.emit(packet)
            }
        }
        scope.launch {
            for (packet in hubEventQueue) {
                hubEventFlow.emit(packet)
            }
        }
        scope.launch {
            for (event in engineEventQueue) {
                eventFlow.emit(event)
            }
        }
    }

    fun bind() {
        if (!app.bindService(Intent(app, VmRuntimeService::class.java), connection, Context.BIND_AUTO_CREATE))
            snapshotFlow.value = RuntimeSnapshot("error", "无法连接本地运行服务")
    }

    private fun receive(packet: VmRuntimeService.RuntimePacket) {
        when (packet) {
            is VmRuntimeService.RuntimePacket.State -> {
                snapshotFlow.value = RuntimeSnapshot(
                    state = packet.state,
                    message = packet.message,
                    engineInfo = packet.engineInfo,
                    bound = true,
                    reattached = packet.reattached,
                    mode = packet.mode.ifBlank { settingsState.effectiveRuntimeMode },
                    progress = packet.progress,
                    stepIndex = packet.stepIndex,
                    stepTotal = packet.stepTotal,
                    stepLabel = packet.stepLabel,
                    firstTimeSetup = packet.firstTimeSetup,
                )
            }
            is VmRuntimeService.RuntimePacket.Engine -> {
                val engId = packet.engineName
                val data = packet.data
                if (engId == "agent-hub" && data.optString("method") !in setOf("galiais/daemonRestarting", "galiais/daemonRecovered")) {
                    val method = data.optString("method")
                    if (method == "tcp/data" || method == "tcp/closed") {
                        if (tcpFrames.trySend(data).isFailure) {
                            data.optJSONObject("params")?.optString("connId")?.let { onTcpOverflow?.invoke(it) }
                        }
                        return
                    }
                    if (method == "pty/output") {
                        if (pendingPtyFrames.get() >= 1024) {
                            Log.w("GALIAIS", "终端输出突发过快，已丢弃一帧过载 PTY 数据以保护主通道")
                            return
                        }
                        pendingPtyFrames.incrementAndGet()
                        if (!hubStreamChannel.trySend(data).isSuccess) {
                            pendingPtyFrames.decrementAndGet()
                            Log.w("GALIAIS", "流通道已满，已丢弃过载 PTY 帧防止 OOM")
                        }
                        return
                    }
                    hubEventOverflow.offer(data)
                } else {
                    engineEventOverflow.offer(EngineEvent(EngineKind.of(engId), data))
                }
            }
        }
    }

    /** 异步探测设备 Root 权限（8 秒超时，失败不会抛出异常）。 */
    fun probeRoot(force: Boolean = false) {
        if (!force && rootAvailableFlow.value != null) return
        if (probeJob?.isActive == true || requestingRootFlow.value) return
        probeJob = scope.launch {
            rootCheckMutex.withLock {
                rootAvailableFlow.value = null
                rootAccessFlow.value = null
                checkRoot(8)
            }
        }
    }

    private suspend fun checkRoot(timeoutSeconds: Long): Boolean {
        val result = try { runInterruptible { LinuxRuntime.checkRootAccess(timeoutSeconds) } }
        catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) {
            Log.w("GALIAIS", "检查 Root 运行能力失败", error)
            RootAccessResult(RootAccessStatus.UNCONFIRMED)
        }
        rootAccessFlow.value = result
        rootAvailableFlow.value = result.available
        return result.available
    }

    /** 主动申请授权并核对运行能力；取消尚未结束的探测，避免重叠的授权请求。 */
    suspend fun requestRoot(): Boolean = withContext(Dispatchers.IO) {
        probeJob?.cancelAndJoin()
        rootCheckMutex.withLock {
            requestingRootFlow.value = true
            rootAvailableFlow.value = null
            rootAccessFlow.value = null
            try { checkRoot(25) }
            finally { requestingRootFlow.value = false }
        }
    }

    /**
     * 由前台界面调用：用户选定运行模式后，已完整安装时按设置自动启动；
     * 若后台仍有常驻虚拟机则直接重新挂接。尚未选择模式或尚未安装时绝不自动下载。
     */
    fun requestAutoStart() {
        autoStartRequested = true
        autoStartHandled = false
        maybeAutoStart()
    }

    private fun maybeAutoStart() {
        val runtime = service ?: return
        if (!autoStartRequested || autoStartHandled) return
        val chosenMode = settingsState.runtimeMode ?: return
        autoStartHandled = true
        scope.launch {
            val linux = LinuxRuntime(app, chosenMode)
            val installed = linux.ready && linux.vmProvisioned
            val detachedVm = installed && linux.hasAnyMuxArtifacts()
            val autoStart = settingsState.autoStartRuntime
            if (installed && (autoStart || detachedVm) && runtime.state in setOf("stopped", "standby")) {
                withContext(Dispatchers.Main) {
                    try { start(restartUpdatedRuntime = true) } catch (error: Exception) { Log.w("GALIAIS", "自动启动运行环境失败", error) }
                }
            } else if (settingsState.residentStandby && runtime.state == "stopped") {
                withContext(Dispatchers.Main) {
                    try { enterStandby() } catch (error: Exception) { Log.w("GALIAIS", "进入待命常驻失败", error) }
                }
            }
        }
    }

    /** 后台刷新当前运行模式的环境状态与磁盘占用（只读，无需 Root）。 */
    fun refreshEnvironment(modeOverride: String? = null) {
        val targetMode = modeOverride ?: settingsState.effectiveRuntimeMode
        inspectJob?.cancel()
        inspectJob = scope.launch {
            environmentFlow.value = environmentFlow.value.copy(mode = targetMode, loading = true)
            environmentFlow.value = try { LinuxRuntime(app, targetMode).inspect() } catch (error: Exception) {
                Log.w("GALIAIS", "环境巡检失败", error); environmentFlow.value.copy(mode = targetMode, loading = false)
            }
        }
    }

    /**
     * 切换运行模式（Root / 免 Root PRoot）：
     * 默认全自动完成「停止旧模式 → 校验 Root 权限（若需）→ 自动安装离线内置环境（若未安装）→ 启动全部引擎」，
     * 无需用户切换后再手动点击「安装运行环境」或「启动运行环境」。
     */
    fun switchMode(nextMode: String, autoStart: Boolean = true) {
        val galiais = app as GaliaisApplication
        val settings = galiais.settings
        val sameMode = settings.state.value.runtimeMode == nextMode
        if (sameMode) {
            if (autoStart && snapshotFlow.value.idle) start()
            return
        }
        settings.setRuntimeMode(nextMode)
        refreshEnvironment(nextMode)
        if (!autoStart) {
            if (!snapshotFlow.value.idle) stop()
            if (nextMode == RUNTIME_MODE_ROOT && rootAvailableFlow.value != true) {
                scope.launch { requestRoot() }
            }
            return
        }
        if (nextMode == RUNTIME_MODE_ROOT && rootAvailableFlow.value != true) {
            scope.launch {
                val granted = requestRoot()
                withContext(Dispatchers.Main) {
                    if (granted) {
                        restart(nextMode)
                    } else {
                        if (!snapshotFlow.value.idle) stop()
                        galiais.conversations.notify(
                            rootAccessFlow.value?.message ?: "未获得 Root 权限，请授权后重试或切换回免 Root 模式",
                        )
                    }
                }
            }
        } else {
            restart(nextMode)
        }
    }

    suspend fun clearDownloadCache(): Long {
        val state = snapshotFlow.value.state
        check(state in setOf("stopped", "standby", "error", "ready")) { "正在准备或维护运行环境，请稍后再清理缓存" }
        val freed = withContext(Dispatchers.IO) { LinuxRuntime(app, settingsState.effectiveRuntimeMode).clearDownloadCache() }
        refreshEnvironment()
        return freed
    }

    suspend fun clearAppCache(): Long {
        val state = snapshotFlow.value.state
        check(state in setOf("stopped", "standby", "error", "ready")) { "正在准备或维护运行环境，请稍后再清理缓存" }
        val freed = withContext(Dispatchers.IO) { LinuxRuntime(app, settingsState.effectiveRuntimeMode).clearAppCache() }
        refreshEnvironment()
        return freed
    }

    fun maintain(operation: String, deleteCache: Boolean, restart: Boolean) {
        require(operation in setOf(VmRuntimeService.OP_RESET_VM, VmRuntimeService.OP_DELETE_ALL, VmRuntimeService.OP_RESTORE_LEGACY)) { "未知维护操作" }
        app.startForegroundService(Intent(app, VmRuntimeService::class.java).setAction(VmRuntimeService.MAINTAIN)
            .putExtra(VmRuntimeService.EXTRA_OPERATION, operation)
            .putExtra(VmRuntimeService.EXTRA_DELETE_CACHE, deleteCache)
            .putExtra(VmRuntimeService.EXTRA_RESTART, restart)
            .putExtra(VmRuntimeService.EXTRA_MODE, settingsState.effectiveRuntimeMode))
    }

    fun applyKeepAlive(keep: Boolean) { service?.applyKeepAlive(keep) }

    fun setActiveTurnRunning(active: Boolean) { service?.setActiveTurnRunning(active) }

    fun setAppForeground(foreground: Boolean) {
        lastAppForeground = foreground
        service?.setAppForeground(foreground)
    }

    /** 刷新双轨系统级保活实时遥测（Cgroup 逃逸、OOM 防护、内核守卫、电池豁免、Shizuku/幻影进程状态）。 */
    fun refreshKeepAliveDiagnostics(modeOverride: String? = null) {
        val targetMode = modeOverride ?: settingsState.effectiveRuntimeMode
        val galiais = app as GaliaisApplication
        keepAliveInspectJob?.cancel()
        keepAliveInspectJob = scope.launch {
            val diag = RuntimeKeepAliveManager.inspect(
                context = app,
                mode = targetMode,
                rootAvailable = rootAvailableFlow.value == true,
                shizuku = galiais.mobileUse.shizuku,
                androidWakeLockHeld = service?.isAndroidWakeLockHeld == true,
                wifiLockHeld = service?.isWifiLockHeld == true,
            )
            keepAliveFlow.value = diag
        }
    }

    suspend fun applyRootSystemHardening(disablePhantomKiller: Boolean, startPowerGuard: Boolean): String =
        withContext(Dispatchers.IO) {
            val msg = RuntimeKeepAliveManager.applyRootSystemHardeningSync(app, disablePhantomKiller, startPowerGuard)
            refreshKeepAliveDiagnostics(RUNTIME_MODE_ROOT)
            msg
        }

    suspend fun setRootSystemHardening(
        enabled: Boolean,
        disablePhantomKiller: Boolean,
        startPowerGuard: Boolean,
    ): String = withContext(Dispatchers.IO) {
        val msg = RuntimeKeepAliveManager.setRootSystemHardeningSync(
            context = app,
            enabled = enabled,
            disablePhantomKiller = disablePhantomKiller,
            startPowerGuard = startPowerGuard,
        )
        refreshKeepAliveDiagnostics(RUNTIME_MODE_ROOT)
        msg
    }

    suspend fun setRootPowerGuard(enabled: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val ok = RuntimeKeepAliveManager.setRootPowerGuardSync(app, enabled)
            refreshKeepAliveDiagnostics(RUNTIME_MODE_ROOT)
            ok
        }

    suspend fun setPhantomKillerRoot(disableLimit: Boolean): String =
        withContext(Dispatchers.IO) {
            val msg = RuntimeKeepAliveManager.setPhantomKillerRootSync(app, disableLimit)
            refreshKeepAliveDiagnostics(RUNTIME_MODE_ROOT)
            msg
        }

    suspend fun setRootBootScript(install: Boolean): String =
        withContext(Dispatchers.IO) {
            val msg = RuntimeKeepAliveManager.setRootBootScriptSync(app, install)
            refreshKeepAliveDiagnostics(RUNTIME_MODE_ROOT)
            msg
        }

    suspend fun installSystemModule(mode: String, customApkPath: String? = null): String =
        withContext(Dispatchers.IO) {
            val msg = RuntimeKeepAliveManager.installSystemModuleSync(app, mode, customApkPath)
            refreshKeepAliveDiagnostics(RUNTIME_MODE_ROOT)
            msg
        }

    suspend fun removeSystemModule(): String =
        withContext(Dispatchers.IO) {
            val msg = RuntimeKeepAliveManager.removeSystemModuleSync(app)
            refreshKeepAliveDiagnostics(RUNTIME_MODE_ROOT)
            msg
        }

    suspend fun applyProotShizukuBoost(): String {
        val galiais = app as GaliaisApplication
        val msg = RuntimeKeepAliveManager.applyProotShizukuBoost(app, galiais.mobileUse.shizuku)
        refreshKeepAliveDiagnostics(RUNTIME_MODE_PROOT)
        return msg
    }

    /** 单引擎进程级热重载（仅重启 codex 或 claude 守护通道，不中断本地终端 PTY、SSH、SFTP 与其它引擎）。 */
    suspend fun reloadSingleEngine(channel: String): JSONObject = try {
        connected().reloadSingleEngine(channel).await()
    } catch (error: CliRpcException) {
        throw EngineException(error.code, error.message ?: "单引擎热重载失败")
    } catch (error: java.util.concurrent.CompletionException) {
        val cause = error.cause
        if (cause is CliRpcException) throw EngineException(cause.code, cause.message ?: "单引擎热重载失败")
        throw cause ?: error
    }

    /** 停止并回收指定克隆 Agent 的独立守护通道（不影响基础三 Agent 及其他克隆）。 */
    fun stopProfileConnection(profileId: String, stopDaemon: Boolean = true) {
        runCatching { service?.stopProfileConnection(profileId, stopDaemon) }
    }

    private fun connected(): VmRuntimeService = service ?: throw EngineException(-32000, "本地运行服务未连接")

    suspend fun request(engine: EngineKind, method: String, params: JSONObject? = null): Any? {
        val trace = com.galiais.agent.engine.debug.DebugWiretap.enabled
        val started = if (trace) System.nanoTime() else 0L
        return try {
            val future = connected().request(method, params, engine.id)
            val res = try {
                future.await()
            } catch (failure: Exception) {
                val cause = (failure as? java.util.concurrent.CompletionException)?.cause ?: failure
                if (!awaitingSubmitReceipt(method, cause)) throw failure
                throw SubmitResultUnknown("提交结果未知，请核对会话历史", cause)
            }
            if (trace) {
                com.galiais.agent.engine.debug.DebugWiretap.record(
                    channel = engine.id,
                    method = method,
                    durationMs = (System.nanoTime() - started) / 1_000_000L,
                    ok = true,
                    requestParams = params,
                    responsePayload = res,
                )
            }
            res
        } catch (error: CliRpcException) {
            if (trace) com.galiais.agent.engine.debug.DebugWiretap.record(engine.id, method, (System.nanoTime() - started) / 1_000_000L, false, params, errorMessage = error.message)
            throw EngineException(error.code, error.message ?: "引擎请求失败")
        } catch (error: java.util.concurrent.CompletionException) {
            val cause = error.cause
            if (trace) com.galiais.agent.engine.debug.DebugWiretap.record(engine.id, method, (System.nanoTime() - started) / 1_000_000L, false, params, errorMessage = (cause ?: error).message)
            if (cause is CliRpcException) throw EngineException(cause.code, cause.message ?: "引擎请求失败")
            throw cause ?: error
        }
    }

    suspend fun requestObject(engine: EngineKind, method: String, params: JSONObject? = null): JSONObject =
        request(engine, method, params) as? JSONObject ?: throw EngineException(-32603, "${engine.label} 返回了无效响应：$method")

    suspend fun gatewayRequest(method: String, params: JSONObject? = null): JSONObject {
        val trace = com.galiais.agent.engine.debug.DebugWiretap.enabled
        val started = if (trace) System.nanoTime() else 0L
        return try {
            val res = connected().request(method, params, "gateway").await() as? JSONObject
                ?: throw EngineException(-32603, "协议网关返回了无效响应：$method")
            if (trace) {
                com.galiais.agent.engine.debug.DebugWiretap.record("gateway", method, (System.nanoTime() - started) / 1_000_000L, true, params, res)
            }
            res
        } catch (error: CliRpcException) {
            if (trace) com.galiais.agent.engine.debug.DebugWiretap.record("gateway", method, (System.nanoTime() - started) / 1_000_000L, false, params, errorMessage = error.message)
            throw EngineException(error.code, error.message ?: "协议网关请求失败")
        } catch (error: java.util.concurrent.CompletionException) {
            val cause = error.cause
            if (trace) com.galiais.agent.engine.debug.DebugWiretap.record("gateway", method, (System.nanoTime() - started) / 1_000_000L, false, params, errorMessage = (cause ?: error).message)
            if (cause is CliRpcException) throw EngineException(cause.code, cause.message ?: "协议网关请求失败")
            throw cause ?: error
        }
    }

    suspend fun hubRequest(method: String, params: JSONObject? = null, timeoutMs: Long = 120_000): JSONObject {
        val trace = com.galiais.agent.engine.debug.DebugWiretap.enabled
        val started = if (trace) System.nanoTime() else 0L
        return try {
            val res = connected().request(method, params, "agent-hub", timeoutMs).await() as? JSONObject
                ?: throw EngineException(-32603, "Agent Hub 返回了无效响应：$method")
            if (trace) {
                com.galiais.agent.engine.debug.DebugWiretap.record("agent-hub", method, (System.nanoTime() - started) / 1_000_000L, true, params, res)
            }
            res
        } catch (error: CliRpcException) {
            if (trace) com.galiais.agent.engine.debug.DebugWiretap.record("agent-hub", method, (System.nanoTime() - started) / 1_000_000L, false, params, errorMessage = error.message)
            throw EngineException(error.code, error.message ?: "Agent 服务请求失败")
        } catch (error: java.util.concurrent.CompletionException) {
            val cause = error.cause
            if (trace) com.galiais.agent.engine.debug.DebugWiretap.record("agent-hub", method, (System.nanoTime() - started) / 1_000_000L, false, params, errorMessage = (cause ?: error).message)
            if (cause is CliRpcException) throw EngineException(cause.code, cause.message ?: "Agent 服务请求失败")
            throw cause ?: error
        }
    }

    fun hubRespond(id: Any, result: Any?) = connected().respond(id, result, "agent-hub")

    internal suspend fun historyRequest(key: ConversationKey, cwd: String?, cursor: String?): JSONObject {
        suspend fun fetch(params: JSONObject): JSONObject {
            params.put("sessionId", key.id)
            val method = historyMethod(key.engine)
            return if (key.engine.isClaudeFamily) requestObject(key.engine, method, params)
            else hubRequest(method, params.put("agentId", key.engine.id))
        }
        val first = fetch(jsonOf("cwd" to cwd, "cursor" to cursor,
            "turnLimit" to if (cursor == null) INITIAL_HISTORY_TURNS else HISTORY_PAGE_TURNS))
        val transfer = first.str("transfer") ?: return first
        return withContext(Dispatchers.Default) {
            val json = StringBuilder()
            var part = first
            while (true) {
                val chunk = part.getString("chunk")
                check(part.getString("transfer") == transfer && part.getInt("offset") == json.length && chunk.isNotEmpty()) {
                    "会话历史分块不连续"
                }
                json.append(chunk)
                if (part.getBoolean("done")) break
                part = fetch(jsonOf("transfer" to transfer, "offset" to json.length))
            }
            JSONObject(json.toString())
        }
    }
    fun hubReject(id: Any, code: Int, message: String) = connected().reject(id, code, message, "agent-hub")

    val hubAvailable: Boolean
        get() = snapshotFlow.value.engineInfo?.optJSONObject("agentHub")?.has("error") == false

    val hubSupportsAsyncPrompt: Boolean
        get() = snapshotFlow.value.engineInfo
            ?.optJSONObject("agentHub")
            ?.optJSONObject("capabilities")
            ?.optBoolean("asyncPrompt", false) == true

    /** 实时读取底层前台服务状态，消除异步快照延迟窗口下的误判。 */
    val isServiceReady: Boolean
        get() = service?.state == "ready"

    val gatewayEndpoint: Pair<Int, String>?
        get() {
            val gw = snapshotFlow.value.engineInfo?.optJSONObject("gateway") ?: return null
            val port = gw.optInt("port", 0)
            val token = gw.optString("token")
            return if (port in 1..65535 && token.isNotEmpty()) port to token else null
        }

    fun respond(engine: EngineKind, id: Any, result: Any?) = connected().respond(id, result, engine.id)
    fun reject(engine: EngineKind, id: Any, code: Int, message: String) = connected().reject(id, code, message, engine.id)

    fun start() = start(restartUpdatedRuntime = true)

    private fun start(restartUpdatedRuntime: Boolean) {
        val mode = settingsState.effectiveRuntimeMode
        if (VmRuntimeService.requestStartIfRunning(mode)) return
        app.startForegroundService(Intent(app, VmRuntimeService::class.java).setAction(VmRuntimeService.START)
            .putExtra(VmRuntimeService.EXTRA_MODE, mode)
            .putExtra(VmRuntimeService.EXTRA_RESTART_UPDATED_RUNTIME, restartUpdatedRuntime))
    }

    fun enterStandby() {
        runCatching {
            app.startForegroundService(
                Intent(app, VmRuntimeService::class.java)
                    .setAction(VmRuntimeService.STANDBY)
                    .putExtra(VmRuntimeService.EXTRA_MODE, settingsState.effectiveRuntimeMode),
            )
        }.onFailure {
            Log.w("GALIAIS", "无法进入待命常驻模式", it)
        }
    }

    fun exitStandby() {
        if (VmRuntimeService.requestExitStandbyIfRunning()) return
        runCatching {
            app.startService(Intent(app, VmRuntimeService::class.java).setAction(VmRuntimeService.EXIT_STANDBY))
        }.onFailure {
            Log.w("GALIAIS", "无法退出待命常驻模式", it)
        }
    }

    fun applyResidentStandby(enabled: Boolean) {
        val currentState = snapshotFlow.value.state
        if (enabled && currentState == "stopped") {
            enterStandby()
        } else if (!enabled && currentState == "standby") {
            exitStandby()
        }
    }
    fun stop() {
        if (VmRuntimeService.requestStopIfRunning()) return
        runCatching {
            app.startService(Intent(app, VmRuntimeService::class.java).setAction(VmRuntimeService.STOP))
        }.onFailure {
            Log.w("GALIAIS", "无法通过 startService 停止后台运行服务（可能未在运行或受后台限制）", it)
        }
    }

    fun restart() = restart(modeOverride = null)

    fun restart(modeOverride: String?) {
        app.startForegroundService(
            Intent(app, VmRuntimeService::class.java)
                .setAction(VmRuntimeService.RESTART)
                .putExtra(VmRuntimeService.EXTRA_MODE, modeOverride ?: settingsState.effectiveRuntimeMode),
        )
    }
}
