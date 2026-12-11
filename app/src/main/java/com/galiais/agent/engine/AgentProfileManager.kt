package com.galiais.agent.engine

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal suspend fun <T> materializeSessionBridge(
    prompt: String,
    create: suspend () -> T,
    deliver: suspend (T, String) -> Unit,
    verify: suspend (T) -> Unit,
): T {
    require(prompt.isNotBlank()) { "源会话没有可迁移的对话上下文" }
    val target = create()
    deliver(target, prompt)
    verify(target)
    return target
}

/**
 * 克隆 Agent 管理器与跨环境会话复制引擎：
 * - 基础三 Agent（codex / claude / antigravity）永久只读保护，任何克隆编辑或删除绝不污染基础层；
 * - 物理存储锚定在 Android `filesDir/ap/<profileId>/`，跨所有 Linux 发行版通用且支持彻底零残留清理；
 * - 策略 1 跨环境会话复制：同引擎原生保真复制 + 跨引擎/跨发行版通用上下文桥接。
 */
class AgentProfileManager(
    private val app: Application,
    private val runtime: RuntimeClient,
    private val settings: AppSettings,
    private val conversations: ConversationRepository,
) {
    private val profilesHostRoot = File(app.filesDir, "ap")

    fun hostDirFor(profileId: String): File = File(profilesHostRoot, profileId)

    /** 克隆单个 Agent（以默认基础层或另一个已有克隆为模板，按 6 个维度精细勾选复制范围）。 */
    suspend fun createClone(
        baseEngineId: String,
        name: String,
        groupName: String = "",
        sourceProfileId: String? = null,
        options: AgentProfileCloneOptions = AgentProfileCloneOptions(),
        defaultLinuxEnvId: String = DEFAULT_LINUX_ENV_ID,
        defaultCwd: String = "",
        badgeColorHex: String = "#4F46E5",
        iconEmoji: String = "",
    ): AgentProfile {
        val base = baseEngineId.trim().lowercase()
        require(base in setOf("codex", "claude", "antigravity", "pi")) { "仅支持基于 Codex、Claude Code、Antigravity 或 Pi 创建克隆" }
        val profileId = AgentProfile.newProfileId(base)
        val sourceProfile = sourceProfileId?.let { id -> settings.state.value.agentProfiles.firstOrNull { it.id == id } }
        val currentSettings = settings.state.value
        val inheritedProvider = if (options.copyProviderRouting) {
            sourceProfile?.providerId ?: currentSettings.defaultProviderIdFor(EngineKind.of(base))
        } else null
        val inheritedModel = if (options.copyProviderRouting) {
            sourceProfile?.model ?: currentSettings.defaultModelFor(EngineKind.of(base))
        } else null
        val inheritedEffort = if (options.copyProviderRouting) {
            sourceProfile?.effort ?: when (base) {
                "codex" -> currentSettings.codexEffort
                "claude" -> currentSettings.claudeEffort
                else -> currentSettings.antigravityEffort
            }
        } else null

        val profile = AgentProfile(
            id = profileId,
            baseEngineId = base,
            name = (if (iconEmoji.isNotBlank()) "$iconEmoji " else "") + name.ifBlank { "${baseLabel(base)} 克隆" },
            groupName = groupName.trim(),
            badgeColorHex = badgeColorHex,
            defaultLinuxEnvId = defaultLinuxEnvId.ifBlank { DEFAULT_LINUX_ENV_ID },
            defaultCwd = defaultCwd.trim().ifBlank { DEFAULT_WORKSPACE },
            providerId = inheritedProvider,
            model = inheritedModel,
            effort = inheritedEffort,
            permissionMode = sourceProfile?.permissionMode.orEmpty(),
            accountSlot = if (options.copyAuth) sourceProfile?.accountSlot else null,
            systemPromptPrefix = if (options.copySystemPrompt) sourceProfile?.systemPromptPrefix.orEmpty() else "",
            extraEnv = if (options.copyEnvVars) sourceProfile?.extraEnv.orEmpty() else emptyMap(),
            extraCliArgs = sourceProfile?.extraCliArgs.orEmpty(),
            cloneSourceId = sourceProfileId ?: base,
            cloneOptions = options,
            createdAt = System.currentTimeMillis(),
        ).normalized()

        withContext(Dispatchers.IO) { hostDirFor(profile.id).mkdirs() }
        if (runtime.hubAvailable) {
            runtime.hubRequest("profiles/clone", jsonOf(
                "profileId" to profile.id,
                "baseEngineId" to profile.baseEngineId,
                "sourceProfileId" to sourceProfileId,
                "options" to options.toJson(),
            ), timeoutMs = 60_000)
        }
        settings.saveAgentProfile(profile)
        syncCatalogAndHub()
        conversations.notify("已创建克隆 Agent：${profile.name}")
        return profile
    }

    /** 一键克隆完整三 Agent 套装（同时生成独立的 Codex + Claude Code + Antigravity 分身并归入同一分组）。 */
    suspend fun createSuiteClone(
        groupName: String,
        options: AgentProfileCloneOptions = AgentProfileCloneOptions(),
        defaultLinuxEnvId: String = DEFAULT_LINUX_ENV_ID,
        defaultCwd: String = "",
        badgeColorHex: String = "#0EA5E9",
    ): List<AgentProfile> {
        val group = groupName.trim().ifBlank { "独立工作区" }
        val specs = listOf(
            "codex" to "$group · Codex",
            "claude" to "$group · Claude",
            "antigravity" to "$group · Antigravity",
        )
        val created = mutableListOf<AgentProfile>()
        for ((base, title) in specs) {
            created += createClone(
                baseEngineId = base,
                name = title,
                groupName = group,
                options = options,
                defaultLinuxEnvId = defaultLinuxEnvId,
                defaultCwd = defaultCwd,
                badgeColorHex = badgeColorHex,
            )
        }
        return created
    }

    suspend fun updateProfile(profile: AgentProfile): AgentProfile {
        val normalized = profile.normalized()
        settings.saveAgentProfile(normalized)
        syncCatalogAndHub()
        return normalized
    }

    /**
     * 彻底零残留删除克隆 Agent：
     * 1. 停止独立 mux 通道与 hub 驱动；
     * 2. 删除宿主 `filesDir/ap/<profileId>/`（连带容器内 `/opt/solbraid-profiles/<profileId>` 全部消失）；
     * 3. 清理 Android 侧快照缓存、图片清单、执行计划与 SharedPreferences；
     * 4. 绝不触碰基础三 Agent 的任何文件或配置。
     */
    suspend fun deleteProfile(profileId: String) {
        require(AgentCatalog.isClonedProfile(profileId)) { "内置基准 Agent 受保护，不允许删除" }
        val target = settings.state.value.agentProfiles.firstOrNull { it.id == profileId }
        runtime.stopProfileConnection(profileId, stopDaemon = true)
        if (runtime.hubAvailable) {
            runCatching {
                runtime.hubRequest("profiles/delete", jsonOf("profileId" to profileId), timeoutMs = 30_000)
            }
        }
        withContext(Dispatchers.IO) {
            hostDirFor(profileId).deleteRecursively()
        }
        conversations.purgeEngineLocalCaches(profileId)
        settings.deleteAgentProfile(profileId)
        syncCatalogAndHub()
        conversations.notify("已删除克隆 ${target?.name ?: profileId}")
    }

    /** 读取克隆体独立配置文件（如 config.toml / AGENTS.md / settings.json / CLAUDE.md / mcp_config.json / GEMINI.md）。 */
    suspend fun readConfigFile(profileId: String, relPath: String): String {
        require(AgentCatalog.isClonedProfile(profileId)) { "请仅通过克隆编辑器修改克隆配置文件" }
        val base = AgentCatalog.baseEngineOf(profileId)
        if (runtime.hubAvailable) {
            val res = runtime.hubRequest("profiles/readFile", jsonOf(
                "profileId" to profileId, "baseEngineId" to base, "relPath" to relPath,
            ), timeoutMs = 15_000)
            return res.optString("content", "")
        }
        return withContext(Dispatchers.IO) {
            val f = File(hostDirFor(profileId), relPath)
            if (f.isFile) f.readText(Charsets.UTF_8) else ""
        }
    }

    /** 写入克隆体独立配置文件（严格限定在 `filesDir/ap/<profileId>/` 内，绝不触碰基础三 Agent）。 */
    suspend fun writeConfigFile(profileId: String, relPath: String, content: String) {
        require(AgentCatalog.isClonedProfile(profileId)) { "请仅通过克隆编辑器修改克隆配置文件" }
        val base = AgentCatalog.baseEngineOf(profileId)
        if (runtime.hubAvailable) {
            runtime.hubRequest("profiles/writeFile", jsonOf(
                "profileId" to profileId, "baseEngineId" to base, "relPath" to relPath, "content" to content,
            ), timeoutMs = 15_000)
        } else {
            withContext(Dispatchers.IO) {
                val root = hostDirFor(profileId).canonicalFile
                val target = File(root, relPath).canonicalFile
                require(target.path.startsWith(root.path + File.separator)) { "配置文件路径越界" }
                target.parentFile?.mkdirs()
                target.writeText(content, Charsets.UTF_8)
            }
        }
    }

    /** 将该克隆体独立的 MCP / Rules / Skills / Hooks 配置同步到克隆专属目录。 */
    suspend fun syncProfileExtensions(profileId: String, extensionsObj: JSONObject) {
        require(AgentCatalog.isClonedProfile(profileId)) { "无效的克隆体 ID" }
        settings.setProfileExtensionsRegistryJson(profileId, extensionsObj.toString())
        if (runtime.hubAvailable) {
            runtime.hubRequest("profiles/syncExtensions", jsonOf(
                "profileId" to profileId,
                "baseEngineId" to AgentCatalog.baseEngineOf(profileId),
                "extensions" to extensionsObj,
            ), timeoutMs = 30_000)
        }
    }

    /**
     * 策略 1：跨克隆 / 跨引擎 / 跨 Linux 发行版会话复制（绝不修改源会话）。
     * - 同引擎原生模式：直接复制原生会话存储并重写 sessionId 与目标 cwd；
     * - 通用上下文桥接模式：跨 Codex / Claude / Antigravity 与任意发行版无缝延续完整对话上下文。
     */
    suspend fun copySession(request: SessionCopyRequest): ConversationKey {
        check(runtime.hubAvailable) { "请先启动运行环境后再复制会话" }
        val sourceKey = ConversationKey(EngineKind.of(request.sourceEngineId), request.sourceSessionId)
        val srcEngineId = request.sourceEngineId
        val srcBase = AgentCatalog.baseEngineOf(srcEngineId)
        val dstEngineId = request.targetProfileId
        val dstBase = request.targetBaseEngineId.ifBlank { AgentCatalog.baseEngineOf(dstEngineId) }
        val mode = if (request.mode == SessionCopyMode.NATIVE_FIDELITY && srcBase == dstBase) "native" else "context_bridge"
        val res = runtime.hubRequest("profiles/copySession", jsonOf(
            "sourceEngineId" to srcEngineId,
            "sourceBaseEngineId" to srcBase,
            "sourceSessionId" to request.sourceSessionId,
            "targetEngineId" to dstEngineId,
            "targetBaseEngineId" to dstBase,
            "targetCwd" to request.targetCwd,
            "mode" to mode,
            "includeImages" to request.includeImages,
            "titlePrefix" to request.targetTitle,
        ), timeoutMs = 60_000)
        val targetEngine = EngineKind.of(dstEngineId)
        val newKey = if (res.optString("actualMode", mode) == "context_bridge" && dstBase != "antigravity") {
            val adapter = conversations.adapter(targetEngine)
            materializeSessionBridge(
                prompt = res.optString("bridgePrompt").trim(),
                create = {
                    conversations.create(targetEngine, request.targetCwd, CreateOptions(
                        providerId = request.targetProviderId,
                        model = request.targetModel,
                    )).also { settings.setConversationLinuxEnvId(it.route, request.targetLinuxEnvId) }
                },
                deliver = { key, prompt -> adapter.send(key, prompt) },
                verify = { key -> adapter.load(key) },
            )
        } else {
            check(res.optBoolean("ok")) { "目标会话未创建" }
            val id = res.optString("newSessionId").ifBlank { error("会话复制未返回新会话 ID") }
            ConversationKey(targetEngine, id).also {
                settings.setConversationLinuxEnvId(it.route, request.targetLinuxEnvId)
            }
        }
        if (request.includeImages) {
            val srcState = conversations.state(sourceKey)
            val msgIds = srcState?.items?.filterIsInstance<TimelineItem.UserMessage>()?.map { it.id }.orEmpty()
            if (msgIds.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    conversations.messageImages.copyConversationImages(sourceKey, newKey, msgIds)
                }
            }
        }
        conversations.refresh().join()
        conversations.notify("已复制会话至 ${targetEngine.label}")
        return newKey
    }

    private fun syncCatalogAndHub() {
        AgentCatalog.setClonedProfiles(settings.state.value.agentProfiles)
        if (runtime.hubAvailable) conversations.syncAgentsToHub()
    }

    private fun baseLabel(base: String): String = when (base) {
        "codex" -> "Codex"
        "claude" -> "Claude Code"
        else -> "Antigravity"
    }
}
