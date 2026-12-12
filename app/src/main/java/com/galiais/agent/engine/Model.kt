package com.galiais.agent.engine

import androidx.compose.runtime.Immutable

import org.json.JSONObject

@androidx.compose.runtime.Immutable
data class ConversationKey(val engine: EngineKind, val id: String) {
    val route: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        "${engine.id}/${java.net.URLEncoder.encode(id, "UTF-8").replace("+", "%20")}"
    }

    /** 完整唯一会话链接，例如 `solbraid://session/antigravity/<id>`（兼容旧链接与完整引用）。 */
    val sessionLink: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        "solbraid://session/$route"
    }

    /** 简短会话 ID（标准 UUID 取前 8 位，其余保留原 ID）。 */
    val shortId: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (UUID_RE.matches(id)) id.substring(0, 8).lowercase() else id
    }

    /** 精简会话短链，例如 `sb://s/agy/df39370c`（较完整链接缩短约 70%，跨会话读取与点击跳转均原生兼容）。 */
    val shortSessionLink: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val shortEng = ENGINE_TO_SHORT[engine.id.lowercase()] ?: engine.id.lowercase()
        val encodedShortId = if (UUID_RE.matches(id)) shortId
        else java.net.URLEncoder.encode(id, "UTF-8").replace("+", "%20")
        "sb://s/$shortEng/$encodedShortId"
    }

    /** 用于消息内嵌芯片的紧凑可读标签，例如 `Antigravity #df39370c` 或 `测试 · #df39370c`。 */
    fun sessionBadgeLabel(title: String? = null): String {
        val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() && !it.equals(id, true) }
        val shortTag = "#${shortId.take(12)}"
        return if (cleanTitle != null) {
            val clipped = if (cleanTitle.length > 18) cleanTitle.take(17) + "…" else cleanTitle
            "$clipped · $shortTag"
        } else {
            "${engine.label} $shortTag"
        }
    }

    companion object {
        private val UUID_RE = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
        private val ENGINE_TO_SHORT = mapOf("antigravity" to "agy", "claude" to "cc", "codex" to "cx", "pi" to "pi")
        private val SHORT_TO_ENGINE = mapOf("agy" to "antigravity", "cc" to "claude", "cx" to "codex", "pi" to "pi")

        val SESSION_LINK_RE = Regex(
            """(?:solbraid://session|sb://s)/([a-zA-Z0-9_-]{1,48})/([^\s\]\)"'<>`「」『』【】（）《》，。；：！？、]+)""",
            RegexOption.IGNORE_CASE,
        )
        private val LEADING_WRAP_RE = Regex("""^["'`(<\[「『【（《]+""")
        private val TRAILING_WRAP_PUNCT_RE = Regex("""["'`>\])」』】）》.,;:!?，。；：！？、]+$""")

        fun decodeRouteId(raw: String): String =
            runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)

        fun normalizeEngineId(raw: String): String {
            val lower = raw.trim().lowercase()
            return SHORT_TO_ENGINE[lower] ?: lower
        }

        fun parseSessionLink(raw: String?): ConversationKey? {
            val cleaned = raw?.trim()
                ?.replace(LEADING_WRAP_RE, "")
                ?.replace(TRAILING_WRAP_PUNCT_RE, "")
                ?.trim()
                .orEmpty()
            if (cleaned.isEmpty()) return null
            val match = SESSION_LINK_RE.matchEntire(cleaned) ?: return null
            val engineId = normalizeEngineId(match.groupValues[1])
            val decodedId = decodeRouteId(match.groupValues[2]).trim()
            if (decodedId.isEmpty() || decodedId.length > 256 ||
                decodedId.contains("..") || decodedId.contains('/') ||
                decodedId.contains('\\') || decodedId.contains('\u0000')
            ) {
                return null
            }
            return ConversationKey(EngineKind.of(engineId), decodedId)
        }

        fun extractSessionLinks(text: String?): List<ConversationKey> {
            if (text.isNullOrBlank()) return emptyList()
            val seen = LinkedHashSet<ConversationKey>()
            for (match in SESSION_LINK_RE.findAll(text)) {
                parseSessionLink(match.value)?.let(seen::add)
            }
            return seen.toList()
        }

        /** 移除文本中裸露的会话链接，保留用户主体文案，便于在气泡下方以精简芯片展示引用。 */
        fun stripSessionLinksForDisplay(text: String): String =
            SESSION_LINK_RE.replace(text, "")
                .replace(Regex("[ \\t]{2,}"), " ")
                .replace(Regex("\\n{3,}"), "\n\n")
                .trim()
    }
}

@androidx.compose.runtime.Immutable
enum class ConversationParentKind(val wire: String) {
    DELEGATION("delegation"),
    SUBAGENT("subagent"),
    FORK("fork");

    companion object {
        fun fromWire(raw: String?): ConversationParentKind? = when (raw?.trim()?.lowercase()) {
            "delegation" -> DELEGATION
            "subagent" -> SUBAGENT
            "fork" -> FORK
            else -> null
        }
    }
}

@androidx.compose.runtime.Immutable
data class ConversationSummary(
    val key: ConversationKey,
    val title: String,
    val preview: String,
    val cwd: String?,
    val updatedAt: Long,
    val running: Boolean = false,
    val parent: ConversationKey? = null,
    val parentKind: ConversationParentKind? = null,
    val archived: Boolean = false,
    val tag: String? = null,
    val gitBranch: String? = null,
) {
    /**
     * 解析会话的父子关系语义（区分“子代理委派”与“用户分支”）：
     * - 显式记录 `parentKind` 时以权威字段为准；
     * - 旧数据未写 `parentKind` 时，跨引擎父会话或「子代理：」标题归类为委派子代理，其余同引擎默认视为会话分支。
     */
    fun resolvedParentKind(): ConversationParentKind? {
        val p = parent ?: return null
        parentKind?.let { return it }
        if (p.engine != key.engine) return ConversationParentKind.DELEGATION
        if (title.startsWith("子代理：")) return ConversationParentKind.DELEGATION
        if (title.endsWith("（分支）") || title == "分支会话") return ConversationParentKind.FORK
        return ConversationParentKind.FORK
    }
}

enum class ItemStatus { RUNNING, COMPLETED, FAILED, DECLINED }

@androidx.compose.runtime.Immutable
data class FileDiff(val path: String, val kind: String, val diff: String)

@androidx.compose.runtime.Immutable
data class ImageAttachment(
    val id: String,
    val name: String,
    val mimeType: String,
    val base64: String,
    val bytes: Int,
)

@androidx.compose.runtime.Immutable
data class UnsentMessage(val id: String, val text: String, val attachments: List<ImageAttachment>)

@androidx.compose.runtime.Immutable
data class TokenUsage(
    val totalTokens: Long,
    val inputTokens: Long,
    val cachedInputTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    val outputTokens: Long = 0,
    val reasoningTokens: Long = 0,
    val contextWindow: Long? = null,
    val sessionTotalTokens: Long? = null,
) {
    val uncachedInputTokens: Long get() = (inputTokens - cachedInputTokens - cacheWriteTokens).coerceAtLeast(0L)

    fun cacheHitPercent(): Double? {
        if (inputTokens <= 0L) return null
        return ((cachedInputTokens.toDouble() / inputTokens.toDouble()) * 100.0).coerceIn(0.0, 100.0)
    }

    fun ratio(): Float? {
        val win = contextWindow?.takeIf { it > 0 } ?: return null
        return (totalTokens.toFloat() / win.toFloat()).coerceIn(0f, 1f)
    }

    fun compactLabel(): String {
        fun fmt(n: Long): String = when {
            n >= 1_000_000 -> "%.2fM".format(n / 1_000_000.0)
            n >= 1_000 -> "%.1fk".format(n / 1_000.0)
            else -> n.toString()
        }
        val win = contextWindow?.takeIf { it > 0 }
        return if (win != null) {
            val pct = kotlin.math.round((totalTokens.toDouble() / win) * 100.0).toInt().coerceIn(0, 100)
            "${fmt(totalTokens)} / ${fmt(win)} · $pct%"
        } else {
            "${fmt(totalTokens)} tok"
        }
    }
}

/** 根据模型 ID 推断默认上下文窗口大小（仅在 CLI 未显式返回权威窗口大小或自定义服务商场景下作为兜底）。 */
fun inferModelContextWindow(model: String?): Long? {
    val m = model?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    return when {
        m.contains("[1m]") || m.contains("1m-context") -> 1_000_000L
        m.startsWith("gemini") || m.contains("gemini-") -> 1_048_576L
        m.startsWith("gpt-4.1") -> 1_047_576L
        m.startsWith("gpt-6.2-sol") || m.startsWith("gpt-6.1-sol") || m.startsWith("gpt-6.1-terra") -> 500_000L
        m.startsWith("gpt-daybreak-red") -> 372_000L
        m.startsWith("gpt-6") || m.startsWith("gpt-5") || m.contains("codex") || m.startsWith("gpt-daybreak") -> 272_000L
        m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4") -> 200_000L
        m.startsWith("claude") || m.contains("claude-") || m in setOf("sonnet", "opus", "haiku", "fable") -> 200_000L
        m.contains("qwen3") || m.contains("qwen-3") -> 262_144L
        m.contains("kimi") || m.contains("moonshot") -> 256_000L
        m.contains("grok-4") || m.contains("grok-3") -> 256_000L
        m.contains("doubao") -> 256_000L
        m.contains("glm-5") || m.contains("minimax") -> 200_000L
        m.contains("deepseek") || m.contains("glm-4") || m.contains("gpt-4") || m.contains("gpt-oss") || m.contains("qwen") -> 128_000L
        else -> null
    }
}

@Immutable
data class PlanStep(
    val step: String,
    val status: String,
    val id: String? = null,
    val activeForm: String? = null,
    val priority: String? = null,
)

/** Final execution progress retained with its originating turn. */
@Immutable
data class ExecutionPlanOutput(val steps: List<PlanStep>, val explanation: String? = null)

/** 步骤清单统计：将 completed 与 skipped 统一计为终态 settled，防止含跳过步骤时进度卡死。 */
@Immutable
data class PlanStepStats(
    val total: Int,
    val completed: Int,
    val inProgress: Int,
    val skipped: Int,
    val failed: Int,
    val pending: Int,
) {
    val settled: Int get() = completed + skipped
    val allSettled: Boolean get() = total > 0 && settled == total && failed == 0 && inProgress == 0
    val progress: Float get() = if (total > 0) (settled.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
}

fun List<PlanStep>.computeStats(): PlanStepStats {
    var completed = 0
    var inProgress = 0
    var skipped = 0
    var failed = 0
    var pending = 0
    for (item in this) {
        when (normalizePlanStepStatus(item.status)) {
            "completed" -> completed++
            "in_progress" -> inProgress++
            "skipped" -> skipped++
            "failed" -> failed++
            else -> pending++
        }
    }
    return PlanStepStats(size, completed, inProgress, skipped, failed, pending)
}

/** 解析选项中的 `(Recommended)` / `（推荐）` 标记：返回展示用干净文案与是否推荐。 */
private val RECOMMENDED_TAG_RE = Regex("""\s*(?:\(Recommended\)|\(推荐\)|（推荐）|\[推荐\]|\[Recommended\])\s*""", RegexOption.IGNORE_CASE)
fun parseRecommendedLabel(raw: String): Pair<String, Boolean> {
    val isRec = RECOMMENDED_TAG_RE.containsMatchIn(raw)
    val clean = raw.replace(RECOMMENDED_TAG_RE, " ").trim().ifBlank { raw.trim() }
    return clean to isRec
}

/** 统一归一化三引擎（Codex / Claude / Antigravity ACP）的步骤状态值。 */
fun normalizePlanStepStatus(raw: String?): String = when (raw?.trim()?.lowercase()?.replace('-', '_')?.replace(' ', '_')) {
    "done", "completed", "complete", "finished", "success" -> "completed"
    "in_progress", "inprogress", "running", "active", "working", "started" -> "in_progress"
    "failed", "error", "blocked" -> "failed"
    "skipped", "cancelled", "canceled", "deleted" -> "skipped"
    else -> "pending"
}

/** 从计划 Markdown 或文件名提取简洁标题。 */
fun extractPlanTitle(markdown: String, fallbackPath: String? = null): String {
    val heading = markdown.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.startsWith("#") && it.trimStart('#').isNotBlank() }
        ?.trimStart('#')?.trim()?.take(48)
    if (!heading.isNullOrBlank()) return heading
    val baseName = fallbackPath?.substringAfterLast('/')?.removeSuffix(".md")?.trim()
    return when (baseName?.lowercase()) {
        "implementation_plan" -> "实施计划"
        "task" -> "任务清单"
        "walkthrough" -> "实施总结"
        null, "" -> "执行计划"
        else -> baseName.take(40)
    }
}

@Immutable
data class SlashCommand(
    val name: String,
    val description: String,
    val localAction: String? = null,
    val argumentHint: String = "",
    val aliases: List<String> = emptyList(),
    val builtin: Boolean = false,
)

data class McpServerSummary(
    val name: String,
    val status: String,
    val toolCount: Int,
    val origin: String? = null,
    val scope: String? = null,
    val error: String? = null,
    val enabled: Boolean = status != "disabled",
)

@Immutable
data class SkillSummary(
    val name: String,
    val description: String,
    val path: String? = null,
    val enabled: Boolean = true,
    val scope: String = "",
    val pluginId: String? = null,
)

@Immutable
data class ClaudeAgentSummary(val name: String, val description: String, val model: String? = null)

data class ExperimentalFeatureItem(
    val name: String,
    val displayName: String,
    val description: String,
    val enabled: Boolean,
    val stage: String = "",
)

@Immutable
data class RateLimitSummary(
    val label: String,
    val usedPercent: Int,
    val resetsAt: String? = null,
    val usedPercentPrecise: Double? = null,
) {
    fun formattedPercent(): String {
        val p = usedPercentPrecise
        return if (p != null && !p.isNaN()) {
            val clamped = p.coerceIn(0.0, 100.0)
            val rounded = kotlin.math.round(clamped)
            if (kotlin.math.abs(clamped - rounded) < 0.05) {
                "${rounded.toInt()}%"
            } else {
                String.format(java.util.Locale.ROOT, "%.1f%%", clamped)
            }
        } else {
            "${usedPercent.coerceIn(0, 100)}%"
        }
    }

    fun progressFraction(): Float =
        ((usedPercentPrecise ?: usedPercent.toDouble()) / 100.0).toFloat().coerceIn(0f, 1f)
}

/** 三端统一的 `/usage` 实时配额与会话用量报告。 */
@Immutable
data class EngineUsageReport(
    val engine: EngineKind,
    val planLabel: String? = null,
    val accountLabel: String? = null,
    val rateLimitsAvailable: Boolean = false,
    val ordinaryUsageAllowed: Boolean? = null,
    val windows: List<RateLimitSummary> = emptyList(),
    val sessionCostUsd: Double? = null,
    val sessionTokens: Long? = null,
    val linesAdded: Int = 0,
    val linesRemoved: Int = 0,
    val apiDurationMs: Long = 0L,
    val totalDurationMs: Long = 0L,
    val modelBreakdown: List<Pair<String, String>> = emptyList(),
    val note: String? = null,
    val tuiHint: String? = null,
    val g1PromptCredits: Double? = null,
    val g1FlowCredits: Double? = null,
    val g1FlexCredits: Double? = null,
    val g1TopUpStatus: String? = null,
    val rateLimitResetCreditCount: Int = 0,
    val spendControlReached: Boolean = false,
    val creditsSummary: String? = null,
)

/** `/context` 单分类上下文占用条目。 */
@Immutable
data class ContextCategoryRow(
    val id: String,
    val name: String,
    val tokens: Long,
    val kind: String, // used | free | buffer | deferred
    val colorHex: String? = null,
)

/** `/context` 网格色块单元（对应 Claude Code 原生 `gridRows`）。 */
@Immutable
data class ContextGridCell(
    val categoryId: String,
    val colorHex: String? = null,
    val kind: String = "used",
)

/** 三端统一的 `/context` 上下文窗口精细拆解。 */
@Immutable
data class ContextUsageBreakdown(
    val engine: EngineKind,
    val model: String? = null,
    val totalTokens: Long,
    val maxTokens: Long,
    val percentage: Double,
    val categories: List<ContextCategoryRow> = emptyList(),
    val gridRows: List<List<ContextGridCell>> = emptyList(),
    val memoryFiles: List<Triple<String, String, Long>> = emptyList(), // path, type, tokens
    val mcpTools: List<Triple<String, String, Long>> = emptyList(),    // serverName, toolName, tokens
    val note: String? = null,
)

/** Codex Guardian 自动审校拦截记录（支持一键单次放行）。 */
@androidx.compose.runtime.Immutable
data class GuardianDeniedAction(
    val reviewId: String,
    val summary: String,
    val riskLevel: String? = null,
    val rationale: String? = null,
    val eventJson: String? = null,
)

/** 三端统一的 `/doctor` 运行环境与协议健康体检报告。 */
@Immutable
data class EngineDiagnosticsReport(
    val engine: EngineKind,
    val ok: Boolean,
    val version: String? = null,
    val summary: String,
    val metrics: List<Pair<String, String>> = emptyList(),
    val rawOutput: String = "",
)

/** Codex 原生线程消息队列项（thread/queue）。 */
@androidx.compose.runtime.Immutable
data class QueuedSubmission(
    val id: String,
    val text: String,
    val editable: Boolean,
)

/** Codex 后台终端 / Claude 后台任务统一模型。 */
@Immutable
data class BackgroundTaskEntry(
    val id: String,
    val label: String,
    val command: String = "",
    val status: String = "running",
    val cwd: String? = null,
)

/** Codex 协作模式选项（`collaborationMode/list`）。 */
@Immutable
data class CollaborationModeItem(
    val id: String,
    val name: String,
    val description: String = "",
)

/** Codex 长期记忆状态与内容（`memory/status` + `thread/memory/read`）。 */
@Immutable
data class MemoryStatusSummary(
    val ready: Boolean,
    val consolidatedThreads: Int = 0,
    val mode: String? = null,
    val content: String = "",
)

/** Codex 多账号会话摘要（`accountSession/list`）。 */
@Immutable
data class CodexAccountSessionItem(
    val id: String,
    val label: String,
    val email: String? = null,
    val active: Boolean = false,
    val accountId: String? = null,
    val workspaceName: String? = null,
)

/** Codex Hook / 原生插件摘要。 */
@Immutable
data class CodexHookSummary(val name: String, val event: String, val command: String = "", val enabled: Boolean = true)
data class CodexPluginSummary(
    val id: String,
    val name: String,
    val description: String = "",
    val installed: Boolean = false,
    val enabled: Boolean = true,
    val version: String = "",
    val pluginName: String = name,
    val marketplaceName: String = "",
    val category: String = "",
    val marketplacePath: String? = null,
    val remoteMarketplaceName: String? = null,
)

@Immutable
data class CodexPluginDetail(
    val id: String,
    val name: String,
    val description: String = "",
    val skills: List<String> = emptyList(),
    val mcpServers: List<String> = emptyList(),
    val hooks: List<String> = emptyList(),
    val apps: List<String> = emptyList(),
)

@Immutable
data class CodexAppSummary(
    val id: String,
    val name: String,
    val description: String = "",
    val isAccessible: Boolean = false,
    val isEnabled: Boolean = true,
    val installUrl: String? = null,
)

@Immutable
data class PiSettingsSnapshot(
    val steeringMode: String = "one-at-a-time",
    val followUpMode: String = "one-at-a-time",
    val autoCompaction: Boolean = true,
    val autoRetry: Boolean = true,
    val codemode: String = "on",
    val cacheWarming: String = "idle",
    val enableSkillCommands: Boolean = true,
    val defaultThinkingLevel: String = "medium",
)

@Immutable
data class ToolOrchestrationSnapshot(
    val agentId: String = "",
    val baseEngineId: String = "",
    val supported: Boolean = false,
    val enabled: Boolean = false,
    val mode: String = "on",
    val inlineBudget: Int = 0,
    val autoEnable: Boolean = true,
    val evalJs: Boolean = true,
    val evalPy: Boolean = true,
    val evalToolsEnabled: Boolean = false,
    val mcpEvalNamespaces: Boolean = false,
)

@Immutable
data class PiAuthProviderEntry(
    val provider: String,
    val type: String = "api_key",
    val hasExpiry: Boolean = false,
    val expires: Long = 0L,
)

/** 统一跨 Agent 生态项（供 Codex / Claude Code / Antigravity / Pi 详情页共用）。 */
@Immutable
data class AgentEcosystemSkill(
    val id: String,
    val name: String,
    val description: String = "",
    val path: String = "",
    val dirPath: String = "",
    val source: String = "user", // managed | plugin | builtin | user | workspace
    val enabled: Boolean = true,
    val managedId: String? = null,
    val toggleable: Boolean = false,
)

@Immutable
data class AgentEcosystemMcp(
    val name: String,
    val transport: String = "stdio",
    val target: String = "",
    val enabled: Boolean = true,
    val exposure: String = "",
    val managedId: String? = null,
    val source: String = "native",
)

@Immutable
data class AgentEcosystemHook(
    val name: String,
    val event: String = "",
    val matcher: String = "*",
    val command: String = "",
    val enabled: Boolean = true,
    val source: String = "global",
)

@Immutable
data class ClaudeNativePlugin(
    val id: String,
    val name: String,
    val description: String = "",
    val version: String = "",
    val scope: String = "user",
    val category: String = "",
    val enabled: Boolean = true,
    val installed: Boolean = true,
    val builtin: Boolean = false,
    val marketplace: String = "",
)

@Immutable
data class PiPackageEntry(
    val source: String,
    val scope: String = "global",
    val enabled: Boolean = true,
)

@Immutable
data class PiExtensionEntry(
    val name: String,
    val path: String,
    val scope: String = "global",
)

@Immutable
data class PiPromptEntry(
    val name: String,
    val description: String = "",
    val path: String = "",
    val scope: String = "global",
)

@Immutable
data class AgentEcosystemSnapshot(
    val agentId: String,
    val baseEngineId: String,
    val skills: List<AgentEcosystemSkill> = emptyList(),
    val mcpServers: List<AgentEcosystemMcp> = emptyList(),
    val hooks: List<AgentEcosystemHook> = emptyList(),
    val piPackages: List<PiPackageEntry> = emptyList(),
    val piExtensions: List<PiExtensionEntry> = emptyList(),
    val piPrompts: List<PiPromptEntry> = emptyList(),
)

/** Claude Code 会话内插件热重载结果（`reloadPlugins`）。 */
@Immutable
data class PluginReloadResult(
    val held: Boolean = false,
    val errorCount: Int = 0,
    val pluginCount: Int = 0,
    val commandCount: Int = 0,
    val addedMcps: List<String> = emptyList(),
    val removedMcps: List<String> = emptyList(),
    val lspChange: String? = null,
)

/** 子代理独立消息记录（供 Claude Code、Antigravity、Codex 及通用 Agent 统一展示）。 */
@Immutable
data class SubagentMessageEntry(
    val role: String,
    val title: String,
    val body: String,
)

/** 统一子代理描述符（用于多引擎子代理列表展示与多维匹配）。 */
@Immutable
data class SubagentDescriptor(
    val id: String,
    val title: String,
    val role: String? = null,
    val agentType: String? = null,
    val status: String? = null,
    val preview: String? = null,
    val promptPreview: String? = null,
    val toolCallId: String? = null,
    val remoteId: String? = null,
    val updatedAt: Long = 0L,
    val fallbackEntries: List<SubagentMessageEntry> = emptyList(),
)

/** 点击任意子代理入口（时间线 / 代理抽屉 / 委派抽屉）时传递的结构化目标线索。 */
@Immutable
data class SubagentInspectTarget(
    val hintId: String? = null,
    val toolCallId: String? = null,
    val title: String? = null,
    val role: String? = null,
    val prompt: String? = null,
    val fallbackEntries: List<SubagentMessageEntry> = emptyList(),
)

@Immutable
data class FuzzyMatch(val path: String, val fileName: String)

data class CommandResult(val exitCode: Int, val stdout: String, val stderr: String)

/** Claude Code 文件检查点回滚结果（`session/rewindFiles`）。 */
@Immutable
data class RewindPreviewResult(
    val canRewind: Boolean,
    val error: String? = null,
    val filesChanged: List<String> = emptyList(),
    val insertions: Int = 0,
    val deletions: Int = 0,
)

/** ACP 动态配置项（如 Antigravity 思考预算 / 推理强度 / 模式等）。 */
@Immutable
data class AcpConfigChoice(val value: String, val name: String)
data class AcpConfigOption(
    val id: String,
    val name: String,
    val category: String = "",
    val currentValue: String? = null,
    val options: List<AcpConfigChoice> = emptyList(),
)

/** Antigravity 原生插件与 Brain 产物记录。 */
@Immutable
data class AgyPluginSummary(
    val name: String,
    val enabled: Boolean = true,
    val description: String = "",
    val version: String = "",
)
@Immutable
data class AgyArtifactEntry(
    val id: String,
    val name: String,
    val path: String,
    val size: Long = 0L,
    val updatedAt: Long = 0L,
    val sessionDir: String = "",
)

/** 离线 / Linux 原生 LaTeX 编译状态与结果。 */
@Immutable
data class LatexEngineStatus(
    val offlineEngine: String = "solbraid-latex-v1",
    val nativeAvailable: Boolean = false,
    val nativeEngine: String? = null,
    val nativePath: String? = null,
)
@Immutable
data class LatexCompileResult(
    val ok: Boolean,
    val nativeAvailable: Boolean = false,
    val engine: String = "solbraid-latex-v1",
    val pdfPath: String? = null,
    val pdfSize: Long = 0L,
    val log: String = "",
)

/** 统一的会话时间线条目；Codex / Claude / 外部 Agent 的原始事件都会映射到这里。 */
@androidx.compose.runtime.Immutable
sealed interface TimelineItem {
    val id: String

    @androidx.compose.runtime.Immutable
    data class UserMessage(
        override val id: String,
        val text: String,
        val imageCount: Int = 0,
        val turnId: String? = null,
        val durationMs: Long? = null,
        val images: List<MessageImage> = emptyList(),
        val executionPlan: ExecutionPlanOutput? = null,
        val documents: List<MessageDocument> = emptyList(),
        val submissionUnknown: Boolean = false,
    ) : TimelineItem

    /** [phase]: Codex v2 `commentary`（过程旁白）/ `partial_answer` / `final_answer`。 */
    @androidx.compose.runtime.Immutable
    data class AgentMessage(
        override val id: String,
        val text: String,
        val streaming: Boolean = false,
        val phase: String? = null,
        val delivery: String? = null,
        val questions: List<Question> = emptyList(),
        val questionAnswers: Map<String, List<String>>? = null,
        val questionSubmitting: Boolean = false,
        val aborted: Boolean = false,
    ) : TimelineItem

    @androidx.compose.runtime.Immutable
    data class Reasoning(
        override val id: String,
        val text: String,
        val streaming: Boolean = false,
        val summaryParts: Map<Int, String>? = null,
        val startedAtMs: Long? = null,
        val completedAtMs: Long? = null,
    ) : TimelineItem {
        val summaryText: String by lazy(LazyThreadSafetyMode.NONE) {
            summaryParts?.toSortedMap()?.values?.joinToString("\n\n") ?: text
        }
        val durationMs: Long? get() = startedAtMs?.let { start -> completedAtMs?.let { end -> (end - start).coerceAtLeast(0L) } }
    }
    @androidx.compose.runtime.Immutable
    data class Plan(
        override val id: String,
        val text: String,
        val title: String = "执行计划",
        val streaming: Boolean = false,
        val filePath: String? = null,
        val status: ItemStatus = ItemStatus.COMPLETED,
        val requestFeedback: Boolean = false,
        val summary: String? = null,
        val artifactType: String = "plan",
    ) : TimelineItem
    @androidx.compose.runtime.Immutable
    data class CommandRun(
        override val id: String,
        val command: String,
        val cwd: String?,
        val output: String,
        val exitCode: Int?,
        val status: ItemStatus,
        val actionSummary: String? = null,
        val durationMs: Long? = null,
    ) : TimelineItem
    @androidx.compose.runtime.Immutable
    data class FileEdit(override val id: String, val changes: List<FileDiff>, val status: ItemStatus) : TimelineItem
    @androidx.compose.runtime.Immutable
    data class ToolCall(
        override val id: String,
        val name: String,
        val input: String,
        val result: String?,
        val status: ItemStatus,
        val kind: String? = null,
    ) : TimelineItem
    @androidx.compose.runtime.Immutable
    data class Delegation(
        override val id: String,
        val target: EngineKind,
        val task: String,
        val child: ConversationKey?,
        val result: String?,
        val status: ItemStatus,
        val description: String? = null,
        val model: String? = null,
        val effort: String? = null,
        val resumed: Boolean = false,
        val inheritsParent: Boolean = false,
        val startedAtMs: Long? = null,
        val durationMs: Long? = null,
        val toolCount: Int = 0,
        val fileEditCount: Int = 0,
        val liveActivity: String? = null,
        val awaitingApproval: Boolean = false,
    ) : TimelineItem
    /** 用户提交结构化提问、Elicitation 表单或方案审批后的时间线回执卡。 */
    @androidx.compose.runtime.Immutable
    data class InteractionReceipt(
        override val id: String,
        val kind: String,
        val title: String,
        val entries: List<Pair<String, String>> = emptyList(),
        val status: ItemStatus = ItemStatus.COMPLETED,
    ) : TimelineItem
    @androidx.compose.runtime.Immutable
    data class Notice(override val id: String, val text: String, val error: Boolean = false) : TimelineItem
}

@Immutable
data class Question(
    val id: String,
    val header: String,
    val text: String,
    val options: List<String>,
    val allowOther: Boolean,
    val secret: Boolean,
    val optionDescriptions: List<String> = emptyList(),
    val multiSelect: Boolean = false,
    val optionPreviews: List<String> = emptyList(),
)

/** MCP / Claude / Codex / ACP 原生 Elicitation JSON Schema 表单字段。 */
@Immutable
data class ElicitationField(
    val name: String,
    val title: String,
    val description: String = "",
    val type: String = "string",
    val required: Boolean = false,
    val enumValues: List<String> = emptyList(),
    val enumNames: List<String> = emptyList(),
    val enumDescriptions: List<String> = emptyList(),
    val defaultValue: String? = null,
    val defaultMultiValues: List<String> = emptyList(),
    val format: String? = null,
    val minimum: Double? = null,
    val maximum: Double? = null,
    val step: Double? = null,
)

private fun resolveSchemaPropType(prop: JSONObject): Pair<String, JSONObject> {
    val rawTypeAny = prop.opt("type")
    if (rawTypeAny is org.json.JSONArray) {
        for (i in 0 until rawTypeAny.length()) {
            val t = rawTypeAny.optString(i).lowercase()
            if (t.isNotBlank() && t != "null") return t to prop
        }
    } else if (rawTypeAny is String && rawTypeAny.isNotBlank()) {
        return rawTypeAny.lowercase() to prop
    }
    // 支持 JSON Schema draft 2020-12 可空包装：anyOf: [{type: "array", items: ...}, {type: "null"}]
    val union = prop.optJSONArray("anyOf") ?: prop.optJSONArray("oneOf")
    if (union != null) {
        val nonNullObjs = (0 until union.length()).mapNotNull { union.optJSONObject(it) }
            .filterNot { it.optString("type").equals("null", ignoreCase = true) }
        if (nonNullObjs.size == 1 && !nonNullObjs[0].has("const")) {
            val inner = nonNullObjs[0]
            val innerType = inner.optString("type", "string").lowercase()
            return innerType to inner
        }
    }
    return "string" to prop
}

/** 从 MCP / Codex / Claude / ACP elicitation 请求解析 `requestedSchema` 表单字段。 */
fun parseElicitationSchema(raw: JSONObject): List<ElicitationField> {
    val schema = raw.optJSONObject("requestedSchema")
        ?: raw.optJSONObject("requested_schema")
        ?: raw.optJSONObject("schema")
        ?: return emptyList()
    val props = schema.optJSONObject("properties") ?: return emptyList()
    val requiredSet = buildSet {
        val arr = schema.optJSONArray("required")
        if (arr != null) for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let(::add)
    }
    val fields = mutableListOf<ElicitationField>()
    val keys = props.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        val prop = props.optJSONObject(key) ?: continue
        val (rawType, resolvedProp) = resolveSchemaPropType(prop)
        val itemsObj = if (rawType == "array") resolvedProp.optJSONObject("items") else null
        val enumSource = itemsObj ?: resolvedProp
        val enumVals = mutableListOf<String>()
        val enumNames = mutableListOf<String>()
        val enumDescs = mutableListOf<String>()

        val directEnum = enumSource.optJSONArray("enum")
        if (directEnum != null) {
            val namesArr = enumSource.optJSONArray("enumNames")
            for (i in 0 until directEnum.length()) {
                val v = directEnum.opt(i)?.toString().orEmpty()
                if (v.isEmpty()) continue
                enumVals += v
                enumNames += namesArr?.optString(i)?.takeIf { it.isNotBlank() } ?: v
                enumDescs += ""
            }
        }
        val union = enumSource.optJSONArray("oneOf") ?: enumSource.optJSONArray("anyOf")
        if (enumVals.isEmpty() && union != null) {
            for (i in 0 until union.length()) {
                val o = union.optJSONObject(i) ?: continue
                if (o.optString("type").equals("null", ignoreCase = true)) continue
                val v = o.opt("const")?.takeUnless { it == JSONObject.NULL }?.toString()
                    ?: o.optJSONArray("enum")?.opt(0)?.toString()
                    ?: continue
                if (v.isEmpty()) continue
                enumVals += v
                enumNames += o.optString("title").ifBlank { v }
                enumDescs += o.optString("description")
            }
        }
        val effectiveType = when {
            rawType == "array" && enumVals.isNotEmpty() -> "multi_enum"
            rawType == "array" -> "string_array"
            enumVals.isNotEmpty() -> "enum"
            else -> rawType
        }
        val defRaw = prop.opt("default")?.takeUnless { it == JSONObject.NULL }
        val defVal = if (defRaw is org.json.JSONArray) null else defRaw?.toString()
        val defMulti = if (defRaw is org.json.JSONArray) {
            (0 until defRaw.length()).mapNotNull { defRaw.opt(it)?.toString()?.takeIf(String::isNotBlank) }
        } else emptyList()
        val minNum = when {
            resolvedProp.has("minimum") && !resolvedProp.isNull("minimum") -> resolvedProp.optDouble("minimum").takeIf { it.isFinite() }
            prop.has("minimum") && !prop.isNull("minimum") -> prop.optDouble("minimum").takeIf { it.isFinite() }
            else -> null
        }
        val maxNum = when {
            resolvedProp.has("maximum") && !resolvedProp.isNull("maximum") -> resolvedProp.optDouble("maximum").takeIf { it.isFinite() }
            prop.has("maximum") && !prop.isNull("maximum") -> prop.optDouble("maximum").takeIf { it.isFinite() }
            else -> null
        }
        val stepNum = when {
            resolvedProp.has("multipleOf") && !resolvedProp.isNull("multipleOf") -> resolvedProp.optDouble("multipleOf").takeIf { it.isFinite() && it > 0.0 }
            prop.has("multipleOf") && !prop.isNull("multipleOf") -> prop.optDouble("multipleOf").takeIf { it.isFinite() && it > 0.0 }
            resolvedProp.has("step") && !resolvedProp.isNull("step") -> resolvedProp.optDouble("step").takeIf { it.isFinite() && it > 0.0 }
            else -> null
        }
        fields += ElicitationField(
            name = key,
            title = prop.optString("title").ifBlank { key },
            description = prop.optString("description"),
            type = effectiveType,
            required = key in requiredSet,
            enumValues = enumVals,
            enumNames = enumNames,
            enumDescriptions = enumDescs,
            defaultValue = defVal,
            defaultMultiValues = defMulti,
            format = (prop.optString("format").ifBlank { resolvedProp.optString("format") }).takeIf { it.isNotBlank() },
            minimum = minNum,
            maximum = maxNum,
            step = stepNum,
        )
    }
    return fields
}

@Immutable
data class PermissionOption(val id: String, val name: String, val kind: String)

/** 等待用户处理的引擎请求。决定通过 [ConversationRepository.resolve] 回传给发起的引擎。 */
@Immutable
sealed interface PendingRequest {
    val engine: EngineKind
    val requestId: Any
    val conversation: ConversationKey?
    val title: String

    @Immutable
    data class CommandApproval(
        override val engine: EngineKind,
        override val requestId: Any,
        override val conversation: ConversationKey?,
        val command: String,
        val cwd: String?,
        val reason: String?,
        val actionSummary: String? = null,
        val proposedExecPolicy: List<String> = emptyList(),
        val networkHost: String? = null,
        val networkProtocol: String? = null,
        val allowNetworkAmendment: Boolean = false,
        val allowSessionGrant: Boolean = true,
        val approvalKind: String? = null,
        val networkDenyHost: String? = null,
    ) : PendingRequest {
        override val title: String get() = actionSummary?.takeIf { it.isNotBlank() } ?: "执行命令"
    }

    @Immutable
    data class FileApproval(
        override val engine: EngineKind,
        override val requestId: Any,
        override val conversation: ConversationKey?,
        val reason: String?,
        val changes: List<FileDiff>,
        val grantRoot: String? = null,
    ) : PendingRequest {
        override val title: String get() = if (changes.size > 1) "修改 ${changes.size} 个文件" else "修改文件"
    }

    @Immutable
    data class ToolApproval(
        override val engine: EngineKind,
        override val requestId: Any,
        override val conversation: ConversationKey?,
        val toolName: String,
        val input: JSONObject,
        val reason: String?,
        val changes: List<FileDiff>,
        val permissionOptions: List<PermissionOption> = emptyList(),
        val displayTitle: String? = null,
        val displayName: String? = null,
        val description: String? = null,
        val blockedPath: String? = null,
        val claudeSuggestionsJson: String? = null,
        val defaultToNo: Boolean = false,
        val suppressAlwaysAllowRule: Boolean = false,
        val isExitPlanMode: Boolean = false,
        val planMarkdown: String? = null,
        val planFilePath: String? = null,
        val allowedPrompts: List<String> = emptyList(),
        val mcpServerName: String? = null,
        val mcpServerSource: String? = null,
        val matchedAskRule: String? = null,
    ) : PendingRequest {
        override val title: String
            get() = when {
                isExitPlanMode -> "方案已就绪，确认退出计划模式"
                !displayTitle.isNullOrBlank() -> displayTitle
                !displayName.isNullOrBlank() -> displayName
                else -> "使用工具 $toolName"
            }
    }

    @Immutable
    data class PermissionGrant(
        override val engine: EngineKind,
        override val requestId: Any,
        override val conversation: ConversationKey?,
        val reason: String?,
        val permissions: JSONObject,
        val supportsStrictAutoReview: Boolean = false,
    ) : PendingRequest { override val title = "授予额外权限" }

    @Immutable
    data class UserInput(
        override val engine: EngineKind,
        override val requestId: Any,
        override val conversation: ConversationKey?,
        val questions: List<Question>,
        val isClaudeAskUserQuestion: Boolean = false,
        val rawClaudeInput: JSONObject? = null,
        val protocol: String = "",
        val allowPartialSkip: Boolean = false,
    ) : PendingRequest { override val title = "需要你的选择" }

    @Immutable
    data class Elicitation(
        override val engine: EngineKind,
        override val requestId: Any,
        override val conversation: ConversationKey?,
        val message: String,
        val raw: JSONObject,
        val schemaFields: List<ElicitationField> = emptyList(),
        val url: String? = null,
        val serverName: String? = null,
        val mode: String = "form",
    ) : PendingRequest {
        override val title: String get() = serverName?.takeIf { it.isNotBlank() }?.let { "$it 请求输入" } ?: "需要补充信息"
    }

    @Immutable
    data class Delegation(
        override val engine: EngineKind,
        override val requestId: Any,
        override val conversation: ConversationKey?,
        val target: EngineKind,
        val task: String,
        val cwd: String?,
        val description: String? = null,
        val providerId: String? = null,
        val model: String? = null,
        val effort: String? = null,
        val serviceTier: String? = null,
        val resumeSessionId: String? = null,
        val inheritsParent: Boolean = false,
    ) : PendingRequest {
        override val title: String
            get() = description?.takeIf { it.isNotBlank() }?.let { "委派给 ${target.label} · $it" }
                ?: if (resumeSessionId != null) "续跑 ${target.label} 子代理" else "委派给 ${target.label}"
    }
}

/** Codex v2 与 Claude SDK 的审批决策映射。 */
@Immutable
sealed interface Decision {
    /** 仅允许本次调用（Codex: accept / Claude: allow user_temporary）。 */
    data object Allow : Decision
    /** 允许并启用严格自动审校（Codex PermissionsRequestApprovalResponse.strictAutoReview=true）。 */
    data object AllowStrictAutoReview : Decision
    /** 本会话同类操作不再询问（Codex: acceptForSession / scope=session）。 */
    data object AllowForSession : Decision
    /** 用户在委派审批卡中指定/调整子代理目标引擎、服务商、模型与推理强度后放行。 */
    @Immutable
    data class AllowDelegation(
        val target: EngineKind?,
        val providerId: String? = null,
        val model: String? = null,
        val effort: String? = null,
        val serviceTier: String? = null,
        val forSession: Boolean = false,
        val saveAsSessionOverride: Boolean = false,
    ) : Decision
    /** 允许并应用引擎建议的规则（Codex: execpolicy/network / Claude: updatedPermissions）。 */
    @Immutable
    data class AllowWithRule(
        val execPolicy: List<String>? = null,
        val networkHost: String? = null,
        val networkAction: String = "allow",
        val claudePermissionsJson: String? = null,
    ) : Decision
    /** 拒绝操作：[interrupt]=false 拒绝并让模型继续尝试；[interrupt]=true 拒绝并立即中断本轮。 */
    @Immutable
    data class Deny(val reason: String = "用户拒绝", val interrupt: Boolean = false) : Decision
    data class Answers(val values: Map<String, List<String>>) : Decision
    /** 部分作答或跳过提问（Claude Code ask_user_question_unanswered_v1：annotations[q].unanswered = 'skipped'）。 */
    @Immutable
    data class SkipQuestions(
        val values: Map<String, List<String>> = emptyMap(),
        val skippedQuestions: Set<String> = emptySet(),
        val reason: String = "skipped",
    ) : Decision
    /** 结构化 Elicitation Schema 表单提交（支持字符串、数值、布尔与枚举类型）。 */
    @Immutable
    data class FormSubmit(val content: JSONObject) : Decision
}

internal const val INITIAL_HISTORY_TURNS = 5
internal const val HISTORY_PAGE_TURNS = 12

@Immutable
data class ConversationHistoryPage(
    val items: List<TimelineItem>,
    val nextCursor: String?,
    val durations: Map<String, Long> = emptyMap(),
    val activeTurnId: String? = null,
)

@Immutable
data class ConversationState(
    val summary: ConversationSummary,
    val items: List<TimelineItem> = emptyList(),
    val running: Boolean = false,
    val activeTurnId: String? = null,
    val loaded: Boolean = false,
    val historyCursor: String? = null,
    val loadingEarlier: Boolean = false,
    val historyError: String? = null,
    /** null 表示使用官方内置服务商；非 null 指向 [CustomProvider.id]。 */
    val providerId: String? = null,
    val model: String? = null,
    val effort: String? = null,
    /** 会话级 Codex 审批策略覆盖（untrusted / on-request / never）；null 表示跟随全局设置。 */
    val approvalPolicy: String? = null,
    /** 会话级 Codex 审校者（user / auto_review）；null 表示跟随全局设置。 */
    val approvalsReviewer: String? = null,
    /** 会话级推理摘要详细度（auto / concise / detailed / none）；null 表示跟随全局设置。 */
    val reasoningSummary: String? = null,
    val serviceTier: String? = null,
    val collaborationMode: String? = null,
    val fastMode: Boolean? = null,
    val webSearch: String? = null,
    /** Claude Code 权限模式（default / acceptEdits / plan / auto / bypassPermissions）；ACP Agent 的会话模式。 */
    val permissionMode: String = "default",
    /** 外部 ACP Agent 的完全访问开关：跳过工具审批，不改变其 build/plan 会话模式。 */
    val bypassPermissions: Boolean = false,
    val turnStartedAt: Long? = null,
    /** 按用户消息 id 或 turnId 记录每轮真实耗时（毫秒），驱动 `用时 X分Y秒 >`。 */
    val turnDurations: Map<String, Long> = emptyMap(),
    val turnDiff: String? = null,
    val tokenUsage: TokenUsage? = null,
    val plan: List<PlanStep> = emptyList(),
    val planExplanation: String? = null,
    val focusText: String? = null,
    val arenaGroupId: String? = null,
    val unsentMessage: UnsentMessage? = null,
    val reverting: Boolean = false,
    val revertedMessage: TimelineItem.UserMessage? = null,
    val revertedAttachments: List<ImageAttachment> = emptyList(),
    val queuedSubmissions: List<QueuedSubmission> = emptyList(),
    val backgroundTasks: List<BackgroundTaskEntry> = emptyList(),
    /** 当前会话中已确认为后台运行的 Claude tool_use_id 集合，避免误触发「转入后台 (Ctrl+B)」。 */
    val claudeBackgroundedToolIds: Set<String> = emptySet(),
    val guardianDenied: GuardianDeniedAction? = null,
    val activeGoal: String? = null,
    val nextPromptPrediction: String? = null,
    val outputStyle: String? = null,
    val availableOutputStyles: List<String> = emptyList(),
    val additionalDirectories: List<String> = emptyList(),
    val ultracode: Boolean = false,
    val remoteSessionId: String? = null,
    val claudeAccountSummary: String? = null,
    val fastModeState: String? = null,
    val fastModeDisabledReason: String? = null,
    val claudeCodeVersion: String? = null,
    val claudeApiKeySource: String? = null,
    val claudeCapabilities: Set<String> = emptySet(),
    val claudePluginErrors: List<String> = emptyList(),
    val safetyBufferingMessage: String? = null,
    /** 用户主动点击「暂停」后进入可续跑状态（全 Agent 通用）。 */
    val paused: Boolean = false,
    val pausedAtMs: Long? = null,
)

internal fun ConversationState.mergeHistoryItems(before: ConversationState?, page: List<TimelineItem>): List<TimelineItem> {
    val previous = items.associateBy { it.id }
    val restored = page.map { it.preserveUserImages(previous[it.id]) }
    val hasUnknown = items.any { it is TimelineItem.UserMessage && it.submissionUnknown }
    if (items.isEmpty() || (items === before?.items && !running && !hasUnknown)) {
        return if (restored.size == items.size && restored == items) items else restored
    }
    val old = before?.items.orEmpty().associateBy { it.id }
    val activeStart = if (running) items.indexOfLast { it is TimelineItem.UserMessage } else -1
    val changed = items.filterIndexed { index, item ->
        (item is TimelineItem.UserMessage && item.submissionUnknown) || (activeStart >= 0 && index >= activeStart) || old[item.id] !== item
    }.associateByTo(LinkedHashMap()) { it.id }
    if (changed.isEmpty()) return restored
    return deduplicateTurnReasoningAndReplies(
        restored.map { authoritative ->
            val live = changed.remove(authoritative.id)
            if (live is TimelineItem.UserMessage && live.submissionUnknown) authoritative.preserveUserImages(live)
            else live?.preserveUserImages(authoritative) ?: authoritative
        } + changed.values,
    )
}

@Immutable
data class ModelOption(
    val id: String,
    val label: String,
    val description: String = "",
    val isDefault: Boolean = false,
    val efforts: List<String> = emptyList(),
    val defaultEffort: String? = null,
    val serviceTiers: List<ServiceTierOption> = emptyList(),
    val defaultServiceTier: String? = null,
    val resolvedModel: String? = null,
    val supportsFastMode: Boolean = false,
    val supportsAutoMode: Boolean = false,
    val contextWindow: Long? = null,
    val maxOutputTokens: Long? = null,
    val inputTypes: List<String> = emptyList(),
) {
    fun supportsInput(type: String): Boolean = inputTypes.isEmpty() || type.trim().lowercase() in inputTypes
}

@Immutable
data class ServiceTierOption(val id: String, val name: String, val description: String = "")

val REASONING_EFFORT_VALUES = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra")

/** ACP agents such as OpenCode report "default" for the unset thinking level; the app models that as null. */
fun normalizeEffortValue(value: String?): String? =
    value?.trim()?.takeIf { it.isNotEmpty() && !it.equals("default", ignoreCase = true) }

val BUILTIN_SERVICE_TIERS = listOf(
    ServiceTierOption("priority", "Fast", "加速响应档位"),
    ServiceTierOption("ultrafast", "Ultrafast", "极速响应档位"),
    ServiceTierOption("flex", "Flex", "弹性低成本档位"),
)

val SERVICE_TIER_VALUES = BUILTIN_SERVICE_TIERS.map { it.id }

private val MODEL_OPTION_TOKEN_RE = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,47}$")

fun normalizeModelOptionToken(raw: String?): String? {
    val clean = raw?.trim().orEmpty()
    return clean.takeIf { MODEL_OPTION_TOKEN_RE.matches(it) }
}

fun isValidModelOptionToken(raw: String?): Boolean = normalizeModelOptionToken(raw) != null

fun serviceTierDisplayName(id: String?, reportedName: String? = null): String = when (id?.trim()) {
    null, "" -> "默认"
    "priority", "fast" -> "Fast"
    "ultrafast" -> "Ultrafast"
    "flex" -> "Flex"
    "auto" -> "自动"
    "default" -> "标准"
    else -> reportedName?.takeIf { it.isNotBlank() } ?: id.trim()
}

fun mergeReasoningEfforts(base: List<String>, extraCustom: List<String>): List<String> =
    (base + extraCustom.mapNotNull(::normalizeModelOptionToken)).distinct()

fun mergeServiceTiers(
    reported: List<ServiceTierOption>,
    extraCustomIds: List<String> = emptyList(),
    includeBuiltinDefaults: Boolean = true,
): List<ServiceTierOption> {
    val map = linkedMapOf<String, ServiceTierOption>()
    reported.forEach { opt ->
        val id = normalizeModelOptionToken(opt.id) ?: return@forEach
        map.putIfAbsent(id, opt.copy(id = id, name = serviceTierDisplayName(id, opt.name)))
    }
    if (includeBuiltinDefaults) {
        BUILTIN_SERVICE_TIERS.forEach { opt -> map.putIfAbsent(opt.id, opt) }
    }
    extraCustomIds.mapNotNull(::normalizeModelOptionToken).forEach { id ->
        map.putIfAbsent(id, ServiceTierOption(id, serviceTierDisplayName(id)))
    }
    return map.values.toList()
}

fun List<ModelOption>.selectedModel(id: String?): ModelOption? =
    if (id == null) firstOrNull { it.isDefault } else firstOrNull { it.id == id || it.resolvedModel == id }

fun ModelOption.reasoningEfforts(): List<String> = efforts.filterNot {
    it == "none" && listOfNotNull(id, resolvedModel).any { name ->
        name.contains("gpt-6", ignoreCase = true) && name.contains("astra", ignoreCase = true)
    }
}

@Immutable
internal data class ConversationOptions(
    val model: String?, val effort: String?, val approvalPolicy: String?, val approvalsReviewer: String?,
    val reasoningSummary: String?, val permissionMode: String, val bypassPermissions: Boolean, val serviceTier: String?,
    val collaborationMode: String?, val fastMode: Boolean?, val webSearch: String?,
    val parent: ConversationKey? = null,
    val parentKind: ConversationParentKind? = null,
) {
    fun applyTo(state: ConversationState): ConversationState {
        // 旧版本未保存父子关系，不能因此抹掉引擎返回的原生关系；也不恢复自引用。
        val resolvedParent = parent?.takeUnless { it == state.summary.key } ?: state.summary.parent
        val resolvedParentKind = if (resolvedParent == null) null else parentKind ?: state.summary.parentKind
        return state.copy(model = model, effort = effort, approvalPolicy = approvalPolicy,
            approvalsReviewer = approvalsReviewer, reasoningSummary = reasoningSummary, permissionMode = permissionMode,
            bypassPermissions = bypassPermissions,
            serviceTier = serviceTier, collaborationMode = collaborationMode, fastMode = fastMode, webSearch = webSearch,
            summary = state.summary.copy(parent = resolvedParent, parentKind = resolvedParentKind))
    }

    fun toJson() = jsonOf("version" to 3, "model" to model, "effort" to effort, "approvalPolicy" to approvalPolicy,
        "approvalsReviewer" to approvalsReviewer, "reasoningSummary" to reasoningSummary, "permissionMode" to permissionMode,
        "bypassPermissions" to bypassPermissions,
        "serviceTier" to serviceTier, "collaborationMode" to collaborationMode, "fastMode" to fastMode,
        "webSearch" to webSearch, "parent" to parent?.let { jsonOf("engine" to it.engine.id, "id" to it.id) },
        "parentKind" to parentKind?.wire)

    companion object {
        fun from(state: ConversationState) = ConversationOptions(state.model, state.effort, state.approvalPolicy,
            state.approvalsReviewer, state.reasoningSummary, state.permissionMode, state.bypassPermissions, state.serviceTier,
            state.collaborationMode, state.fastMode, state.webSearch, state.summary.parent,
            state.summary.parent?.let { state.summary.parentKind })

        fun fromJson(data: JSONObject): ConversationOptions {
            require(data.optInt("version") in 1..3) { "会话设置版本不受支持" }
            fun text(name: String, limit: Int = 256): String? {
                val value = data.opt(name)
                if (value == null || value == JSONObject.NULL) return null
                require(value is String && value.length <= limit) { "会话设置格式无效：$name" }
                return value
            }
            val policy = text("approvalPolicy")?.also { require(it in CODEX_APPROVAL_POLICIES) }
            val reviewer = text("approvalsReviewer")?.also { require(it in CODEX_APPROVAL_REVIEWERS) }
            val summary = text("reasoningSummary")?.also { require(it in REASONING_SUMMARIES) }
            val mode = text("collaborationMode", 64)?.takeIf { it.isNotBlank() }
            val search = text("webSearch")?.also { require(it in CODEX_WEB_SEARCH_MODES) }
            val fast = data.opt("fastMode").takeUnless { it == JSONObject.NULL }
            require(fast == null || fast is Boolean) { "会话快速模式设置无效" }
            val permission = text("permissionMode", 64) ?: "default"
            val bypassValue = data.opt("bypassPermissions")
            require(bypassValue == null || bypassValue == JSONObject.NULL || bypassValue is Boolean) { "会话执行权限设置无效" }
            val bypass = bypassValue as? Boolean ?: false
            val parentValue = data.opt("parent")
            val parent = if (parentValue == null || parentValue == JSONObject.NULL) null else {
                require(parentValue is JSONObject) { "父会话设置格式无效" }
                val engine = parentValue.opt("engine")
                val id = parentValue.opt("id")
                require(engine is String && engine.matches(Regex("[a-z0-9][a-z0-9_-]{0,63}"))) { "父会话引擎无效" }
                require(id is String && id.isNotBlank() && id.length <= 1024 && id.none { it.isISOControl() }) { "父会话 ID 无效" }
                ConversationKey(EngineKind.of(engine), id)
            }
            val rawParentKind = text("parentKind", 32)
            val parentKind = rawParentKind?.let {
                ConversationParentKind.fromWire(it) ?: throw IllegalArgumentException("父会话关系类型无效：$it")
            }
            return ConversationOptions(text("model"), text("effort", 40), policy, reviewer, summary,
                permission, bypass, text("serviceTier"), mode, fast,
                search, parent, parentKind)
        }
    }
}

/** 秒或毫秒时间戳统一为毫秒。 */
fun normalizeTime(value: Long): Long = if (value in 1 until 100_000_000_000L) value * 1000 else value
