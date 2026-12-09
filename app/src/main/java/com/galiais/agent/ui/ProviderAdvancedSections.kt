package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.engine.*

/** 网络传输、TLS 容错、防截断与鉴权自学习折叠卡（解决一切刁钻中转站/内网网关问题）。 */
@Composable
internal fun ProviderNetworkResilienceSection(
    proxyUrl: String,
    onProxyUrlChange: (String) -> Unit,
    proxyError: String?,
    forceHttp1: Boolean,
    onForceHttp1Change: (Boolean) -> Unit,
    insecureTls: Boolean,
    onInsecureTlsChange: (Boolean) -> Unit,
    timeoutSecText: String,
    onTimeoutSecChange: (String) -> Unit,
    maxImagesText: String,
    onMaxImagesChange: (String) -> Unit,
    customUserAgent: String,
    onCustomUserAgentChange: (String) -> Unit,
    passReplyHeadersText: String,
    onPassReplyHeadersChange: (String) -> Unit,
    anthropicAuthFallback: Boolean,
    onAnthropicAuthFallbackChange: (Boolean) -> Unit,
    learnedAnthropicAuth: String,
    onClearLearnedAuth: () -> Unit,
) {
    val activeCount = listOf(
        proxyUrl.isNotBlank(),
        forceHttp1,
        insecureTls,
        (timeoutSecText.toIntOrNull() ?: 0) > 0,
        (maxImagesText.toIntOrNull() ?: 0) > 0,
        customUserAgent.isNotBlank(),
        passReplyHeadersText.isNotBlank(),
        !anthropicAuthFallback,
    ).count { it }

    ProviderAccordionCard(
        title = "网络传输、TLS 与容错兜底",
        subtitle = "独立代理/直连、HTTP/1.1、自签证书、超时、图片上限与响应头透传",
        badge = if (activeCount > 0) "已配 $activeCount 项" else null,
        icon = GaliaisIcons.Globe,
        initiallyOpen = activeCount > 0,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            GaliaisTextField(
                value = proxyUrl,
                onValueChange = { onProxyUrlChange(it.trim()) },
                label = { Text("独立代理地址（留空跟随全局，填 direct 强制直连）") },
                placeholder = { Text("direct / http://127.0.0.1:7890 / socks5://...") },
                isError = proxyError != null,
                supportingText = {
                    Text(proxyError ?: "支持按服务商分流：国内/局域网中转可填 direct 绕过代理", color = if (proxyError != null) G.danger else G.inkMuted)
                },
                singleLine = true,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                modifier = Modifier.fillMaxWidth(),
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                TagPill("跟随全局", fg = if (proxyUrl.isBlank()) G.accent else G.inkMuted, bg = if (proxyUrl.isBlank()) G.accentContainer else G.surfaceSubtle, onClick = { onProxyUrlChange("") })
                TagPill("direct 直连", fg = if (proxyUrl.equals("direct", true)) G.accent else G.inkMuted, bg = if (proxyUrl.equals("direct", true)) G.accentContainer else G.surfaceSubtle, onClick = { onProxyUrlChange("direct") })
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("强制 HTTP/1.1 短连接", style = MaterialTheme.typography.labelMedium, color = G.ink)
                    Text("绕过部分反代 HTTP/2 或长连接复用导致的 EOF / 断流", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                }
                GaliaisSwitch(checked = forceHttp1, onCheckedChange = onForceHttp1Change)
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("允许自签证书（跳过 TLS 校验）", style = MaterialTheme.typography.labelMedium, color = if (insecureTls) G.warning else G.ink)
                    Text("仅用于企业内网/自建反向代理的自签名 HTTPS 证书", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                }
                GaliaisSwitch(checked = insecureTls, onCheckedChange = onInsecureTlsChange)
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("Anthropic 双鉴权头自动兜底学习", style = MaterialTheme.typography.labelMedium, color = G.ink)
                    Text(
                        if (learnedAnthropicAuth.isNotBlank()) "已自动学习该端点鉴权方式：$learnedAnthropicAuth"
                        else "401/403 或双头冲突时自动在 x-api-key 与 Bearer 间切换并记住",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (learnedAnthropicAuth.isNotBlank()) G.success else G.inkMuted,
                    )
                }
                if (learnedAnthropicAuth.isNotBlank()) {
                    CompactActionButton(text = "重置", onClick = onClearLearnedAuth)
                }
                GaliaisSwitch(checked = anthropicAuthFallback, onCheckedChange = onAnthropicAuthFallbackChange)
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GaliaisTextField(
                    value = timeoutSecText,
                    onValueChange = { onTimeoutSecChange(it.filter(Char::isDigit).take(3)) },
                    label = { Text("单次超时(秒)") },
                    placeholder = { Text("0 = 默认") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.weight(1f),
                )
                GaliaisTextField(
                    value = maxImagesText,
                    onValueChange = { onMaxImagesChange(it.filter(Char::isDigit).take(3)) },
                    label = { Text("单次最大图片数") },
                    placeholder = { Text("0 = 不限") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                "部分中转限制单次最多 8 张图（超出报 400）；填写上限后网关将保留最新消息图片、自动折叠最旧历史图。",
                style = MaterialTheme.typography.labelSmall,
                color = G.inkSubtle,
            )

            GaliaisTextField(
                value = customUserAgent,
                onValueChange = onCustomUserAgentChange,
                label = { Text("自定义 User-Agent（可选）") },
                placeholder = { Text("留空使用默认，或由客户端请求头模板填充") },
                singleLine = true,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                modifier = Modifier.fillMaxWidth(),
            )
            GaliaisTextField(
                value = passReplyHeadersText,
                onValueChange = onPassReplyHeadersChange,
                label = { Text("透传上游响应头（逗号分隔，可选）") },
                placeholder = { Text("x-oneapi-request-id, x-trace-id") },
                singleLine = true,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** 余额与额度监控配置卡（支持自动探测 Sub2API / New-API / 主流官方，或自定义 URL + JSONPath 算术公式）。 */
@Composable
internal fun ProviderBalanceConfigSection(
    mode: String,
    onModeChange: (String) -> Unit,
    url: String,
    onUrlChange: (String) -> Unit,
    urlError: String?,
    method: String,
    onMethodChange: (String) -> Unit,
    jsonPath: String,
    onJsonPathChange: (String) -> Unit,
    currency: String,
    onCurrencyChange: (String) -> Unit,
    runtimeReady: Boolean,
    busy: Boolean,
    balancePreview: ProviderBalanceSnapshot?,
    onQueryNow: () -> Unit,
) {
    ProviderAccordionCard(
        title = "余额与额度查询",
        subtitle = when (mode) {
            "custom" -> "自定义 URL 与 JSONPath 算术公式"
            "off" -> "已关闭余额查询"
            else -> "自动探测 Sub2API / New-API / One-API 及主流官方余额"
        },
        badge = balancePreview?.takeIf { it.ok }?.display ?: if (mode == "custom") "自定义" else null,
        icon = GaliaisIcons.Activity,
        initiallyOpen = mode == "custom",
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            SegmentedPillBar(
                options = listOf("auto" to "自动探测", "custom" to "自定义公式", "off" to "关闭"),
                selected = mode,
                onSelect = onModeChange,
            )
            if (mode == "auto") {
                Text(
                    "将自动识别 DeepSeek / Kimi / OpenRouter / SiliconFlow / StepFun，并自动试探中转站的 /v1/usage（Sub2API）与 /api/usage/token（New-API / One-API，自动区分无限令牌）。",
                    style = MaterialTheme.typography.labelSmall,
                    color = G.inkMuted,
                )
            } else if (mode == "custom") {
                GaliaisTextField(
                    value = url,
                    onValueChange = { onUrlChange(it.trim()) },
                    label = { Text("余额查询接口 URL") },
                    placeholder = { Text("https://relay.example.com/api/usage/token") },
                    isError = urlError != null,
                    supportingText = urlError?.let { msg -> { Text(msg, color = G.danger) } },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GaliaisTextField(
                        value = jsonPath,
                        onValueChange = onJsonPathChange,
                        label = { Text("JSONPath 表达式（支持 +-*/）") },
                        placeholder = { Text("\$data.total_available / 500000") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.weight(1.7f),
                    )
                    GaliaisTextField(
                        value = currency,
                        onValueChange = { onCurrencyChange(it.trim().take(8)) },
                        label = { Text("币种") },
                        placeholder = { Text("USD") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.weight(0.8f),
                    )
                }
                SegmentedPillBar(
                    options = listOf("GET" to "GET", "POST" to "POST"),
                    selected = method,
                    onSelect = onMethodChange,
                )
            }
            if (mode != "off" && runtimeReady) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryPillButton("立即查询余额", enabled = !busy, onClick = onQueryNow)
                    balancePreview?.let { bal ->
                        Text(
                            if (bal.ok) "${bal.display}（${bal.source}）" else bal.error.ifBlank { "未获取到余额" },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (bal.ok) G.success else G.inkMuted,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

/** 单条密钥的精细化策略编辑（标签、启停、限定协议、限定模型子集、权重、专属代理）。 */
@Composable
internal fun ProviderKeyMetaItemEditor(
    index: Int,
    maskedKey: String,
    meta: ProviderKeyMeta,
    onChange: (ProviderKeyMeta) -> Unit,
    onRemove: (() -> Unit)? = null,
) {
    var expanded by remember(index) { mutableStateOf(false) }
    val summary = buildList {
        if (!meta.enabled) add("已停用")
        if (meta.protocol.isNotBlank()) add(ProviderProtocol.of(meta.protocol).shortLabel)
        if (meta.models.isNotEmpty()) add("${meta.models.size} 模型")
        if (meta.weight > 1) add("权重 ${meta.weight}")
        if (meta.proxyUrl.isNotBlank()) add("独立代理")
    }.joinToString(" · ")

    Surface(
        Modifier.fillMaxWidth(),
        shape = D.shape(9.dp),
        color = G.surfaceSubtle,
        border = BorderStroke(0.5.dp, if (!meta.enabled) G.warning.copy(alpha = 0.4f) else G.border),
    ) {
        Column(Modifier.padding(horizontal = 9.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        "#${index + 1} ${meta.label.ifBlank { if (index == 0) "主密钥" else "备用密钥" }} · $maskedKey",
                        fontFamily = Mono,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (meta.enabled) G.ink else G.inkSubtle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (summary.isNotBlank()) {
                        Text(summary, style = MaterialTheme.typography.labelSmall, color = G.accent)
                    }
                }
                Text(if (expanded) "收起" else "策略", style = MaterialTheme.typography.labelSmall, color = G.accent)
                if (onRemove != null) {
                    Box(
                        modifier = Modifier.size(22.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onRemove),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(GaliaisIcons.Close, contentDescription = "移除备用密钥", tint = G.inkMuted, modifier = Modifier.size(12.dp))
                    }
                }
            }
            if (expanded) {
                Hairline()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GaliaisTextField(
                        value = meta.label,
                        onValueChange = { onChange(meta.copy(label = it.take(48))) },
                        label = { Text("标签（如 Claude 分组）") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1.4f),
                    )
                    GaliaisTextField(
                        value = meta.weight.toString(),
                        onValueChange = { onChange(meta.copy(weight = it.filter(Char::isDigit).toIntOrNull()?.coerceIn(1, 100) ?: 1)) },
                        label = { Text("权重") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.weight(0.6f),
                    )
                    GaliaisSwitch(checked = meta.enabled, onCheckedChange = { onChange(meta.copy(enabled = it)) })
                }
                AgentOptionChips(
                    title = "限定协议（不选则支持全部）",
                    options = listOf("" to "全部") + ProviderProtocol.entries.map { it.id to it.shortLabel },
                    selected = meta.protocol,
                    onSelect = { onChange(meta.copy(protocol = it.orEmpty())) },
                )
                GaliaisTextField(
                    value = meta.models.joinToString(", "),
                    onValueChange = { raw ->
                        val parsed = raw.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                        onChange(meta.copy(models = parsed))
                    },
                    label = { Text("限定模型子集（逗号分隔，支持 *，留空不限）") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                GaliaisTextField(
                    value = meta.proxyUrl,
                    onValueChange = { onChange(meta.copy(proxyUrl = it.trim())) },
                    label = { Text("该 Key 专属代理（留空继承服务商）") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
