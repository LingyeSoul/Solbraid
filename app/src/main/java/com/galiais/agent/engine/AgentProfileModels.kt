package com.galiais.agent.engine

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

const val DEFAULT_LINUX_ENV_ID = "default"
const val WORKSPACE_UI_MODE_PILLS = "pills"
const val WORKSPACE_UI_MODE_SWITCHER = "switcher"

private val SAFE_PROFILE_ID_RE = Regex("^[a-z0-9][a-z0-9_-]{1,31}$")
private val BASE_AGENT_IDS = setOf("codex", "claude", "antigravity", "pi")

/** 克隆分身创建时按维度勾选的拷贝策略（默认全独立深拷贝，绝不反向污染基准三 Agent）。 */
@Immutable
data class AgentProfileCloneOptions(
    val copyConfig: Boolean = true,
    val copyExtensions: Boolean = true,
    val copyAuth: Boolean = false,
    val copyProviderRouting: Boolean = true,
    val copyEnvVars: Boolean = true,
    val copySystemPrompt: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("copyConfig", copyConfig)
        put("copyExtensions", copyExtensions)
        put("copyAuth", copyAuth)
        put("copyProviderRouting", copyProviderRouting)
        put("copyEnvVars", copyEnvVars)
        put("copySystemPrompt", copySystemPrompt)
    }

    companion object {
        val BLANK = AgentProfileCloneOptions(false, false, false, false, false, false)
        val FULL_COPY = AgentProfileCloneOptions(true, true, true, true, true, true)

        fun fromJson(obj: JSONObject?): AgentProfileCloneOptions {
            if (obj == null) return AgentProfileCloneOptions()
            return AgentProfileCloneOptions(
                copyConfig = obj.optBoolean("copyConfig", true),
                copyExtensions = obj.optBoolean("copyExtensions", true),
                copyAuth = obj.optBoolean("copyAuth", false),
                copyProviderRouting = obj.optBoolean("copyProviderRouting", true),
                copyEnvVars = obj.optBoolean("copyEnvVars", true),
                copySystemPrompt = obj.optBoolean("copySystemPrompt", true),
            )
        }
    }
}

/**
 * 独立隔离的 Agent 克隆分身模型。
 * 物理数据统一托管在 Android `filesDir/ap/<id>/`，挂载至各 Linux 环境的 `/opt/solbraid-profiles/<id>`，
 * 任何配置、MCP、Skills、Rules、认证与会话变更均与默认三 Agent 及其他分身彻底隔离。
 */
@Immutable
data class AgentProfile(
    val id: String,
    /** 底层基础引擎 ID："codex" | "claude" | "antigravity"。 */
    val baseEngineId: String,
    val name: String,
    /** 可选分身套装分组名（例如三 Agent 套装克隆生成的「工作套装」）。 */
    val groupName: String = "",
    val description: String = "",
    /** 可选徽章强调色（ARGB hex，空则继承基础引擎默认色）。 */
    val badgeColorHex: String = "",
    /** 默认绑定的 Linux 环境 ID（默认 "default"，新建会话时可临时自由切换）。 */
    val defaultLinuxEnvId: String = DEFAULT_LINUX_ENV_ID,
    val defaultCwd: String = DEFAULT_WORKSPACE,
    /** 独立服务商绑定：null 继承分身默认/官方，"" 强制官方，其他为 CustomProvider.id 或 RoutingGroup.id。 */
    val providerId: String? = null,
    val model: String? = null,
    val effort: String? = null,
    /** 可选绑定的账号池槽位 ID，空则使用分身目录内独立登录凭据。 */
    val accountSlot: String? = null,
    /** 独立权限策略（Codex: on-request/untrusted/never；Claude: default/acceptEdits/plan/auto/bypassPermissions；Agy: default/autoEdit/yolo）。 */
    val permissionMode: String = "",
    /** 附加系统提示词前缀（自动注入该分身的会话上下文，不影响基准三 Agent）。 */
    val systemPromptPrefix: String = "",
    val extraEnv: Map<String, String> = emptyMap(),
    val extraCliArgs: List<String> = emptyList(),
    val cloneSourceId: String = baseEngineId,
    val cloneOptions: AgentProfileCloneOptions = AgentProfileCloneOptions(),
    val createdAt: Long = System.currentTimeMillis(),
) {
    val isBase: Boolean get() = id in BASE_AGENT_IDS

    fun guestProfileRoot(): String = "/opt/solbraid-profiles/$id"
    fun guestCodexHome(): String = "${guestProfileRoot()}/codex"
    fun guestClaudeConfigDir(): String = "${guestProfileRoot()}/claude"
    fun guestGeminiDir(): String = "${guestProfileRoot()}/gemini"
    fun guestPiAgentDir(): String = "${guestProfileRoot()}/pi"
    fun guestXdgConfigHome(): String = "${guestProfileRoot()}/xdg-config"
    fun guestVirtualHome(): String = "${guestProfileRoot()}/home"

    fun normalized(): AgentProfile {
        val cleanBase = baseEngineId.trim().lowercase().takeIf { it in BASE_AGENT_IDS } ?: "claude"
        val cleanId = sanitizeProfileId(id)
        val cleanEnv = linkedMapOf<String, String>()
        for ((k, v) in extraEnv) {
            val kk = k.trim()
            if (kk.isNotEmpty() && kk.length <= 128 && '\u0000' !in kk && '\u0000' !in v) {
                cleanEnv[kk] = v.take(4096)
            }
        }
        return copy(
            id = cleanId,
            baseEngineId = cleanBase,
            name = name.trim().ifEmpty { "${baseEngineLabel(cleanBase)} 克隆" }.take(64),
            groupName = groupName.trim().take(48),
            description = description.trim().take(200),
            badgeColorHex = badgeColorHex.trim().take(12),
            defaultLinuxEnvId = defaultLinuxEnvId.trim().ifEmpty { DEFAULT_LINUX_ENV_ID },
            defaultCwd = defaultCwd.trim().ifEmpty { DEFAULT_WORKSPACE },
            providerId = providerId?.trim(),
            model = model?.trim()?.takeIf { it.isNotEmpty() },
            effort = effort?.trim()?.takeIf { it.isNotEmpty() },
            accountSlot = accountSlot?.trim()?.takeIf { it.isNotEmpty() },
            permissionMode = permissionMode.trim().take(32),
            systemPromptPrefix = systemPromptPrefix.take(16_000),
            extraEnv = cleanEnv,
            extraCliArgs = extraCliArgs.map { it.trim() }.filter { it.isNotEmpty() && '\u0000' !in it }.take(32),
            cloneSourceId = cloneSourceId.trim().ifEmpty { cleanBase },
        )
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("baseEngineId", baseEngineId)
        put("name", name)
        put("groupName", groupName)
        put("description", description)
        put("badgeColorHex", badgeColorHex)
        put("defaultLinuxEnvId", defaultLinuxEnvId)
        put("defaultCwd", defaultCwd)
        if (providerId != null) put("providerId", providerId)
        if (model != null) put("model", model)
        if (effort != null) put("effort", effort)
        if (accountSlot != null) put("accountSlot", accountSlot)
        put("permissionMode", permissionMode)
        put("systemPromptPrefix", systemPromptPrefix)
        put("extraEnv", JSONObject().apply { extraEnv.forEach { (k, v) -> put(k, v) } })
        put("extraCliArgs", JSONArray().apply { extraCliArgs.forEach { put(it) } })
        put("cloneSourceId", cloneSourceId)
        put("cloneOptions", cloneOptions.toJson())
        put("createdAt", createdAt)
    }

    companion object {
        fun newProfileId(baseEngineId: String): String {
            val prefix = when (baseEngineId.lowercase()) {
                "codex" -> "cx"
                "claude" -> "cc"
                "pi" -> "pi"
                else -> "ag"
            }
            val rand = UUID.randomUUID().toString().replace("-", "").take(8)
            return "${prefix}_$rand"
        }

        fun sanitizeProfileId(raw: String): String {
            val cleaned = raw.trim().lowercase().replace(Regex("[^a-z0-9_-]"), "_").take(32)
            return if (cleaned.isNotEmpty() && cleaned !in BASE_AGENT_IDS && SAFE_PROFILE_ID_RE.matches(cleaned)) cleaned
            else "cl_${UUID.randomUUID().toString().replace("-", "").take(8)}"
        }

        fun baseEngineLabel(baseId: String): String = when (baseId.lowercase()) {
            "codex" -> "Codex"
            "claude" -> "Claude Code"
            "antigravity" -> "Antigravity"
            "pi" -> "Pi"
            else -> baseId
        }

        fun fromJson(obj: JSONObject?): AgentProfile? {
            if (obj == null) return null
            val id = obj.optString("id").trim()
            if (id.isEmpty() || id in BASE_AGENT_IDS) return null
            val envObj = obj.optJSONObject("extraEnv")
            val envMap = linkedMapOf<String, String>()
            envObj?.keys()?.forEach { k -> envMap[k] = envObj.optString(k) }
            val argsArr = obj.optJSONArray("extraCliArgs")
            val args = buildList {
                if (argsArr != null) {
                    for (i in 0 until argsArr.length()) {
                        argsArr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(::add)
                    }
                }
            }
            return AgentProfile(
                id = id,
                baseEngineId = obj.optString("baseEngineId", "claude"),
                name = obj.optString("name"),
                groupName = obj.optString("groupName"),
                description = obj.optString("description"),
                badgeColorHex = obj.optString("badgeColorHex"),
                defaultLinuxEnvId = obj.optString("defaultLinuxEnvId", DEFAULT_LINUX_ENV_ID),
                defaultCwd = obj.optString("defaultCwd", DEFAULT_WORKSPACE),
                providerId = if (obj.has("providerId") && !obj.isNull("providerId")) obj.optString("providerId") else null,
                model = obj.optString("model").takeIf { it.isNotEmpty() },
                effort = obj.optString("effort").takeIf { it.isNotEmpty() },
                accountSlot = obj.optString("accountSlot").takeIf { it.isNotEmpty() },
                permissionMode = obj.optString("permissionMode"),
                systemPromptPrefix = obj.optString("systemPromptPrefix"),
                extraEnv = envMap,
                extraCliArgs = args,
                cloneSourceId = obj.optString("cloneSourceId", obj.optString("baseEngineId", "claude")),
                cloneOptions = AgentProfileCloneOptions.fromJson(obj.optJSONObject("cloneOptions")),
                createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
            ).normalized()
        }
    }
}

enum class SessionCopyMode(val id: String, val label: String, val description: String) {
    NATIVE_FIDELITY("native", "原生保真", "复制引擎原生记录并重写会话 ID 与工作路径，完整保留工具调用轨迹"),
    CONTEXT_BRIDGE("bridge", "上下文桥接", "提取结构化对话历史与图片附件注入新会话，兼容任意引擎、发行版与账号"),
}

@Immutable
data class SessionCopyRequest(
    val sourceEngineId: String,
    val sourceSessionId: String,
    val sourceLinuxEnvId: String = DEFAULT_LINUX_ENV_ID,
    val targetProfileId: String,
    val targetBaseEngineId: String,
    val targetLinuxEnvId: String = DEFAULT_LINUX_ENV_ID,
    val targetCwd: String = DEFAULT_WORKSPACE,
    val mode: SessionCopyMode = SessionCopyMode.NATIVE_FIDELITY,
    val includeImages: Boolean = true,
    val targetTitle: String = "",
    val targetProviderId: String? = null,
    val targetModel: String? = null,
)
