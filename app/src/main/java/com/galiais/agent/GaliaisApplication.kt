package com.galiais.agent

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.UserManager
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import android.util.Log
import com.galiais.agent.engine.AgentProfileManager
import com.galiais.agent.engine.AppSettings
import com.galiais.agent.engine.ComputerUseRepository
import com.galiais.agent.engine.ConversationRepository
import com.galiais.agent.engine.EnvSshRepository
import com.galiais.agent.engine.ExtensionRepository
import com.galiais.agent.engine.LinuxEnvManager
import com.galiais.agent.engine.RemoteConnectionRepository
import com.galiais.agent.engine.RuntimeClient
import com.galiais.agent.engine.SuperAgentCoordinator
import com.galiais.agent.engine.ToolchainRepository
import com.galiais.agent.engine.UsbPcBridgeReceiver
import com.galiais.agent.engine.browser.BrowserUseEngine
import com.galiais.agent.engine.debug.DebugToolboxRepository
import com.galiais.agent.engine.fs.UnifiedFileRepository
import com.galiais.agent.engine.mobile.MobileUseEngine
import com.galiais.agent.island.DynamicIslandCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 线程安全且禁止同线程循环重入的惰性单例委托：
 * Kotlin 标准库 `SynchronizedLazyImpl` 基于可重入 `synchronized` 锁，若初始化链路出现隐式环路
 * （例如 A.init 同步访问 B，B 又依赖 A），会静默构造出两个 A 实例并导致事件/委派被双倍消费。
 * 此委托在检测到同线程重入时立即 fail-fast 抛出异常，从机制上杜绝僵尸双实例。
 */
internal fun <T> nonReentrantLazy(name: String, initializer: () -> T): Lazy<T> =
    NonReentrantSynchronizedLazy(name, initializer)

private object UninitializedLazyValue

private class NonReentrantSynchronizedLazy<out T>(
    private val name: String,
    initializer: () -> T,
) : Lazy<T> {
    private var initializer: (() -> T)? = initializer
    @Volatile private var _value: Any? = UninitializedLazyValue
    private var initializing = false
    private val lock = Any()

    @Suppress("UNCHECKED_CAST")
    override val value: T
        get() {
            val v1 = _value
            if (v1 !== UninitializedLazyValue) return v1 as T
            return synchronized(lock) {
                val v2 = _value
                if (v2 !== UninitializedLazyValue) return@synchronized v2 as T
                check(!initializing) { "检测到循环依赖重入初始化：$name" }
                initializing = true
                try {
                    val typed = initializer!!()
                    _value = typed
                    initializer = null
                    typed
                } finally {
                    initializing = false
                }
            }
        }

    override fun isInitialized(): Boolean = _value !== UninitializedLazyValue
}

class GaliaisApplication : Application() {
    val settings: AppSettings by nonReentrantLazy("settings") { AppSettings(this) }
    val runtime: RuntimeClient by nonReentrantLazy("runtime") { RuntimeClient(this) }
    val conversations: ConversationRepository by nonReentrantLazy("conversations") { ConversationRepository(runtime, settings) }
    val fileManager: UnifiedFileRepository by nonReentrantLazy("fileManager") { UnifiedFileRepository(this, runtime, settings) }
    val mobileUse: MobileUseEngine by nonReentrantLazy("mobileUse") {
        MobileUseEngine(
            app = this,
            runtime = runtime,
            settings = settings,
            fileManager = fileManager,
            agentBusyFlow = conversations.anyAgentRunning,
            onNotify = { conversations.notify(it) },
        )
    }
    val browserUse: BrowserUseEngine by nonReentrantLazy("browserUse") {
        BrowserUseEngine(
            app = this,
            settings = settings,
            conversations = conversations,
            isAppForeground = { dynamicIsland.isAppForeground.value },
            onNotify = { conversations.notify(it) },
        )
    }
    val computerUse: ComputerUseRepository by nonReentrantLazy("computerUse") { ComputerUseRepository(runtime) { conversations.notify(it) } }
    val toolchains: ToolchainRepository by nonReentrantLazy("toolchains") { ToolchainRepository(runtime, settings) { conversations.notify(it) } }
    val extensions: ExtensionRepository by nonReentrantLazy("extensions") { conversations.extensions }
    val envSsh: EnvSshRepository by nonReentrantLazy("envSsh") { conversations.envSsh }
    val remoteConnections: RemoteConnectionRepository by nonReentrantLazy("remoteConnections") { RemoteConnectionRepository(runtime) { conversations.notify(it) } }
    val superAgent: SuperAgentCoordinator by nonReentrantLazy("superAgent") { conversations.superAgent }
    val linuxEnvs: LinuxEnvManager by nonReentrantLazy("linuxEnvs") { LinuxEnvManager(this, runtime, settings) { conversations.notify(it) } }
    val agentProfiles: AgentProfileManager by nonReentrantLazy("agentProfiles") { AgentProfileManager(this, runtime, settings, conversations) }
    val dynamicIsland: DynamicIslandCoordinator by nonReentrantLazy("dynamicIsland") { DynamicIslandCoordinator(this, settings, conversations) }
    val debugToolbox: DebugToolboxRepository by nonReentrantLazy("debugToolbox") { DebugToolboxRepository(this) }
    var network: VmNetworkBroker? = null
        private set
    var networkError: String? = null
        private set
    private val ceInitialized = AtomicBoolean(false)
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        fun isUnlocked() = runCatching { getSystemService(UserManager::class.java)?.isUserUnlocked == true }.getOrDefault(false)
        if (isUnlocked()) {
            initializeCredentialEncryptedComponents()
        } else {
            // 系统化常驻模式在锁屏解锁前被拉起时，延后到 ACTION_USER_UNLOCKED 再访问 CE 存储，防止直启崩溃。
            val unlockReceiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent?.action == Intent.ACTION_USER_UNLOCKED) finish()
                }

                fun finish() {
                    runCatching { unregisterReceiver(this) }
                    initializeCredentialEncryptedComponents()
                }
            }
            val filter = IntentFilter(Intent.ACTION_USER_UNLOCKED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(unlockReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(unlockReceiver, filter)
            }
            if (isUnlocked()) unlockReceiver.finish()
        }
    }

    private fun initializeCredentialEncryptedComponents() {
        if (!ceInitialized.compareAndSet(false, true)) return
        cleanupStaleLeases()
        // 后台异步修剪超额文件预览暂存与过期临时包，避免阻塞冷启动同时根治 cache/file-viewer 失控膨胀
        kotlin.concurrent.thread(start = true, isDaemon = true, name = "solbraid-cache-prune") {
            runCatching { LinuxRuntime.pruneTransientAppCaches(this@GaliaisApplication) }
        }
        // 原生 Root / PRoot 模式已脱离旧 QEMU 方案，不再冷启动常驻 VmNetworkBroker 线程与抽象 Socket。
        runtime.bind()
        conversations.toString() // 立即开始订阅运行服务事件
        dynamicIsland.toString() // 启动灵动岛 / 实时更新协调器
        appScope.launch {
            dynamicIsland.isAppForeground.collect { fg ->
                runtime.setAppForeground(fg)
            }
        }
        registerUsbAutoDetectReceiver()
    }

    private fun registerUsbAutoDetectReceiver() {
        runCatching {
            val filter = IntentFilter().apply {
                addAction(UsbPcBridgeReceiver.ACTION_USB_STATE)
                addAction(Intent.ACTION_POWER_CONNECTED)
            }
            val receiver = UsbPcBridgeReceiver()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, filter)
            }
        }.onFailure {
            Log.w("GaliaisApp", "注册 USB 插线自动识别监听失败: ${it.message}")
        }
    }

    private fun readPersistedNetworkName(file: File): String? {
        if (!file.isFile) return null
        val text = try { file.readText(Charsets.UTF_8).trim() } catch (_: Exception) { return null }
        return text.takeIf { Regex("^galiais\\.network\\.[a-zA-Z0-9.-]{1,64}$").matches(it) }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            com.galiais.agent.ui.ArtifactWebViewPool.clear()
        }
    }

    private fun cleanupStaleLeases() {
        val cutoff = System.currentTimeMillis() - 60_000L
        filesDir.listFiles { file ->
            file.isFile && file.name.startsWith("root-session-") && file.name.endsWith(".lease") && file.lastModified() < cutoff
        }?.forEach { runCatching { it.delete() } }
    }
}
