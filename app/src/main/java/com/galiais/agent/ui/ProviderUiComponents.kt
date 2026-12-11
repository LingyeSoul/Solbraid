package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.ProviderProtocol
import com.galiais.agent.engine.cleanStr
import com.galiais.agent.engine.parseAntigravityUsageWindows
import com.galiais.agent.ui.ds.SolActionStrip
import com.galiais.agent.ui.ds.SolLinearProgress
import kotlinx.coroutines.launch

/** 精简展示服务商地址：保留本地/明文 http:// 警示，省略常规 https:// 与尾斜杠，提高卡片扫描效率。 */
internal fun formatProviderHost(baseUrl: String): String {
    val clean = baseUrl.trim().trimEnd('/')
    if (clean.isEmpty()) return ""
    return if (clean.startsWith("https://", ignoreCase = true)) {
        clean.substring(8)
    } else clean
}

/** 按服务商名称、地址、协议或已配模型 ID 进行轻量检索匹配。 */
internal fun matchesProviderQuery(provider: CustomProvider, rawQuery: String): Boolean {
    val q = rawQuery.trim().lowercase()
    if (q.isEmpty()) return true
    return provider.name.lowercase().contains(q) ||
        provider.baseUrl.lowercase().contains(q) ||
        provider.protocol.label.lowercase().contains(q) ||
        provider.protocol.shortLabel.lowercase().contains(q) ||
        provider.models.any { it.lowercase().contains(q) }
}

private val KNOWN_MODEL_FAMILIES = listOf("claude", "gpt", "o3", "o4", "gemini", "deepseek", "qwen", "glm", "kimi", "llama", "mistral")

/** 根据远端实际返回的模型列表动态提取高频模型系列筛选标签，避免出现点击后无结果的空标签。 */
internal fun inferRemoteModelFamilies(models: List<String>, maxCount: Int = 6): List<String> {
    if (models.isEmpty()) return emptyList()
    val lowerModels = models.map { it.lowercase() }
    val matched = KNOWN_MODEL_FAMILIES
        .mapNotNull { family ->
            val cnt = lowerModels.count { it.contains(family) }
            if (cnt > 0) family to cnt else null
        }
        .sortedByDescending { it.second }
        .take(maxCount)
        .map { it.first }
    return matched
}

@Composable
internal fun ProviderBrandAvatar(
    protocol: ProviderProtocol,
    customProtocolId: String = "",
    isRoutingGroup: Boolean = false,
    enabled: Boolean = true,
) {
    val (accent, tint, glyph) = when {
        isRoutingGroup -> Triple(G.accent, G.accentContainer, GaliaisIcons.SwapHoriz)
        customProtocolId.startsWith("plugin:") -> Triple(G.artifact, G.artifactTint, GaliaisIcons.Plug)
        protocol == ProviderProtocol.ANTHROPIC_MESSAGES -> Triple(G.claude, G.claudeTint, GaliaisIcons.Sparkles)
        protocol == ProviderProtocol.GOOGLE_GEMINI -> Triple(G.accent, G.accentContainer, GaliaisIcons.Globe)
        protocol == ProviderProtocol.OPENAI_RESPONSES -> Triple(G.codex, G.codexTint, GaliaisIcons.Cpu)
        else -> Triple(G.codex, G.codexTint, GaliaisIcons.Server)
    }
    val effectiveTint = if (enabled) tint else G.surfaceSubtle
    val effectiveFg = if (enabled) accent else G.inkSubtle
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(D.shape(10.dp))
            .background(effectiveTint)
            .border(0.75.dp, if (enabled) accent.copy(alpha = 0.22f) else G.border, D.shape(10.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(glyph, contentDescription = null, tint = effectiveFg, modifier = Modifier.size(17.dp))
    }
}

@Composable
internal fun ProviderStatusDot(
    enabled: Boolean,
    warning: Boolean,
    modifier: Modifier = Modifier,
) {
    val color = when {
        !enabled -> G.inkSubtle.copy(alpha = 0.5f)
        warning -> G.warning
        else -> G.success
    }
    Box(
        modifier = modifier
            .size(7.dp)
            .clip(CircleShape)
            .background(color),
    )
}

/** 统一三引擎默认服务商绑定条：带原生引擎图标与清晰选中态，一眼分辨 Codex / Claude / Antigravity 路由归属。 */
@Composable
internal fun AgentRouteBindingRow(
    isCodex: Boolean,
    isClaude: Boolean,
    isAgy: Boolean,
    onToggleCodex: () -> Unit,
    onToggleClaude: () -> Unit,
    onToggleAgy: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val agyEngine = remember { EngineKind.of("antigravity") }
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AgentBindingChip(
            engine = EngineKind.CODEX,
            label = "Codex",
            selected = isCodex,
            accent = G.codex,
            tint = G.codexTint,
            onClick = onToggleCodex,
            modifier = Modifier.weight(1f),
        )
        AgentBindingChip(
            engine = EngineKind.CLAUDE,
            label = "Claude",
            selected = isClaude,
            accent = G.claude,
            tint = G.claudeTint,
            onClick = onToggleClaude,
            modifier = Modifier.weight(1f),
        )
        AgentBindingChip(
            engine = agyEngine,
            label = "Antigravity",
            selected = isAgy,
            accent = G.accent,
            tint = G.accentContainer,
            onClick = onToggleAgy,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun AgentBindingChip(
    engine: EngineKind,
    label: String,
    selected: Boolean,
    accent: Color,
    tint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .clip(D.shape(9.dp))
            .clickable(role = Role.Checkbox, onClick = onClick),
        shape = D.shape(9.dp),
        color = if (selected) tint else G.surfaceSubtle.copy(alpha = 0.72f),
        border = BorderStroke(if (selected) 1.dp else 0.75.dp, if (selected) accent.copy(alpha = 0.5f) else G.border),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            AgentAppIcon(engine = engine, size = 14.dp)
            Spacer(Modifier.width(4.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) accent else G.inkMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (selected) {
                Spacer(Modifier.width(3.dp))
                Icon(GaliaisIcons.Check, contentDescription = null, tint = accent, modifier = Modifier.size(11.dp))
            }
        }
    }
}

/** 顶部当前路由总览条：一屏展示 Codex / Claude / Antigravity 当前实际生效的默认服务商或官方通道。 */
@Composable
internal fun ActiveProviderRoutingOverview(
    codexLabel: String,
    codexCustom: Boolean,
    claudeLabel: String,
    claudeCustom: Boolean,
    agyLabel: String,
    agyCustom: Boolean,
) {
    val agyEngine = remember { EngineKind.of("antigravity") }
    CrispCard(padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)) {
        Text("当前默认路由", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RoutingOverviewTile(EngineKind.CODEX, "Codex", codexLabel, codexCustom, G.codex, Modifier.weight(1f))
            RoutingOverviewTile(EngineKind.CLAUDE, "Claude", claudeLabel, claudeCustom, G.claude, Modifier.weight(1f))
            RoutingOverviewTile(agyEngine, "Antigravity", agyLabel, agyCustom, G.accent, Modifier.weight(1f))
        }
    }
}

@Composable
private fun RoutingOverviewTile(
    engine: EngineKind,
    engineLabel: String,
    targetLabel: String,
    isCustom: Boolean,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = D.shape(9.dp),
        color = G.surfaceSubtle,
        border = BorderStroke(D.hairline, if (isCustom) accent.copy(alpha = 0.28f) else G.border),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                AgentAppIcon(engine = engine, size = 13.dp)
                Text(engineLabel, style = MaterialTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(
                targetLabel,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (isCustom) FontWeight.SemiBold else FontWeight.Normal,
                color = if (isCustom) accent else G.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 带边框、计数徽章与清晰层次的折叠分组卡，取代裸露的 Collapsible 行，保留标题文案与零水波纹交互。 */
@Composable
internal fun ProviderAccordionCard(
    title: String,
    subtitle: String? = null,
    badge: String? = null,
    icon: ImageVector? = null,
    initiallyOpen: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    var open by remember { mutableStateOf(initiallyOpen) }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = D.shape(13.dp),
        color = G.surface,
        border = BorderStroke(D.borderWidth, if (open) G.borderStrong else G.border),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(interactionSource = null, indication = null, role = Role.Button) { open = !open }
                    .padding(horizontal = 13.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (icon != null) {
                    Icon(icon, contentDescription = null, tint = if (open) G.accent else G.inkMuted, modifier = Modifier.size(15.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium,
                        color = G.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = G.inkSubtle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (!badge.isNullOrBlank()) {
                    Text(
                        badge,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = G.accent,
                        modifier = Modifier
                            .clip(D.chipShape)
                            .background(G.accentContainer)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
                AnimatedChevron(expanded = open, tint = G.inkSubtle, size = 14.dp)
            }
            AnimatedExpandable(expanded = open) {
                Column(Modifier.fillMaxWidth()) {
                    Hairline()
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(13.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        content = content,
                    )
                }
            }
        }
    }
}

/** 轻量卡内操作按钮（用于服务商卡片底部：拉取模型 / 实测 Ping / 编辑）。 */
@Composable
internal fun ProviderFooterAction(
    icon: ImageVector,
    label: String,
    loading: Boolean = false,
    enabled: Boolean = true,
    tint: Color = G.inkMuted,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(D.shape(8.dp))
            .clickable(enabled = enabled && !loading, role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (loading) {
            StatusProgressArc(G.accent, size = 12.5.dp, strokeWidth = 1.5.dp)
        } else {
            Icon(icon, contentDescription = null, tint = if (enabled) tint else G.inkSubtle, modifier = Modifier.size(13.dp))
        }
        Spacer(Modifier.width(4.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = if (enabled && !loading) tint else G.inkSubtle,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}


@Composable
internal fun AgentMultiAccountPoolCard(
    app: com.galiais.agent.GaliaisApplication,
    agentId: String,
    refreshTrigger: Int = 0,
    onAccountChanged: () -> Unit = {},
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val accountVersion by app.conversations.hub.accountSwitchVersion.collectAsState()
    val scope = rememberCoroutineScope()
    var poolJson by remember(agentId) { mutableStateOf<org.json.JSONObject?>(null) }
    var quotaJson by remember(agentId) { mutableStateOf<org.json.JSONObject?>(null) }
    var busy by remember { mutableStateOf(false) }
    var quotaLoading by remember(agentId) { mutableStateOf(false) }
    var forceNextQuotaRefresh by remember(agentId) { mutableStateOf(false) }
    var lastObservedAccountVersion by remember(agentId) { mutableLongStateOf(accountVersion) }
    var localTick by remember { mutableIntStateOf(0) }
    var showSaveSheet by remember { mutableStateOf(false) }
    var showAddSheet by remember { mutableStateOf(false) }
    var showBackupSheet by remember { mutableStateOf(false) }
    var editingAccount by remember { mutableStateOf<org.json.JSONObject?>(null) }
    var removingAccount by remember { mutableStateOf<Pair<String, String>?>(null) }

    fun refreshAfterMutation(forceQuota: Boolean = true) {
        quotaJson = null
        invalidateUsageQuotaCache()
        forceNextQuotaRefresh = forceQuota
        localTick++
        onAccountChanged()
    }

    LaunchedEffect(runtime.ready, agentId, refreshTrigger, localTick, accountVersion) {
        if (!runtime.ready) {
            poolJson = null
            quotaJson = null
            quotaLoading = false
            return@LaunchedEffect
        }
        val accountChanged = accountVersion != lastObservedAccountVersion
        lastObservedAccountVersion = accountVersion
        if (accountChanged) {
            quotaJson = null
        }
        val forceLive = forceNextQuotaRefresh || accountChanged
        forceNextQuotaRefresh = false
        runCatching {
            val res = app.conversations.hub.listAccountPools(agentId)
            poolJson = res.optJSONObject("pool")
        }
        quotaLoading = true
        try {
            runCatching {
                val qRes = app.conversations.hub.refreshAccountQuotas(
                    agentId = agentId,
                    fast = false,
                    force = forceLive,
                )
                quotaJson = qRes.optJSONObject("quotas")?.optJSONObject(agentId)
                qRes.optJSONObject("pools")?.optJSONObject(agentId)?.let { poolJson = it }
            }
        } finally {
            quotaLoading = false
        }
    }

    if (!runtime.ready) return
    val accountsArr = poolJson?.optJSONArray("accounts")
    val accountList = remember(poolJson) {
        buildList {
            if (accountsArr != null) {
                for (i in 0 until accountsArr.length()) {
                    accountsArr.optJSONObject(i)?.let { add(it) }
                }
            }
        }
    }
    val pendingSwitch = poolJson?.optJSONObject("pendingSwitch")
    val hasLastBackup = poolJson?.optBoolean("hasLastBackup", false) == true
    val liveObj = poolJson?.optJSONObject("live")
    val liveExists = liveObj?.optBoolean("exists", false) == true
    val activeSlot = remember(accountList) { accountList.firstOrNull { it.optBoolean("isActive") } }
    val switchableCount = remember(accountList) {
        accountList.count { !it.optBoolean("isActive") && !it.optBoolean("disabled") && !it.optBoolean("needsReauth") && it.optBoolean("hasSavedBundle", true) }
    }
    val accent = when (agentId) {
        "codex" -> G.codex
        "claude" -> G.claude
        else -> G.accent
    }
    val tint = when (agentId) {
        "codex" -> G.codexTint
        "claude" -> G.claudeTint
        else -> G.accentContainer
    }

    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    val liveTierLabel = accountTierLabel(
                        liveObj?.cleanStr("tier")
                            ?: activeSlot?.cleanStr("tier")
                            ?: activeSlot?.optJSONObject("quota")?.cleanStr("tier")
                            ?: quotaJson?.cleanStr("tier"),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "多账号池与额度",
                            style = MaterialTheme.typography.titleSmall,
                            color = G.ink,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (liveTierLabel.isNotEmpty()) {
                            val (tierFg, tierBg) = when (accountTierTone(liveTierLabel)) {
                                AccountTierTone.PREMIUM -> G.warning to G.warningTint
                                AccountTierTone.PAID -> accent to tint
                                AccountTierTone.STANDARD -> G.inkMuted to G.surfaceSubtle
                            }
                            TagPill(liveTierLabel, fg = tierFg, bg = tierBg)
                        }
                        if (accountList.isNotEmpty()) {
                            TagPill("${accountList.size} 个", fg = G.inkMuted, bg = G.surfaceSubtle)
                        }
                    }
                    val liveSummary = buildString {
                        val email = liveObj?.cleanStr("email")
                        val modeLabel = accountAuthModeLabel(liveObj?.cleanStr("authMode"))
                        val hash = liveObj?.cleanStr("credHash")?.take(8)
                        when {
                            email != null -> append("当前凭据：$email")
                            liveExists -> append("当前凭据已生效")
                            else -> append("未检测到在用凭据")
                        }
                        if (liveExists && liveTierLabel.isNotEmpty()) append(" · $liveTierLabel")
                        if (liveExists && modeLabel.isNotBlank()) append(" · $modeLabel")
                        if (hash != null) append(" · $hash")
                    }
                    Text(liveSummary, style = MaterialTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (switchableCount > 0) {
                    CompactActionButton(
                        text = "下一号",
                        enabled = !busy,
                        onClick = {
                            busy = true
                            scope.launch {
                                runCatching { app.conversations.hub.switchNextAccount(agentId) }
                                    .onSuccess { res ->
                                        val nextKey = res.cleanStr("activeKey").orEmpty()
                                        app.conversations.notify(if (nextKey.isNotBlank()) "已轮换至：$nextKey" else "已轮换至下一可用账号")
                                        refreshAfterMutation(forceQuota = true)
                                    }
                                    .onFailure { app.conversations.notify("轮换失败：${it.message}") }
                                busy = false
                            }
                        },
                    )
                }
                TagPill(
                    text = if (busy || quotaLoading) "同步中…" else "刷新额度",
                    fg = accent,
                    bg = tint,
                    onClick = if (!busy && !quotaLoading) ({
                        busy = true
                        quotaLoading = true
                        scope.launch {
                            try {
                                runCatching {
                                    app.conversations.hub.refreshAccountQuotas(
                                        agentId = agentId,
                                        fast = false,
                                        force = true,
                                    )
                                }.onSuccess { qRes ->
                                    quotaJson = qRes.optJSONObject("quotas")?.optJSONObject(agentId)
                                    qRes.optJSONObject("pools")?.optJSONObject(agentId)?.let { poolJson = it }
                                }
                            } finally {
                                busy = false
                                quotaLoading = false
                            }
                        }
                    }) else null,
                )
            }

            if (pendingSwitch != null) {
                val expectedMail = pendingSwitch.cleanStr("expectedEmail")
                val pendingAlias = pendingSwitch.cleanStr("alias")
                val remainSec = pendingSwitch.optInt("remainingSec", 0)
                val pendingHint = buildString {
                    append("已备份原账号")
                    if (expectedMail != null) append("，请登录 $expectedMail")
                    else if (pendingAlias != null) append("，请为「$pendingAlias」完成登录")
                    else append("，请完成新账号登录")
                    if (remainSec > 0) append("，剩余 ${remainSec / 60}分${remainSec % 60}秒")
                }
                Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.warningTint) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text(pendingHint, style = MaterialTheme.typography.labelSmall, color = G.warning)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TagPill("确认入池", fg = G.onAccent, bg = accent, onClick = {
                                scope.launch {
                                    runCatching { app.conversations.hub.completeAccountAdd(agentId) }
                                        .onSuccess { res ->
                                            if (res.optBoolean("ok")) {
                                                app.conversations.notify("新账号已入池")
                                                refreshAfterMutation(forceQuota = true)
                                            } else {
                                                app.conversations.notify(res.cleanStr("error") ?: "未检测到新凭据")
                                            }
                                        }
                                        .onFailure { app.conversations.notify("入池失败：${it.message}") }
                                }
                            })
                            CompactActionButton(text = "回滚原账号", danger = true, onClick = {
                                scope.launch {
                                    runCatching { app.conversations.hub.rollbackAccountAdd(agentId) }
                                        .onSuccess {
                                            app.conversations.notify("已回滚恢复原账号凭据")
                                            refreshAfterMutation(forceQuota = true)
                                        }
                                        .onFailure { app.conversations.notify("回滚失败：${it.message}") }
                                }
                            })
                        }
                    }
                }
            }

            if (accountList.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    accountList.forEach { acc ->
                        val key = acc.cleanStr("key") ?: return@forEach
                        val email = acc.cleanStr("email")
                        val alias = acc.cleanStr("alias") ?: email ?: key
                        val slotQuota = acc.optJSONObject("quota")
                        val tierLabel = accountTierLabel(acc.cleanStr("tier") ?: slotQuota?.cleanStr("tier"))
                        val note = acc.cleanStr("note")
                        val authLabel = accountAuthModeLabel(acc.cleanStr("authMode"))
                        val isActive = acc.optBoolean("isActive")
                        val disabled = acc.optBoolean("disabled")
                        val needsReauth = acc.optBoolean("needsReauth")
                        val tokenExpired = acc.optBoolean("tokenExpired")
                        val tokenExpiringSoon = acc.optBoolean("tokenExpiringSoon")
                        val hasBundle = acc.optBoolean("hasSavedBundle", true)
                        val priority = acc.optInt("priority", 0)
                        val slot5h = if (slotQuota != null && slotQuota.has("fiveHourUsedPercent") && !slotQuota.isNull("fiveHourUsedPercent")) {
                            slotQuota.optInt("fiveHourUsedPercent", -1)
                        } else -1
                        val slot7d = if (slotQuota != null && slotQuota.has("weeklyUsedPercent") && !slotQuota.isNull("weeklyUsedPercent")) {
                            slotQuota.optInt("weeklyUsedPercent", -1)
                        } else -1

                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = D.shape(9.dp),
                            color = if (isActive) tint.copy(alpha = 0.55f) else G.surfaceSubtle,
                            border = BorderStroke(D.borderWidth, if (isActive) accent.copy(alpha = 0.45f) else G.border),
                        ) {
                            Column(
                                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Text(alias, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = if (disabled) G.inkSubtle else G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            if (isActive) TagPill("当前使用", fg = accent, bg = G.surface)
                                            if (tierLabel.isNotEmpty()) {
                                                val (tierFg, tierBg) = when (accountTierTone(tierLabel)) {
                                                    AccountTierTone.PREMIUM -> G.warning to G.warningTint
                                                    AccountTierTone.PAID -> accent to tint
                                                    AccountTierTone.STANDARD -> G.inkMuted to G.surface
                                                }
                                                TagPill(tierLabel, fg = tierFg, bg = tierBg)
                                            }
                                            if (priority > 0) TagPill("优先", fg = accent, bg = tint)
                                            if (authLabel.isNotBlank()) TagPill(authLabel, fg = G.inkMuted, bg = G.surface)
                                            if (disabled) TagPill("已停用", fg = G.inkMuted, bg = G.surface)
                                            if (needsReauth || !hasBundle) TagPill("需重登", fg = G.danger, bg = G.dangerTint)
                                            else if (tokenExpired) TagPill("令牌待刷新", fg = G.warning, bg = G.warningTint)
                                            else if (tokenExpiringSoon) TagPill("即将刷新", fg = G.warning, bg = G.warningTint)
                                        }
                                        val subLine = buildList {
                                            if (email != null && !email.equals(alias, ignoreCase = true)) add(email)
                                            if (note != null) add(note)
                                            if (slot5h >= 0) add("5h 已用 $slot5h%")
                                            if (slot7d >= 0) add("7d 已用 $slot7d%")
                                        }.joinToString(" · ")
                                        if (subLine.isNotBlank()) {
                                            Text(subLine, style = MaterialTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                    if (!isActive && !disabled && !needsReauth && hasBundle) {
                                        TagPill("快切", fg = G.onAccent, bg = accent, onClick = if (!busy) ({
                                            busy = true
                                            scope.launch {
                                                runCatching { app.conversations.hub.switchAccount(agentId, key) }
                                                    .onSuccess {
                                                        app.conversations.notify("已切换至账号：$alias")
                                                        refreshAfterMutation(forceQuota = true)
                                                    }
                                                    .onFailure { app.conversations.notify("切换已拦截：${it.message}") }
                                                busy = false
                                            }
                                        }) else null)
                                    }
                                }
                                SolActionStrip(spacing = 6.dp) {
                                    CompactActionButton(text = "编辑", ghost = true, enabled = !busy, onClick = { editingAccount = acc })
                                    CompactActionButton(
                                        text = if (disabled) "启用" else "停用",
                                        ghost = true,
                                        enabled = !busy && !isActive,
                                        onClick = {
                                            busy = true
                                            scope.launch {
                                                runCatching { app.conversations.hub.updateAccount(agentId, key, disabled = !disabled) }
                                                    .onSuccess {
                                                        app.conversations.notify(if (disabled) "已启用账号：$alias" else "已停用账号：$alias")
                                                        localTick++
                                                    }
                                                    .onFailure { app.conversations.notify("更新失败：${it.message}") }
                                                busy = false
                                            }
                                        },
                                    )
                                    CompactActionButton(
                                        text = "移除",
                                        danger = true,
                                        ghost = true,
                                        enabled = !busy,
                                        onClick = { removingAccount = key to alias },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                TagPill("保存当前凭据", fg = accent, bg = tint, onClick = { showSaveSheet = true })
                CompactActionButton(text = "新增隔离账号", enabled = !busy, onClick = { showAddSheet = true })
                CompactActionButton(text = "备份与导入", enabled = !busy, onClick = { showBackupSheet = true })
                if (!liveExists && hasLastBackup && pendingSwitch == null) {
                    CompactActionButton(
                        text = "恢复上次备份",
                        tonal = true,
                        enabled = !busy,
                        onClick = {
                            busy = true
                            scope.launch {
                                runCatching { app.conversations.hub.restoreLastAccountBackup(agentId) }
                                    .onSuccess {
                                        app.conversations.notify("已恢复上次备份的账号凭据")
                                        refreshAfterMutation(forceQuota = true)
                                    }
                                    .onFailure { app.conversations.notify("恢复失败：${it.message}") }
                                busy = false
                            }
                        },
                    )
                }
            }

            if (quotaLoading && quotaJson == null) {
                Hairline()
                Text("正在同步当前账号实时额度…", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
            }
            quotaJson?.let { q ->
                Hairline()
                val quotaWindows = parseAntigravityUsageWindows(q)
                val qEmail = q.cleanStr("email")
                val qTier = accountTierLabel(q.cleanStr("tier") ?: activeSlot?.cleanStr("tier"))
                if (quotaWindows.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (qEmail != null || qTier.isNotEmpty()) {
                            val headerText = buildString {
                                append("当前账号云端额度")
                                if (qEmail != null) append(" · $qEmail")
                                if (qTier.isNotEmpty()) append(" · $qTier")
                            }
                            Text(headerText, style = MaterialTheme.typography.labelSmall, color = G.inkSubtle)
                        }
                        quotaWindows.forEach { rl ->
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(rl.label, style = MaterialTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.weight(1f))
                                    Text(
                                        rl.formattedPercent() + (rl.resetsAt?.let { " · 重置 $it" } ?: ""),
                                        fontFamily = Mono,
                                        fontSize = 11.sp,
                                        color = if (rl.usedPercent >= 85) G.danger else G.inkMuted,
                                    )
                                }
                                SolLinearProgress(
                                    progress = rl.progressFraction(),
                                    modifier = Modifier.fillMaxWidth(),
                                    color = if (rl.usedPercent >= 85) G.danger else if (rl.usedPercent >= 65) G.warning else accent,
                                    trackColor = G.surfaceSubtle,
                                    height = 5.dp,
                                    shape = CircleShape,
                                )
                            }
                        }
                    }
                }
                val fivePct = if (q.has("fiveHourUsedPercent") && !q.isNull("fiveHourUsedPercent")) q.optInt("fiveHourUsedPercent", -1) else -1
                val weekPct = if (q.has("weeklyUsedPercent") && !q.isNull("weeklyUsedPercent")) q.optInt("weeklyUsedPercent", -1) else -1
                val fiveTok = q.optLong("fiveHourTokens", 0L)
                val fiveReq = q.optInt("fiveHourRequests", 0)
                val weekTok = q.optLong("weeklyTokens", 0L)
                val weekReq = q.optInt("weeklyRequests", 0)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Surface(Modifier.weight(1f), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("5 小时窗口", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle)
                            Text(
                                if (fivePct >= 0) "已用 $fivePct% · 剩余 ${100 - fivePct}%" else "${fiveReq} 次请求",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (fivePct >= 85) G.danger else G.ink,
                            )
                            Text("累计 ${formatCompactTokens(fiveTok)} tok", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                        }
                    }
                    Surface(Modifier.weight(1f), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("7 天周窗口", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle)
                            Text(
                                if (weekPct >= 0) "已用 $weekPct% · 剩余 ${100 - weekPct}%" else "${weekReq} 次请求",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (weekPct >= 85) G.danger else G.ink,
                            )
                            Text("累计 ${formatCompactTokens(weekTok)} tok", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                        }
                    }
                }
            }
        }
    }

    if (showSaveSheet) {
        AccountPoolSaveCurrentSheet(
            app = app,
            agentId = agentId,
            initialAlias = activeSlot?.cleanStr("alias") ?: liveObj?.cleanStr("email").orEmpty(),
            initialNote = activeSlot?.cleanStr("note").orEmpty(),
            onDismiss = { showSaveSheet = false },
            onSaved = {
                showSaveSheet = false
                refreshAfterMutation(forceQuota = false)
            },
        )
    }

    if (showAddSheet) {
        AccountPoolAddSheet(
            app = app,
            agentId = agentId,
            onDismiss = { showAddSheet = false },
            onPrepared = {
                showAddSheet = false
                refreshAfterMutation(forceQuota = false)
            },
        )
    }

    editingAccount?.let { acc ->
        val slotKey = acc.cleanStr("key")
        if (slotKey != null) {
            AccountPoolEditSheet(
                app = app,
                agentId = agentId,
                slotKey = slotKey,
                initialAlias = acc.cleanStr("alias") ?: acc.cleanStr("email") ?: slotKey,
                initialNote = acc.cleanStr("note").orEmpty(),
                initialDisabled = acc.optBoolean("disabled"),
                initialPriority = acc.optInt("priority", 0),
                onDismiss = { editingAccount = null },
                onSaved = {
                    editingAccount = null
                    localTick++
                },
            )
        }
    }

    if (showBackupSheet) {
        AccountPoolBackupImportSheet(
            app = app,
            agentId = agentId,
            onDismiss = { showBackupSheet = false },
            onImported = {
                showBackupSheet = false
                refreshAfterMutation(forceQuota = true)
            },
        )
    }

    removingAccount?.let { (slotKey, slotAlias) ->
        GaliaisConfirmDialog(
            title = "移除账号「$slotAlias」",
            message = "将从保险库删除该账号的本地凭据备份；若为当前使用账号，会同时退出实时登录状态。",
            confirmText = "确认移除",
            danger = true,
            onConfirm = {
                removingAccount = null
                busy = true
                scope.launch {
                    runCatching { app.conversations.hub.removeAccount(agentId, slotKey) }
                        .onSuccess {
                            app.conversations.notify("已移除账号：$slotAlias")
                            refreshAfterMutation(forceQuota = false)
                        }
                        .onFailure { app.conversations.notify("移除失败：${it.message}") }
                    busy = false
                }
            },
            onDismiss = { removingAccount = null },
        )
    }
}

private fun formatCompactTokens(tokens: Long): String = when {
    tokens >= 1_000_000L -> String.format(java.util.Locale.US, "%.2fM", tokens / 1_000_000.0)
    tokens >= 1_000L -> String.format(java.util.Locale.US, "%.1fK", tokens / 1_000.0)
    else -> tokens.toString()
}

@Composable
internal fun AgyHiddenModelRouterCard(
    app: com.galiais.agent.GaliaisApplication,
    onChanged: () -> Unit = {},
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val scope = rememberCoroutineScope()
    var cfgJson by remember { mutableStateOf<org.json.JSONObject?>(null) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(runtime.ready) {
        if (!runtime.ready) {
            cfgJson = null
            return@LaunchedEffect
        }
        runCatching {
            val res = app.conversations.hub.getAgyHiddenRouterConfig()
            cfgJson = res.optJSONObject("config")
        }
    }

    if (!runtime.ready) return
    val enabled = cfgJson?.optBoolean("enabled", true) ?: true
    val running = cfgJson?.optBoolean("running", false) ?: false
    val endpoint = cfgJson?.cleanStr("endpoint").orEmpty()
    val overrideTarget = cfgJson?.cleanStr("overrideAllModelsTo").orEmpty()
    val hiddenArr = cfgJson?.optJSONArray("hiddenModels")
    val hiddenList = remember(cfgJson) {
        buildList {
            if (hiddenArr != null) {
                for (i in 0 until hiddenArr.length()) {
                    hiddenArr.optJSONObject(i)?.let { add(it) }
                }
            }
        }
    }

    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("隐藏模型路由", style = MaterialTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                        TagPill(
                            text = if (enabled && running) "运行中" else if (enabled) "已启用" else "已关闭",
                            fg = if (enabled) G.success else G.inkMuted,
                            bg = if (enabled) G.successTint else G.surfaceSubtle,
                        )
                    }
                    Text(
                        if (endpoint.isNotBlank()) "路由网关：$endpoint"
                        else "自动解锁 Argon / Hydrogen / Carbon / Neon / Opus 5.5",
                        style = MaterialTheme.typography.labelSmall,
                        color = G.inkMuted,
                    )
                }
                GaliaisSwitch(
                    checked = enabled,
                    onCheckedChange = { next ->
                        if (busy) return@GaliaisSwitch
                        busy = true
                        scope.launch {
                            runCatching {
                                val res = app.conversations.hub.updateAgyHiddenRouterConfig(org.json.JSONObject().put("enabled", next))
                                cfgJson = res.optJSONObject("config")
                                onChanged()
                            }
                            busy = false
                        }
                    },
                )
            }

            if (enabled && hiddenList.isNotEmpty()) {
                Text("路由模式（按会话模型可在对话中自选）：", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SelectableChip(
                        text = "按会话所选模型",
                        selected = overrideTarget.isBlank(),
                        onClick = {
                            scope.launch {
                                runCatching {
                                    val res = app.conversations.hub.updateAgyHiddenRouterConfig(org.json.JSONObject().put("overrideAllModelsTo", ""))
                                    cfgJson = res.optJSONObject("config")
                                }
                            }
                        },
                    )
                    hiddenList.forEach { m ->
                        val id = m.cleanStr("id") ?: return@forEach
                        val badge = m.cleanStr("badge") ?: m.cleanStr("name") ?: id
                        val active = overrideTarget.equals(id, ignoreCase = true) ||
                            overrideTarget.equals(m.cleanStr("placeholderId"), ignoreCase = true)
                        SelectableChip(
                            text = badge,
                            selected = active,
                            onClick = {
                                scope.launch {
                                    runCatching {
                                        val res = app.conversations.hub.updateAgyHiddenRouterConfig(org.json.JSONObject().put("overrideAllModelsTo", id))
                                        cfgJson = res.optJSONObject("config")
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}
