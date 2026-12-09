package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.engine.*

/** 精雕自定义服务商卡片：清晰信息层级（协议头像/名称/延迟/开关 → 主机与摘要 → 模型横向滚动条 → 三引擎绑定 → 紧凑操作栏）。 */
@Composable
internal fun CustomProviderListCard(
    provider: CustomProvider,
    index: Int,
    totalCount: Int,
    isCodex: Boolean,
    isClaude: Boolean,
    isAgy: Boolean,
    activePluginProtocols: Set<String>,
    runtimeReady: Boolean,
    busyAction: String?, // null | "fetch" | "ping" | "balance"
    status: ProviderTestResult?,
    health: ProviderHealthSnapshot?,
    balance: ProviderBalanceSnapshot? = null,
    onEdit: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onFetchModels: () -> Unit,
    onPing: () -> Unit,
    onRefreshBalance: () -> Unit = {},
    onCopyShareLink: () -> Unit = {},
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDuplicate: () -> Unit,
    onResetCooldowns: () -> Unit,
    onDelete: () -> Unit,
    onDismissStatus: () -> Unit,
    onToggleCodex: () -> Unit,
    onToggleClaude: () -> Unit,
    onToggleAgy: () -> Unit,
) {
    var menuOpen by remember(provider.id) { mutableStateOf(false) }
    val busy = busyAction != null
    val missingPluginProto = provider.customProtocolId.startsWith("plugin:") &&
        provider.customProtocolId.lowercase() !in activePluginProtocols
    val missingKey = provider.authMode != ProviderAuthMode.NONE && !provider.hasApiKey
    val hasWarning = missingKey || missingPluginProto || health?.hasCoolingKeys == true
    val hostLabel = remember(provider.baseUrl) { formatProviderHost(provider.baseUrl) }

    val (keyLabel, keyColor) = when {
        provider.authMode == ProviderAuthMode.NONE -> "免密钥" to G.inkSubtle
        provider.keyPoolCount > 1 -> "${provider.keyPoolCount} 密钥池" to G.success
        provider.hasApiKey -> "密钥就绪" to G.success
        else -> "未填密钥" to G.warning
    }

    CrispCard(
        padding = PaddingValues(0.dp),
        borderColor = when {
            !provider.enabled -> G.border
            hasWarning -> G.warning.copy(alpha = 0.42f)
            isCodex || isClaude || isAgy -> G.borderStrong
            else -> G.border
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onEdit)
                .padding(start = 14.dp, end = 14.dp, top = 13.dp, bottom = if (runtimeReady) 8.dp else 13.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            // 1. 头部：协议头像 + 名称/状态点/主机 + 延迟徽章 + 启用开关 + 菜单
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ProviderBrandAvatar(
                    protocol = provider.protocol,
                    customProtocolId = provider.customProtocolId,
                    enabled = provider.enabled,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            provider.name,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (provider.enabled) G.ink else G.inkSubtle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        ProviderStatusDot(enabled = provider.enabled, warning = hasWarning)
                        status?.latencyMs?.takeIf { status.ok }?.let { ms ->
                            val (fg, bg) = when {
                                ms < 1500 -> G.success to G.successTint
                                ms < 3500 -> G.warning to G.warningTint
                                else -> G.danger to G.dangerTint
                            }
                            Text(
                                "${ms}ms",
                                fontFamily = Mono,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = fg,
                                modifier = Modifier.clip(D.chipShape).background(bg).padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                        balance?.takeIf { it.ok && it.display.isNotBlank() }?.let { bal ->
                            Text(
                                bal.display,
                                fontFamily = Mono,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = G.accent,
                                modifier = Modifier
                                    .clip(D.chipShape)
                                    .background(G.accentContainer)
                                    .clickable(enabled = runtimeReady && !busy, role = Role.Button, onClick = onRefreshBalance)
                                    .padding(horizontal = 6.dp, vertical = 1.dp),
                            )
                        }
                    }
                    Text(
                        hostLabel,
                        fontFamily = Mono,
                        fontSize = 12.sp,
                        color = G.inkMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                GaliaisSwitch(checked = provider.enabled, onCheckedChange = onToggleEnabled)
                Box {
                    IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(38.dp)) {
                        Icon(GaliaisIcons.MoreHoriz, contentDescription = "更多操作", tint = G.inkMuted, modifier = Modifier.size(18.dp))
                    }
                    GaliaisDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            GaliaisMenuRow(title = "编辑服务商", onClick = { menuOpen = false; onEdit() })
                            if (runtimeReady && !busy) {
                                GaliaisMenuRow(title = "拉取远端模型", onClick = { menuOpen = false; onFetchModels() })
                                GaliaisMenuRow(title = "实测推理 Ping", onClick = { menuOpen = false; onPing() })
                                if (provider.balanceConfig.mode != "off") {
                                    GaliaisMenuRow(title = "刷新余额", onClick = { menuOpen = false; onRefreshBalance() })
                                }
                            }
                            GaliaisMenuRow(title = "复制安全分享链接", onClick = { menuOpen = false; onCopyShareLink() })
                            if (totalCount > 1 && index > 0) {
                                GaliaisMenuRow(title = "上移", onClick = { menuOpen = false; onMoveUp() })
                            }
                            if (totalCount > 1 && index < totalCount - 1) {
                                GaliaisMenuRow(title = "下移", onClick = { menuOpen = false; onMoveDown() })
                            }
                            GaliaisMenuRow(title = "复制副本", onClick = { menuOpen = false; onDuplicate() })
                            if (runtimeReady && (provider.keyPoolCount > 1 || health?.hasCoolingKeys == true)) {
                                GaliaisMenuRow(title = "重置密钥冷却", onClick = { menuOpen = false; onResetCooldowns() })
                            }
                            GaliaisMenuRow(title = "删除服务商", tintOverride = G.danger, onClick = { menuOpen = false; onDelete() })
                        }
                    }
                }
            }

            // 2. 紧凑单行元信息：协议 · 模型数 · 密钥状态 · 计费/倍率/映射
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    provider.supportedProtocolsSummary(),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    color = G.inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .clip(D.shape(6.dp))
                        .background(G.surfaceSubtle)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
                Text("${provider.models.size} 模型", style = MaterialTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, softWrap = false)
                Text("·", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle, maxLines = 1, softWrap = false)
                Text(keyLabel, style = MaterialTheme.typography.labelSmall, color = keyColor, fontWeight = if (missingKey) FontWeight.Medium else FontWeight.Normal, maxLines = 1, softWrap = false)
                val billingText = provider.billingLabel().takeIf { it.isNotBlank() }
                if (billingText != null) {
                    Text("·", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle, maxLines = 1, softWrap = false)
                    Text(billingText, style = MaterialTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, softWrap = false)
                } else if (provider.billingKind !in setOf("plan", "free") && provider.priceRate != 1.0) {
                    Text("· ${provider.priceRate}x", style = MaterialTheme.typography.labelSmall, color = G.warning, maxLines = 1, softWrap = false)
                }
                if (provider.modelMap.isNotEmpty()) {
                    Text("· 映射 ${provider.modelMap.size}", style = MaterialTheme.typography.labelSmall, color = G.claude, maxLines = 1, softWrap = false)
                }
                if (provider.proxyUrl.equals("direct", true)) {
                    Text("· 直连", style = MaterialTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, softWrap = false)
                } else if (provider.proxyUrl.isNotBlank()) {
                    Text("· 独立代理", style = MaterialTheme.typography.labelSmall, color = G.accent, maxLines = 1, softWrap = false)
                }
                if (provider.insecureTls) {
                    Text("· 自签TLS", style = MaterialTheme.typography.labelSmall, color = G.warning, maxLines = 1, softWrap = false)
                }
                if (provider.forceHttp1) {
                    Text("· H1", style = MaterialTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, softWrap = false)
                }
            }

            if (missingPluginProto) {
                Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.warningTint) {
                    Text(
                        "绑定的插件协议（${provider.customProtocolId}）未加载，请重新启用插件或切换协议",
                        style = MaterialTheme.typography.labelSmall,
                        color = G.warning,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                    )
                }
            }

            if (health?.hasCoolingKeys == true) {
                Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.warningTint) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "${health.coolingCount}/${maxOf(1, health.keyCount)} 个密钥冷却中（约 ${health.maxCooldownSec}s）",
                            style = MaterialTheme.typography.labelSmall,
                            color = G.warning,
                            modifier = Modifier.weight(1f),
                        )
                        TagPill("立即恢复", fg = G.warning, bg = G.surface, onClick = onResetCooldowns)
                    }
                }
            }

            // 3. 单行紧凑已选模型摘要条（不再平铺胶囊列表）
            if (provider.models.isNotEmpty()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = D.shape(8.dp),
                    color = G.surfaceSubtle,
                    border = BorderStroke(D.hairline, G.border),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 9.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            "已选 ${provider.models.size} 个:",
                            style = MaterialTheme.typography.labelSmall,
                            color = G.inkSubtle,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            provider.models.take(2).joinToString(" / ") +
                                if (provider.models.size > 2) " 等 ${provider.models.size} 个模型" else "",
                            fontFamily = Mono,
                            fontSize = 11.sp,
                            color = G.inkMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            // 4. 三引擎默认绑定条
            AgentRouteBindingRow(
                isCodex = isCodex,
                isClaude = isClaude,
                isAgy = isAgy,
                onToggleCodex = onToggleCodex,
                onToggleClaude = onToggleClaude,
                onToggleAgy = onToggleAgy,
            )

            // 5. 测试结果反馈条（支持一键关闭）
            status?.let { res ->
                val (fg, bg) = when {
                    !res.ok -> G.danger to G.dangerTint
                    (res.latencyMs ?: 0) >= 3500 -> G.warning to G.warningTint
                    else -> G.success to G.successTint
                }
                Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = bg) {
                    Row(
                        modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 5.dp, bottom = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(res.message, style = MaterialTheme.typography.labelSmall, color = fg, modifier = Modifier.weight(1f))
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .clickable(interactionSource = null, indication = null, role = Role.Button, onClick = onDismissStatus),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(GaliaisIcons.Close, contentDescription = "关闭提示", tint = fg.copy(alpha = 0.75f), modifier = Modifier.size(11.dp))
                        }
                    }
                }
            }

            // 6. 底部紧凑动作栏
            if (runtimeReady) {
                Hairline()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    ProviderFooterAction(
                        icon = GaliaisIcons.Download,
                        label = if (busyAction == "fetch") "拉取中…" else "拉取模型",
                        loading = busyAction == "fetch",
                        enabled = !busy,
                        onClick = onFetchModels,
                        modifier = Modifier.weight(1f),
                    )
                    ProviderFooterAction(
                        icon = GaliaisIcons.Activity,
                        label = if (busyAction == "ping") "测速中…" else "实测 Ping",
                        loading = busyAction == "ping",
                        enabled = !busy,
                        onClick = onPing,
                        modifier = Modifier.weight(1f),
                    )
                    ProviderFooterAction(
                        icon = GaliaisIcons.Edit,
                        label = "编辑配置",
                        enabled = !busy,
                        tint = G.accent,
                        onClick = onEdit,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/** 路由组卡片：编号流水线节点列表 + 三引擎默认绑定条。 */
@Composable
internal fun RoutingGroupListCard(
    group: RoutingGroup,
    resolveProvider: (String) -> CustomProvider?,
    activePluginProtocols: Set<String>,
    isCodex: Boolean,
    isClaude: Boolean,
    isAgy: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onToggleCodex: () -> Unit,
    onToggleClaude: () -> Unit,
    onToggleAgy: () -> Unit,
) {
    var menuOpen by remember(group.id) { mutableStateOf(false) }
    CrispCard(padding = PaddingValues(0.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onEdit).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ProviderBrandAvatar(protocol = ProviderProtocol.OPENAI_CHAT, isRoutingGroup = true)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(group.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${group.strategyLabel()} · ${group.targets.size} 个节点", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                }
                TagPill(group.strategyLabel(), fg = G.accent, bg = G.accentContainer)
                Box {
                    IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(38.dp)) {
                        Icon(GaliaisIcons.MoreHoriz, contentDescription = "更多操作", tint = G.inkMuted, modifier = Modifier.size(18.dp))
                    }
                    GaliaisDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            GaliaisMenuRow(title = "编辑路由组", onClick = { menuOpen = false; onEdit() })
                            GaliaisMenuRow(title = "删除路由组", tintOverride = G.danger, onClick = { menuOpen = false; onDelete() })
                        }
                    }
                }
            }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = D.shape(10.dp),
                color = G.surfaceSubtle,
                border = BorderStroke(D.hairline, G.border),
            ) {
                Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    group.targets.forEachIndexed { idx, t ->
                        val p = resolveProvider(t.providerId)
                        val pName = p?.name ?: t.providerId
                        val missingKey = p != null && p.authMode != ProviderAuthMode.NONE && !p.hasApiKey
                        val missingPluginProto = p != null && p.customProtocolId.startsWith("plugin:") &&
                            p.customProtocolId.lowercase() !in activePluginProtocols
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            Box(
                                modifier = Modifier.size(18.dp).clip(CircleShape).background(G.surface),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("${idx + 1}", fontFamily = Mono, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = G.inkMuted)
                            }
                            Text(
                                "$pName / ${t.model}",
                                fontFamily = Mono,
                                fontSize = 12.sp,
                                color = if (p == null || !p.enabled) G.inkSubtle else G.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (group.strategy == "round_robin") {
                                TagPill("${t.weight}x", fg = G.accent, bg = G.accentContainer)
                            }
                            when {
                                p == null -> TagPill("已删除", fg = G.danger, bg = G.dangerTint)
                                !p.enabled -> TagPill("已停用", fg = G.warning, bg = G.warningTint)
                                missingPluginProto -> TagPill("协议未加载", fg = G.warning, bg = G.warningTint)
                                missingKey -> TagPill("缺密钥", fg = G.warning, bg = G.warningTint)
                            }
                        }
                    }
                }
            }

            AgentRouteBindingRow(
                isCodex = isCodex,
                isClaude = isClaude,
                isAgy = isAgy,
                onToggleCodex = onToggleCodex,
                onToggleClaude = onToggleClaude,
                onToggleAgy = onToggleAgy,
            )
        }
    }
}
