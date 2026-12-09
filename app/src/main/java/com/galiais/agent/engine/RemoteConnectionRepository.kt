package com.galiais.agent.engine

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * 三大桌面端原生远连协议枚举（与 runtime/native-remote-bridges.mjs 一一对应）：
 * - Codex: WebSocket (`codex_ws`) / Local Daemon Socket (`codex_daemon`) / Hardened SSH (`codex_ssh`)
 * - Claude: Hardened SSH (`claude_ssh`) / Official Anthropic CCR (`claude_ccr`)
 * - Antigravity: Remote SSH 12B Bootstrap (`antigravity_ssh`) / Boq Mesh `remote-control` / DesktopHost ECDSA P-256
 */
enum class RemoteEndpointKind(val id: String, val engine: String, val label: String, val subtitle: String) {
    CODEX_WS("codex_ws", "codex", "Codex WebSocket 直连", "直连桌面/远端 codex app-server --listen ws(s)://"),
    CODEX_DAEMON("codex_daemon", "codex", "Codex Daemon Socket", "直连本机常驻 app-server-control.sock"),
    CODEX_SSH("codex_ssh", "codex", "Codex SSH 远端主机", "硬化 OpenSSH 隧道直连远端 codex app-server"),
    CLAUDE_SSH("claude_ssh", "claude", "Claude SSH 远端主机", "硬化 OpenSSH 直连远端 claude stream-json"),
    CLAUDE_CCR("claude_ccr", "claude", "Claude CCR 云桥接", "连接官方 /v1/code/sessions (cse_*) 桌面/远端会话"),
    ANTIGRAVITY_SSH("antigravity_ssh", "antigravity", "Antigravity Remote SSH", "12B 防伪造引导 + 远端 agy acp + localOnly 降权"),
    ANTIGRAVITY_REMOTE_CONTROL("antigravity_remote_control", "antigravity", "Antigravity Remote Control", "托管官方 agy remote-control (Boq Mesh) 守护"),
    ANTIGRAVITY_DESKTOP_HOST("antigravity_desktop_host", "antigravity", "Antigravity DesktopHost", "ECDSA P-256 短指纹配对端点");

    companion object {
        fun of(id: String): RemoteEndpointKind? = entries.firstOrNull { it.id == id }
    }
}

@Immutable
data class RemoteEndpointConfig(
    val id: String = "",
    val engine: String,
    val kind: RemoteEndpointKind,
    val name: String,
    val url: String = "",
    val socketPath: String = "",
    val sshHost: String = "",
    val sshUser: String = "",
    val sshPort: Int = 22,
    val sshIdentityFile: String = "",
    val remoteCwd: String = "",
    val remoteBinary: String = "",
    val sessionId: String = "",
    val socksPort: Int = 0,
    val localOnlyGuard: Boolean = true,
    val hasToken: Boolean = false,
    val bearerToken: String = "",
    val accountAuth: Boolean = false,
    val machineName: String = "",
    val webUrl: String = "",
    val environmentId: String = "",
    val desktopHostPubKey: String = "",
    val desktopHostFingerprint: String = "",
    val updatedAt: Long = 0L,
) {
    fun toUpsertJson(setActive: Boolean = false): JSONObject = JSONObject().apply {
        if (id.isNotBlank()) put("id", id)
        put("kind", kind.id)
        put("name", name)
        if (url.isNotBlank()) put("url", url)
        if (socketPath.isNotBlank()) put("socketPath", socketPath)
        if (sshHost.isNotBlank()) put("sshHost", sshHost)
        if (sshUser.isNotBlank()) put("sshUser", sshUser)
        put("sshPort", sshPort)
        if (sshIdentityFile.isNotBlank()) put("sshIdentityFile", sshIdentityFile)
        if (remoteCwd.isNotBlank()) put("remoteCwd", remoteCwd)
        if (remoteBinary.isNotBlank()) put("remoteBinary", remoteBinary)
        if (sessionId.isNotBlank()) put("sessionId", sessionId)
        if (socksPort > 0) put("socksPort", socksPort)
        put("localOnlyGuard", localOnlyGuard)
        if (bearerToken.isNotBlank()) put("bearerToken", bearerToken)
        if (accountAuth) put("accountAuth", true)
        if (machineName.isNotBlank()) put("machineName", machineName)
        if (webUrl.isNotBlank()) put("webUrl", webUrl)
        if (environmentId.isNotBlank()) put("environmentId", environmentId)
        if (desktopHostPubKey.isNotBlank()) put("desktopHostPubKey", desktopHostPubKey)
        if (setActive) put("setActive", true)
    }

    companion object {
        fun fromJson(obj: JSONObject): RemoteEndpointConfig? {
            val kind = RemoteEndpointKind.of(obj.optString("kind")) ?: return null
            return RemoteEndpointConfig(
                id = obj.optString("id"),
                engine = obj.optString("engine", kind.engine),
                kind = kind,
                name = obj.optString("name", obj.optString("id")),
                url = obj.optString("url"),
                socketPath = obj.optString("socketPath"),
                sshHost = obj.optString("sshHost"),
                sshUser = obj.optString("sshUser"),
                sshPort = obj.optInt("sshPort", 22),
                sshIdentityFile = obj.optString("sshIdentityFile"),
                remoteCwd = obj.optString("remoteCwd"),
                remoteBinary = obj.optString("remoteBinary"),
                sessionId = obj.optString("sessionId"),
                socksPort = obj.optInt("socksPort", 0),
                localOnlyGuard = obj.optBoolean("localOnlyGuard", true),
                hasToken = obj.optBoolean("hasToken", false),
                accountAuth = obj.optBoolean("accountAuth", false),
                machineName = obj.optString("machineName"),
                webUrl = obj.optString("webUrl"),
                environmentId = obj.optString("environmentId"),
                desktopHostFingerprint = obj.optString("desktopHostFingerprint"),
                updatedAt = obj.optLong("updatedAt", 0L),
            )
        }
    }
}

@Immutable
data class RemoteControlDaemonState(
    val engine: String,
    val running: Boolean = false,
    val status: String = "stopped",
    val bridgeUrl: String = "",
    val sessionId: String = "",
) {
    companion object {
        fun fromJson(engine: String, obj: JSONObject?): RemoteControlDaemonState = RemoteControlDaemonState(
            engine = engine,
            running = obj?.optBoolean("running", false) == true,
            status = obj?.cleanStr("status") ?: "stopped",
            bridgeUrl = obj?.cleanStr("bridgeUrl").orEmpty(),
            sessionId = obj?.cleanStr("sessionId").orEmpty(),
        )
    }
}

@Immutable
data class HistorySearchHit(
    val engine: String,
    val sessionId: String,
    val title: String,
    val cwd: String,
    val updatedAt: Long,
    val matchCount: Int,
    val snippet: String,
    val remoteSessionId: String? = null,
    val localMatched: Boolean = true,
)

@Immutable
data class HistorySearchResponse(
    val hits: List<HistorySearchHit> = emptyList(),
    val truncated: Boolean = false,
    val scannedFiles: Int = 0,
    val totalFiles: Int = 0,
)

@Immutable
data class GuardianActionReview(
    val verdict: String,
    val riskLevel: String,
    val score: Int,
    val rationale: String,
    val requiresDwellMs: Long,
)

@Immutable
data class DiscoveredDesktopItem(
    val id: String,
    val engine: String,
    val kind: String,
    val title: String,
    val machineName: String = "",
    val status: String = "",
    val isRemoteControl: Boolean = true,
    val connectable: Boolean = false,
    val repo: String = "",
    val wsUrl: String = "",
    val webUrl: String = "",
    val updatedAtMs: Long = 0L,
) {
    companion object {
        fun fromJson(obj: JSONObject): DiscoveredDesktopItem = DiscoveredDesktopItem(
            id = obj.cleanStr("id").orEmpty(),
            engine = obj.cleanStr("engine").orEmpty(),
            kind = obj.cleanStr("kind").orEmpty(),
            title = obj.cleanStr("title") ?: obj.cleanStr("id").orEmpty(),
            machineName = obj.cleanStr("machineName").orEmpty(),
            status = obj.cleanStr("status").orEmpty(),
            isRemoteControl = obj.optBoolean("isRemoteControl", true),
            connectable = obj.optBoolean("connectable", false),
            repo = obj.cleanStr("repo").orEmpty(),
            wsUrl = obj.cleanStr("wsUrl").orEmpty(),
            webUrl = obj.cleanStr("webUrl").orEmpty(),
            updatedAtMs = obj.optLong("updatedAtMs", 0L),
        )
    }
}

@Immutable
data class EngineDiscoveryState(
    val engine: String,
    val loggedIn: Boolean = false,
    val hasApiKeyOnly: Boolean = false,
    val email: String = "",
    val plan: String = "",
    val expired: Boolean = false,
    val ok: Boolean = true,
    val error: String = "",
    val setupCommand: String = "",
    val setupHint: String = "",
    val items: List<DiscoveredDesktopItem> = emptyList(),
) {
    companion object {
        fun fromJson(engine: String, obj: JSONObject?): EngineDiscoveryState {
            if (obj == null) return EngineDiscoveryState(engine = engine)
            val arr = obj.optJSONArray("items") ?: JSONArray()
            val list = buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let(DiscoveredDesktopItem::fromJson)?.let(::add)
                }
            }
            return EngineDiscoveryState(
                engine = obj.cleanStr("engine") ?: engine,
                loggedIn = obj.optBoolean("loggedIn", false),
                hasApiKeyOnly = obj.optBoolean("hasApiKeyOnly", false),
                email = obj.cleanStr("email").orEmpty(),
                plan = obj.cleanStr("plan").orEmpty(),
                expired = obj.optBoolean("expired", false),
                ok = obj.optBoolean("ok", true),
                error = obj.cleanStr("error").orEmpty(),
                setupCommand = obj.cleanStr("setupCommand").orEmpty(),
                setupHint = obj.cleanStr("setupHint").orEmpty(),
                items = list,
            )
        }
    }
}

@Immutable
data class DesktopDiscoverySnapshot(
    val refreshedAt: Long = 0L,
    val claude: EngineDiscoveryState = EngineDiscoveryState("claude"),
    val codex: EngineDiscoveryState = EngineDiscoveryState("codex"),
    val antigravity: EngineDiscoveryState = EngineDiscoveryState("antigravity"),
    val loading: Boolean = false,
) {
    fun forEngine(engine: String): EngineDiscoveryState = when (engine) {
        "claude" -> claude
        "codex" -> codex
        else -> antigravity
    }
}

@Immutable
data class RemoteConnectionsState(
    val endpoints: List<RemoteEndpointConfig> = emptyList(),
    val activeByEngine: Map<String, String> = emptyMap(),
    val verified: Boolean = true,
    val tampered: Boolean = false,
    val claudeRemoteControl: RemoteControlDaemonState = RemoteControlDaemonState("claude"),
    val antigravityRemoteControl: RemoteControlDaemonState = RemoteControlDaemonState("antigravity"),
    val discovery: DesktopDiscoverySnapshot = DesktopDiscoverySnapshot(),
    val loading: Boolean = false,
) {
    fun activeEndpointFor(engine: String): RemoteEndpointConfig? {
        val activeId = activeByEngine[engine] ?: return null
        return endpoints.firstOrNull { it.id == activeId && it.engine == engine }
    }
}

/**
 * 统一远端原生连接与跨引擎历史检索引擎仓库：
 * 管理 Codex / Claude / Antigravity 三家各自的原生远连端点、remote-control 守护进程、
 * 跨三引擎 FTS5/JSONL 全文检索、Antigravity 数据库离线压缩及运行时 AI Guardian 审校。
 */
class RemoteConnectionRepository(
    private val runtime: RuntimeClient,
    private val onNotify: (String) -> Unit,
) {
    private val stateFlow = MutableStateFlow(RemoteConnectionsState())
    val state: StateFlow<RemoteConnectionsState> = stateFlow.asStateFlow()

    suspend fun refresh() {
        if (!runtime.snapshot.value.ready) return
        stateFlow.value = stateFlow.value.copy(loading = true)
        try {
            val res = runtime.hubRequest("remote/list", JSONObject())
            val eps = buildList {
                val arr = res.optJSONArray("endpoints") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let(RemoteEndpointConfig::fromJson)?.let(::add)
                }
            }
            val active = buildMap {
                val obj = res.optJSONObject("activeByEngine")
                val keys = obj?.keys()
                while (keys != null && keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optString(k).trim()
                    if (v.isNotEmpty()) put(k, v)
                }
            }
            val agyRc = runCatching { runtime.hubRequest("remote/controlStatus", jsonOf("engine" to "antigravity")) }.getOrNull()
            val claudeRc = runCatching { runtime.requestObject(EngineKind.CLAUDE, "remote/controlStatus", JSONObject()) }.getOrNull()
            stateFlow.value = stateFlow.value.copy(
                endpoints = eps,
                activeByEngine = active,
                verified = res.optBoolean("verified", true),
                tampered = res.optBoolean("tampered", false),
                claudeRemoteControl = RemoteControlDaemonState.fromJson("claude", claudeRc),
                antigravityRemoteControl = RemoteControlDaemonState.fromJson("antigravity", agyRc),
                loading = false,
            )
        } catch (e: CancellationException) {
            stateFlow.value = stateFlow.value.copy(loading = false)
            throw e
        } catch (e: Exception) {
            stateFlow.value = stateFlow.value.copy(loading = false)
            onNotify("刷新远端连接失败：${e.message}")
        }
    }

    /** 复用本机三大 CLI 已登录账号，自动发现同账号下电脑端在线的桌面会话 / 实例。 */
    suspend fun discoverDesktops() {
        if (!runtime.snapshot.value.ready) return
        stateFlow.value = stateFlow.value.copy(discovery = stateFlow.value.discovery.copy(loading = true))
        try {
            val res = runtime.hubRequest("remote/discover", JSONObject(), timeoutMs = 20_000)
            val engines = res.optJSONObject("engines")
            stateFlow.value = stateFlow.value.copy(
                discovery = DesktopDiscoverySnapshot(
                    refreshedAt = res.optLong("refreshedAt", System.currentTimeMillis()),
                    claude = EngineDiscoveryState.fromJson("claude", engines?.optJSONObject("claude")),
                    codex = EngineDiscoveryState.fromJson("codex", engines?.optJSONObject("codex")),
                    antigravity = EngineDiscoveryState.fromJson("antigravity", engines?.optJSONObject("antigravity")),
                    loading = false,
                ),
            )
        } catch (e: CancellationException) {
            stateFlow.value = stateFlow.value.copy(discovery = stateFlow.value.discovery.copy(loading = false))
            throw e
        } catch (e: Exception) {
            stateFlow.value = stateFlow.value.copy(discovery = stateFlow.value.discovery.copy(loading = false))
            onNotify("发现同账号桌面失败：${e.message}")
        }
    }

    suspend fun upsert(endpoint: RemoteEndpointConfig, setActive: Boolean = false): RemoteEndpointConfig? {
        val res = runtime.hubRequest("remote/upsert", endpoint.toUpsertJson(setActive = false))
        val saved = res.optJSONObject("endpoint")?.let(RemoteEndpointConfig::fromJson)
        if (setActive && saved != null) {
            setActive(saved.engine, saved.id)
        } else {
            refresh()
        }
        return saved
    }

    suspend fun remove(id: String) {
        val wasCodexActive = stateFlow.value.activeByEngine["codex"] == id
        runtime.hubRequest("remote/remove", jsonOf("id" to id))
        if (wasCodexActive && runtime.snapshot.value.ready) {
            runCatching { runtime.reloadSingleEngine("codex", failRuntimeOnError = false) }
        }
        refresh()
    }

    suspend fun setActive(engine: String, endpointId: String?) {
        val targetId = endpointId?.trim().orEmpty()
        if (engine == "codex" && targetId.isNotEmpty()) {
            // 切换 Codex 通道前先探测连通性，避免无效地址导致热重载失败
            testEndpoint(targetId)
        }
        val prevId = stateFlow.value.activeByEngine[engine]
        runtime.hubRequest("remote/setActive", jsonOf("engine" to engine, "endpointId" to targetId))
        if (engine == "codex" && runtime.snapshot.value.ready) {
            try {
                runtime.reloadSingleEngine("codex", failRuntimeOnError = false)
            } catch (e: Exception) {
                // 回滚至先前配置并恢复本地通道，确保不影响本地运行环境
                runCatching {
                    runtime.hubRequest("remote/setActive", jsonOf("engine" to engine, "endpointId" to (prevId ?: "")))
                    runtime.reloadSingleEngine("codex", failRuntimeOnError = false)
                }
                refresh()
                throw IllegalStateException("切换 Codex 桌面通道失败，已自动回退：${e.message}", e)
            }
        }
        refresh()
    }

    /** 一键连接同账号发现的桌面会话或端点。 */
    suspend fun connectDiscovered(item: DiscoveredDesktopItem): RemoteEndpointConfig? {
        val cfg = when {
            item.engine == "claude" && item.kind == "claude_ccr" -> RemoteEndpointConfig(
                id = "ccr-${item.id.take(36)}",
                engine = "claude",
                kind = RemoteEndpointKind.CLAUDE_CCR,
                name = item.title.ifBlank { "Claude 桌面 · ${item.id.takeLast(6)}" },
                url = "https://api.anthropic.com",
                sessionId = item.id,
                accountAuth = true,
                machineName = item.machineName,
                webUrl = item.webUrl,
                localOnlyGuard = true,
            )
            item.engine == "codex" && item.wsUrl.isNotBlank() -> RemoteEndpointConfig(
                id = "codex-env-${item.id.take(32)}",
                engine = "codex",
                kind = RemoteEndpointKind.CODEX_WS,
                name = item.title.ifBlank { "Codex 桌面" },
                url = item.wsUrl,
                machineName = item.machineName,
                environmentId = item.id,
                webUrl = item.webUrl,
                localOnlyGuard = true,
            )
            else -> throw IllegalStateException("该云端实例暂不支持 App 内直连，请使用浏览器打开或通过 WebSocket / SSH 连接")
        }
        return upsert(cfg, setActive = true)
    }

    suspend fun testEndpoint(id: String): String {
        val res = runtime.hubRequest("remote/test", jsonOf("id" to id), timeoutMs = 25_000)
        return res.optString("detail").ifBlank { res.optString("version", "连接探测通过") }
    }

    suspend fun startRemoteControl(engine: String, cwd: String): RemoteControlDaemonState {
        val res = if (engine == "claude") {
            runtime.requestObject(EngineKind.CLAUDE, "remote/controlStart", jsonOf("cwd" to cwd))
        } else {
            runtime.hubRequest("remote/controlStart", jsonOf("engine" to engine, "cwd" to cwd))
        }
        refresh()
        return RemoteControlDaemonState.fromJson(engine, res)
    }

    suspend fun stopRemoteControl(engine: String): RemoteControlDaemonState {
        val res = if (engine == "claude") {
            runtime.requestObject(EngineKind.CLAUDE, "remote/controlStop", JSONObject())
        } else {
            runtime.hubRequest("remote/controlStop", jsonOf("engine" to engine))
        }
        refresh()
        return RemoteControlDaemonState.fromJson(engine, res)
    }

    suspend fun searchHistory(query: String, engines: List<String> = listOf("antigravity", "claude", "codex"), limit: Int = 30): List<HistorySearchHit> =
        searchHistoryDetailed(query, engines, limit).hits

    suspend fun searchHistoryDetailed(query: String, engines: List<String> = listOf("antigravity", "claude", "codex"), limit: Int = 30): HistorySearchResponse {
        if (query.isBlank()) return HistorySearchResponse()
        val res = runtime.hubRequest("history/search", jsonOf("query" to query, "engines" to JSONArray(engines), "limit" to limit))
        val arr = res.optJSONArray("results")
        val hits = if (arr == null) emptyList() else buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val eng = o.cleanStr("engine") ?: continue
                val sid = o.cleanStr("sessionId") ?: continue
                add(
                    HistorySearchHit(
                        engine = eng,
                        sessionId = sid,
                        title = o.cleanStr("title") ?: sid,
                        cwd = o.cleanStr("cwd").orEmpty(),
                        updatedAt = o.optLong("updatedAt", 0L),
                        matchCount = o.optInt("matchCount", 1).coerceAtLeast(1),
                        snippet = o.cleanStr("snippet").orEmpty(),
                        remoteSessionId = o.cleanStr("remoteSessionId"),
                        localMatched = o.optBoolean("localMatched", true),
                    ),
                )
            }
        }
        return HistorySearchResponse(
            hits = hits,
            truncated = res.optBoolean("truncated", false),
            scannedFiles = res.optInt("scannedFiles", 0),
            totalFiles = res.optInt("totalFiles", 0),
        )
    }

    suspend fun compactAntigravityDb(dryRun: Boolean = false): String {
        val res = runtime.hubRequest("agy/compactDb", jsonOf("dryRun" to dryRun), timeoutMs = 60_000)
        return res.optString("output").ifBlank { if (dryRun) "预览完成" else "压缩完成" }
    }

    suspend fun reviewToolAction(action: String, params: JSONObject = JSONObject()): GuardianActionReview {
        val res = runtime.hubRequest("guardian/reviewAction", jsonOf("action" to action, "params" to params))
        return GuardianActionReview(
            verdict = res.optString("verdict", "allow"),
            riskLevel = res.optString("riskLevel", "low"),
            score = res.optInt("score", 95),
            rationale = res.optString("rationale"),
            requiresDwellMs = res.optLong("requiresDwellMs", 0L),
        )
    }
}
