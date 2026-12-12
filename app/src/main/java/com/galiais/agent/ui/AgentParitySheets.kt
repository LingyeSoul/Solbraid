package com.galiais.agent.ui

import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.BackgroundTaskEntry
import com.galiais.agent.engine.ContextGridCell
import com.galiais.agent.engine.ContextUsageBreakdown
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationParentKind
import com.galiais.agent.engine.EngineDiagnosticsReport
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.EngineUsageReport
import com.galiais.agent.engine.MemoryStatusSummary
import com.galiais.agent.engine.PluginReloadResult
import com.galiais.agent.engine.QueuedSubmission
import com.galiais.agent.engine.SubagentDescriptor
import com.galiais.agent.engine.SubagentInspectTarget
import com.galiais.agent.engine.SubagentMessageEntry
import com.galiais.agent.engine.TimelineItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.Locale

private fun formatTokenCount(n: Long): String = when {
    n >= 1_000_000 -> String.format(Locale.ROOT, "%.2fM", n / 1_000_000.0)
    n >= 1_000 -> String.format(Locale.ROOT, "%.1fk", n / 1_000.0)
    else -> n.toString()
}

@Composable
private fun GaliaisTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
) {
    GaliaisTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth(),
        placeholder = { Text(placeholder, color = G.inkSubtle, style = MaterialTheme.typography.bodySmall) },
        singleLine = true,
        shape = D.shape(10.dp),
        colors = galiaisTextFieldColors(),
    )
}

/** 三端统一 `/usage` 实时配额与会话用量面板。 */
@Composable
fun EngineUsageSheet(
    app: GaliaisApplication,
    key: ConversationKey,
    onOpenNativeTui: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var report by remember { mutableStateOf<EngineUsageReport?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    fun reload() {
        scope.launch {
            loading = true
            error = null
            try {
                report = app.conversations.usageReport(key)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                error = e.message ?: "读取配额失败"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(key) { reload() }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 22.dp)
                .heightIn(max = 580.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${key.engine.label} · 用量与配额", style = MaterialTheme.typography.titleLarge, color = G.ink)
                    report?.let { r ->
                        val meta = listOfNotNull(r.planLabel?.uppercase(), r.accountLabel).joinToString(" · ")
                        if (meta.isNotBlank()) Text(meta, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    }
                }
                SecondaryPillButton("刷新", enabled = !loading, onClick = { reload() })
            }

            if (loading) {
                GaliaisProgressBar(progress = null)
                Text("正在查询官方实时配额与会话用量…", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
            } else if (error != null) {
                CrispCard {
                    Text(error!!, style = MaterialTheme.typography.bodySmall, color = G.danger)
                }
            } else {
                val r = report
                if (r != null) {
                    if (r.windows.isNotEmpty()) {
                        CrispCard {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("官方订阅限额窗口", style = MaterialTheme.typography.titleSmall, color = G.ink)
                                r.windows.forEach { w ->
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                            Text(w.label, style = MaterialTheme.typography.bodySmall, color = G.ink, modifier = Modifier.weight(1f))
                                            Text(
                                                w.formattedPercent(),
                                                fontFamily = Mono,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = if (w.usedPercent >= 85) G.danger else G.accent,
                                            )
                                        }
                                        GaliaisProgressBar(progress = w.progressFraction())
                                        w.resetsAt?.let { rst ->
                                            Text("重置时间：$rst", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle)
                                        }
                                    }
                                }
                                r.ordinaryUsageAllowed?.let { allowed ->
                                    Text(
                                        if (allowed) "常规额度状态：可用" else "常规额度状态：已触顶或受限",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (allowed) G.success else G.danger,
                                    )
                                }
                                if (r.spendControlReached) {
                                    Text("已触达组织消费上限，请联系管理员或切换账号", style = MaterialTheme.typography.labelSmall, color = G.danger)
                                }
                                r.creditsSummary?.takeIf { it.isNotBlank() }?.let { summary ->
                                    Text("积分余额：$summary", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                                }
                                if (key.engine.isCodexFamily && r.rateLimitResetCreditCount > 0) {
                                    var consumingCredit by remember { mutableStateOf(false) }
                                    SecondaryPillButton(
                                        text = if (consumingCredit) "重置中…" else "使用配额重置积分（余 ${r.rateLimitResetCreditCount}）",
                                        enabled = !consumingCredit,
                                        onClick = {
                                            scope.launch {
                                                consumingCredit = true
                                                runCatching { app.conversations.codexFor(key.engine).consumeRateLimitResetCredit() }
                                                    .onSuccess {
                                                        app.conversations.notify("已使用配额重置积分")
                                                        reload()
                                                    }
                                                    .onFailure { app.conversations.notify("重置失败：${it.message}") }
                                                consumingCredit = false
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }

                    if (r.g1PromptCredits != null || r.g1FlowCredits != null || r.g1FlexCredits != null) {
                        CrispCard {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Google One AI 积分", style = MaterialTheme.typography.titleSmall, color = G.ink)
                                r.g1PromptCredits?.let { v ->
                                    Text("Prompt 积分：${String.format(Locale.ROOT, "%.0f", v)}", fontFamily = Mono, fontSize = 12.sp, color = G.ink)
                                }
                                r.g1FlowCredits?.let { v ->
                                    Text("Flow 积分：${String.format(Locale.ROOT, "%.0f", v)}", fontFamily = Mono, fontSize = 12.sp, color = G.ink)
                                }
                                r.g1FlexCredits?.let { v ->
                                    Text("Flex 积分：${String.format(Locale.ROOT, "%.0f", v)}", fontFamily = Mono, fontSize = 12.sp, color = G.ink)
                                }
                                r.g1TopUpStatus?.takeIf { it.isNotBlank() }?.let { st ->
                                    Text("充值状态：$st", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                                }
                            }
                        }
                    }

                    CrispCard {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("当前会话统计", style = MaterialTheme.typography.titleSmall, color = G.ink)
                            r.sessionCostUsd?.let { cost ->
                                Text("估算会话费用：$${String.format(Locale.ROOT, "%.4f", cost)}", fontFamily = Mono, fontSize = 12.sp, color = G.ink)
                            }
                            r.sessionTokens?.let { tok ->
                                Text("当前/累计 Token：${formatTokenCount(tok)}", fontFamily = Mono, fontSize = 12.sp, color = G.ink)
                            }
                            if (r.linesAdded > 0 || r.linesRemoved > 0) {
                                Text("代码变更行数：+${r.linesAdded} / -${r.linesRemoved}", fontFamily = Mono, fontSize = 12.sp, color = G.inkMuted)
                            }
                            if (r.apiDurationMs > 0 || r.totalDurationMs > 0) {
                                Text(
                                    "耗时：API ${r.apiDurationMs / 1000}s / 总计 ${r.totalDurationMs / 1000}s",
                                    fontFamily = Mono,
                                    fontSize = 12.sp,
                                    color = G.inkMuted,
                                )
                            }
                            if (r.modelBreakdown.isNotEmpty()) {
                                Spacer(Modifier.height(4.dp))
                                Text("分模型明细", style = MaterialTheme.typography.labelMedium, color = G.inkMuted)
                                r.modelBreakdown.forEach { (m, detail) ->
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(m, fontFamily = Mono, fontSize = 12.sp, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                        Spacer(Modifier.width(8.dp))
                                        Text(detail, fontFamily = Mono, fontSize = 12.sp, color = G.inkMuted)
                                    }
                                }
                            }
                        }
                    }

                    r.note?.let { n ->
                        Text(n, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    }
                    r.tuiHint?.let { hint ->
                        CrispCard {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(hint, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                                PrimaryPillButton("打开原生 TUI 查看实时配额", onClick = {
                                    onDismiss()
                                    onOpenNativeTui()
                                })
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun resolveCategoryColor(id: String, kind: String, colorHex: String?): Color {
    colorHex?.trim()?.takeIf { it.startsWith("#") && (it.length == 7 || it.length == 9) }?.let { hex ->
        runCatching { Color(android.graphics.Color.parseColor(hex)) }.getOrNull()?.let { return it }
    }
    val s = G.chartSeries
    return when {
        kind == "free" -> G.inkSubtle.copy(alpha = 0.25f)
        kind == "buffer" -> G.warning
        kind == "deferred" -> G.inkSubtle
        id.contains("system_prompt") -> s[0]
        id.contains("system_tools") -> s[1]
        id.contains("mcp") -> s[2]
        id.contains("memory") -> s[3]
        id.contains("skill") -> s[4]
        id.contains("agent") -> s[5]
        id.contains("uncached") -> s[6]
        id.contains("cached") -> s[3]
        id.contains("reasoning") -> s[1]
        id.contains("output") -> s[7]
        else -> G.claude
    }
}

private fun buildProportionalGrid(d: ContextUsageBreakdown): List<List<ContextGridCell>> {
    if (d.gridRows.isNotEmpty()) return d.gridRows
    if (d.maxTokens <= 0L || d.categories.isEmpty()) return emptyList()
    val totalCells = 50
    val flat = mutableListOf<ContextGridCell>()
    d.categories.filter { it.tokens > 0L }.forEach { row ->
        val share = ((row.tokens.toDouble() / d.maxTokens.toDouble()) * totalCells).toInt()
            .coerceAtLeast(if (row.kind != "free" && row.tokens > 0L) 1 else 0)
        repeat(share) {
            if (flat.size < totalCells) flat += ContextGridCell(row.id, row.colorHex, row.kind)
        }
    }
    while (flat.size < totalCells) flat += ContextGridCell("free_space", null, "free")
    return flat.chunked(10)
}

/** 三端统一 `/context` 上下文窗口分类拆解面板。 */
@Composable
fun ContextBreakdownSheet(
    app: GaliaisApplication,
    key: ConversationKey,
    onCompact: () -> Unit,
    onOpenNativeTui: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var data by remember { mutableStateOf<ContextUsageBreakdown?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(key) {
        scope.launch {
            loading = true
            error = null
            try {
                data = app.conversations.contextBreakdown(key)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                error = e.message ?: "读取上下文拆解失败"
            } finally {
                loading = false
            }
        }
    }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 22.dp)
                .heightIn(max = 580.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("上下文窗口拆解 (/context)", style = MaterialTheme.typography.titleLarge, color = G.ink)
                    data?.model?.let { Text(it, fontFamily = Mono, fontSize = 12.sp, color = G.inkMuted) }
                }
                SecondaryPillButton("压缩上下文", onClick = { onDismiss(); onCompact() })
            }

            if (loading) {
                GaliaisProgressBar(progress = null)
                Text("正在统计系统提示、工具定义、记忆文件与历史消息占比…", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
            } else if (error != null) {
                CrispCard { Text(error!!, style = MaterialTheme.typography.bodySmall, color = G.danger) }
            } else {
                val d = data
                if (d != null) {
                    CrispCard {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(
                                    "${formatTokenCount(d.totalTokens)} / ${formatTokenCount(d.maxTokens)}",
                                    fontFamily = Mono,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = G.ink,
                                )
                                Text(
                                    String.format(Locale.ROOT, "%.1f%%", d.percentage),
                                    fontFamily = Mono,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (d.percentage >= 80.0) G.danger else G.accent,
                                )
                            }
                            GaliaisProgressBar(progress = (d.percentage / 100.0).toFloat().coerceIn(0f, 1f))
                            val grid = remember(d) { buildProportionalGrid(d) }
                            if (grid.isNotEmpty()) {
                                Spacer(Modifier.height(4.dp))
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    grid.forEach { rowCells ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            rowCells.forEach { cell ->
                                                Box(
                                                    modifier = Modifier
                                                        .weight(1f)
                                                        .height(10.dp)
                                                        .clip(D.shape(3.dp))
                                                        .background(resolveCategoryColor(cell.categoryId, cell.kind, cell.colorHex)),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (d.categories.isNotEmpty()) {
                        CrispCard {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("分类占用分布", style = MaterialTheme.typography.titleSmall, color = G.ink)
                                val slices = d.categories.filter { it.tokens > 0 }.map { row ->
                                    NativePieSlice(
                                        id = row.id,
                                        label = row.name,
                                        value = row.tokens.toDouble(),
                                        color = resolveCategoryColor(row.id, row.kind, row.colorHex),
                                    )
                                }
                                if (slices.size >= 2) {
                                    NativeDonutChart(slices = slices, centerLabel = "上下文", size = 116.dp)
                                    Hairline()
                                }
                                d.categories.forEach { row ->
                                    val frac = if (d.maxTokens > 0) (row.tokens * 100.0 / d.maxTokens) else 0.0
                                    val dotColor = resolveCategoryColor(row.id, row.kind, row.colorHex)
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        ColorSwatchPill(dotColor)
                                        Text(row.name, style = MaterialTheme.typography.bodySmall, color = G.ink, modifier = Modifier.weight(1f))
                                        Text(
                                            "${formatTokenCount(row.tokens)} (${String.format(Locale.ROOT, "%.1f%%", frac)})",
                                            fontFamily = Mono,
                                            fontSize = 12.sp,
                                            color = G.inkMuted,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (d.memoryFiles.isNotEmpty()) {
                        CrispCard {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("已加载记忆文件 (${d.memoryFiles.size})", style = MaterialTheme.typography.titleSmall, color = G.ink)
                                d.memoryFiles.forEach { (p, type, tok) ->
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text("$p ($type)", fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                        Spacer(Modifier.width(8.dp))
                                        Text(formatTokenCount(tok), fontFamily = Mono, fontSize = 11.sp, color = G.ink)
                                    }
                                }
                            }
                        }
                    }

                    if (d.mcpTools.isNotEmpty()) {
                        CrispCard {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("MCP 工具占用 (Top ${minOf(d.mcpTools.size, 12)})", style = MaterialTheme.typography.titleSmall, color = G.ink)
                                d.mcpTools.sortedByDescending { it.third }.take(12).forEach { (srv, tool, tok) ->
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text("$srv:$tool", fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                        Spacer(Modifier.width(8.dp))
                                        Text(formatTokenCount(tok), fontFamily = Mono, fontSize = 11.sp, color = G.ink)
                                    }
                                }
                            }
                        }
                    }

                    d.note?.let { n ->
                        CrispCard {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(n, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                                SecondaryPillButton("切入原生 TUI 查看 /context", onClick = { onDismiss(); onOpenNativeTui() })
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 三端统一 `/doctor` 环境与协议健康体检面板。 */
@Composable
fun DiagnosticsSheet(
    app: GaliaisApplication,
    key: ConversationKey,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var report by remember { mutableStateOf<EngineDiagnosticsReport?>(null) }

    LaunchedEffect(key) {
        scope.launch {
            loading = true
            report = runCatching { app.conversations.diagnosticsReport(key) }
                .getOrElse { EngineDiagnosticsReport(key.engine, false, summary = "体检异常：${it.message}") }
            loading = false
        }
    }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 22.dp)
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("${key.engine.label} · 健康诊断 (/doctor)", style = MaterialTheme.typography.titleLarge, color = G.ink)
            if (loading) {
                GaliaisProgressBar(progress = null)
                Text("正在执行官方诊断检查…", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
            } else {
                val r = report
                if (r != null) {
                    CrispCard {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TagPill(if (r.ok) "正常" else "需关注", fg = if (r.ok) G.success else G.danger, bg = if (r.ok) G.successTint else G.dangerTint)
                                Text(r.summary, style = MaterialTheme.typography.titleSmall, color = G.ink)
                            }
                            r.version?.let { Text("版本：$it", fontFamily = Mono, fontSize = 12.sp, color = G.inkMuted) }
                            r.metrics.forEach { (k, v) ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(k, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                                    Text(v, fontFamily = Mono, fontSize = 12.sp, color = G.ink)
                                }
                            }
                        }
                    }
                    if (r.rawOutput.isNotBlank()) {
                        CrispCard {
                            Text(r.rawOutput.take(6000), fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted)
                        }
                    }
                }
            }
        }
    }
}

/** `/add-dir` 为当前会话附加额外工作区目录弹窗。 */
@Composable
fun AddDirectoryDialog(
    currentDirs: List<String>,
    defaultCwd: String,
    onAdd: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var input by remember { mutableStateOf(defaultCwd) }
    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("附加工作区目录 (/add-dir)", style = MaterialTheme.typography.titleLarge, color = G.ink)
            Text("添加后 Agent 可在当前会话中同时读写该目录。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
            if (currentDirs.isNotEmpty()) {
                CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("已附加目录 (${currentDirs.size})", style = MaterialTheme.typography.labelMedium, color = G.inkMuted)
                        currentDirs.forEach { d -> Text(d, fontFamily = Mono, fontSize = 12.sp, color = G.ink) }
                    }
                }
            }
            GaliaisTextField(
                value = input,
                onValueChange = { input = it },
                placeholder = "/home/agent/workspace/other-repo",
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SecondaryPillButton("取消", modifier = Modifier.weight(1f), onClick = onDismiss)
                PrimaryPillButton("添加目录", modifier = Modifier.weight(1f), enabled = input.trim().startsWith("/"), onClick = {
                    onAdd(input.trim())
                    onDismiss()
                })
            }
        }
    }
}

/** Codex 原生队列与后台终端 / Claude Ctrl+B 转后台任务治理面板（`/queue` · `/tasks`）。 */
@Composable
fun QueueAndTasksSheet(
    app: GaliaisApplication,
    key: ConversationKey,
    queued: List<QueuedSubmission>,
    claudeTasks: List<BackgroundTaskEntry> = emptyList(),
    running: Boolean,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var newQueuedText by remember { mutableStateOf("") }
    var addingQueued by remember { mutableStateOf(false) }
    var updatingQueued by remember { mutableStateOf(false) }
    var queueError by remember { mutableStateOf<String?>(null) }
    var editingQueued by remember { mutableStateOf<QueuedSubmission?>(null) }
    var editingQueuedText by remember { mutableStateOf("") }
    var bgTasks by remember { mutableStateOf<List<BackgroundTaskEntry>>(emptyList()) }
    var loadingTasks by remember { mutableStateOf(false) }
    var stopTaskIdInput by remember { mutableStateOf("") }

    fun refreshAll() {
        scope.launch {
            loadingTasks = true
            try {
                queueError = null
                try {
                    app.conversations.listQueue(key)
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    queueError = "读取队列失败：${error.message}"
                }
                if (key.engine.isCodexFamily) {
                    val codex = app.conversations.codexFor(key.engine)
                    bgTasks = runCatching { codex.listBackgroundTerminals(key) }.getOrDefault(emptyList())
                }
            } finally {
                loadingTasks = false
            }
        }
    }

    LaunchedEffect(key) { refreshAll() }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 22.dp)
                .heightIn(max = 580.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when {
                        key.engine.isCodexFamily -> "消息队列与后台终端"
                        key.engine.isClaudeFamily -> "消息队列与后台任务"
                        else -> "消息队列"
                    },
                    style = MaterialTheme.typography.titleLarge,
                    color = G.ink,
                    modifier = Modifier.weight(1f),
                )
                SecondaryPillButton("刷新", enabled = !loadingTasks, onClick = { refreshAll() })
            }

            // 通用消息队列：所有 Agent 统一支持排队、编辑、重排、自动 FIFO 派发与运行中即时引导
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "${if (key.engine.isCodexFamily) "原生消息队列" else "消息队列"} (${queued.size})",
                            style = MaterialTheme.typography.titleSmall,
                            color = G.ink,
                            modifier = Modifier.weight(1f),
                        )
                        if (queued.isNotEmpty() && !running) {
                            CompactActionButton(text = "立即执行队首", primary = true, onClick = {
                                scope.launch {
                                    runCatching { app.conversations.startQueuedNow(key, queued.first().id) }
                                        .onSuccess { onDismiss() }
                                        .onFailure { app.conversations.notify("启动队列失败：${it.message}") }
                                }
                            })
                        }
                    }
                    if (!key.engine.isCodexFamily) {
                        Text(
                            "本轮任务正常结束后会自动按顺序发送下一条；运行中也可以直接点「立即引导」实时插入。",
                            style = MaterialTheme.typography.bodySmall,
                            color = G.inkMuted,
                        )
                    }
                    queueError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = G.danger) }
                    if (queued.isEmpty()) {
                        if (!loadingTasks && queueError == null) Text("队列为空", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    } else {
                        queued.forEachIndexed { idx, item ->
                            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TagPill("#${idx + 1}", fg = G.accent, bg = G.accentContainer)
                                    Text(item.text, style = MaterialTheme.typography.bodySmall, color = G.ink, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    if (running) {
                                        CompactActionButton(text = "立即引导", primary = true, onClick = {
                                            scope.launch {
                                                runCatching { app.conversations.steerQueuedNow(key, item.id) }
                                                    .onSuccess { onDismiss() }
                                                    .onFailure { app.conversations.notify("立即引导失败：${it.message}") }
                                            }
                                        })
                                    }
                                    if (idx > 0) {
                                        CompactActionButton(text = "上移", onClick = {
                                            val ids = queued.map { it.id }.toMutableList()
                                            ids[idx] = ids[idx - 1].also { ids[idx - 1] = ids[idx] }
                                            scope.launch {
                                                runCatching { app.conversations.reorderQueuedMessages(key, ids) }
                                                    .onFailure { app.conversations.notify("重排失败：${it.message}") }
                                            }
                                        })
                                    }
                                    if (idx < queued.lastIndex) {
                                        CompactActionButton(text = "下移", onClick = {
                                            val ids = queued.map { it.id }.toMutableList()
                                            ids[idx] = ids[idx + 1].also { ids[idx + 1] = ids[idx] }
                                            scope.launch {
                                                runCatching { app.conversations.reorderQueuedMessages(key, ids) }
                                                    .onFailure { app.conversations.notify("重排失败：${it.message}") }
                                            }
                                        })
                                    }
                                    if (item.editable) CompactActionButton(text = "编辑", tonal = true, onClick = {
                                        editingQueued = item
                                        editingQueuedText = item.text
                                    })
                                    CompactActionButton(text = "移除", danger = true, onClick = {
                                        scope.launch {
                                            runCatching { app.conversations.deleteQueuedMessage(key, item.id) }
                                                .onFailure { app.conversations.notify("移除失败：${it.message}") }
                                        }
                                    })
                                }
                            }
                        }
                        editingQueued?.let { target ->
                            Column(
                                Modifier.fillMaxWidth().clip(D.shape(10.dp)).background(G.surfaceSubtle).padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text("编辑队列指令", style = MaterialTheme.typography.labelMedium, color = G.accent)
                                GaliaisTextField(value = editingQueuedText, onValueChange = { editingQueuedText = it }, placeholder = "修改队列指令内容…")
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    SecondaryPillButton("取消", onClick = { editingQueued = null })
                                    PrimaryPillButton("保存修改", enabled = !updatingQueued && editingQueuedText.isNotBlank(), onClick = {
                                        val updatedText = editingQueuedText.trim()
                                        updatingQueued = true
                                        app.conversations.launchOperation("更新队列失败") {
                                            try {
                                                app.conversations.updateQueuedMessage(key, target.id, updatedText)
                                                if (editingQueued?.id == target.id && editingQueuedText.trim() == updatedText) editingQueued = null
                                            } finally { updatingQueued = false }
                                        }
                                    })
                                }
                            }
                        }
                    }
                    GaliaisTextField(value = newQueuedText, onValueChange = { newQueuedText = it }, placeholder = "输入要排队执行的后续指令…")
                    PrimaryPillButton(
                        "加入队列",
                        enabled = !addingQueued && newQueuedText.isNotBlank(),
                        onClick = {
                            val text = newQueuedText.trim()
                            addingQueued = true
                            scope.launch {
                                try {
                                    app.conversations.enqueue(key, text).join()
                                    if (newQueuedText.trim() == text) newQueuedText = ""
                                } finally { addingQueued = false }
                            }
                        },
                    )
                }
            }

            if (key.engine.isCodexFamily) {
                val codex = app.conversations.codexFor(key.engine)
                CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("后台终端进程 (${bgTasks.size})", style = MaterialTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
                            if (bgTasks.isNotEmpty()) {
                                CompactActionButton(text = "清理已退出", onClick = {
                                    scope.launch {
                                        runCatching { codex.cleanBackgroundTerminals(key) }
                                        refreshAll()
                                    }
                                })
                            }
                        }
                        if (bgTasks.isEmpty()) {
                            Text("当前会话没有托管中的后台终端进程。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                        } else {
                            ScrollableItems(bgTasks) { task ->
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Column(Modifier.weight(1f)) {
                                        Text(task.label, style = MaterialTheme.typography.bodySmall, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text("${task.status} · ${task.cwd ?: ""}", fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    CompactActionButton(text = "终止", danger = true, onClick = {
                                        scope.launch {
                                            runCatching { codex.terminateBackgroundTerminal(key, task.id) }
                                            refreshAll()
                                        }
                                    })
                                }
                            }
                        }
                    }
                }
            } else if (key.engine.isClaudeFamily) {
                val claude = app.conversations.claudeFor(key.engine)
                CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("前景任务转后台", style = MaterialTheme.typography.titleSmall, color = G.ink)
                        Text("耗时较长的命令或子代理可转入后台运行，完成后自动回报。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                        PrimaryPillButton(
                            "转入后台运行",
                            enabled = running,
                            onClick = {
                                scope.launch {
                                    runCatching { claude.backgroundTasks(key) }
                                        .onSuccess { moved ->
                                            app.conversations.notify(if (moved) "已转入后台运行" else "当前无运行中的前景任务")
                                        }
                                        .onFailure { app.conversations.notify("转入后台失败：${it.message}") }
                                }
                            },
                        )
                    }
                }
                CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("活跃后台任务 (${claudeTasks.size})", style = MaterialTheme.typography.titleSmall, color = G.ink)
                        if (claudeTasks.isEmpty()) {
                            Text("暂无后台任务。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                        } else {
                            ScrollableItems(claudeTasks) { task ->
                                val active = task.status == "running" || task.status == "in_progress"
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(task.label, style = MaterialTheme.typography.bodySmall, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            "${task.status} · ${task.id.take(18)}" + (task.command.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                                            fontFamily = Mono,
                                            fontSize = 11.sp,
                                            color = G.inkMuted,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (active) {
                                        CompactActionButton(text = "停止", danger = true, onClick = {
                                            scope.launch {
                                                runCatching { claude.stopTask(key, task.id) }
                                                    .onSuccess { app.conversations.notify("已请求停止后台任务 ${task.id}") }
                                                    .onFailure { app.conversations.notify("停止任务失败：${it.message}") }
                                            }
                                        })
                                    } else {
                                        TagPill(task.status, fg = G.inkMuted, bg = G.surfaceSubtle)
                                    }
                                }
                            }
                        }
                    }
                }
                CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("按 Task ID 停止", style = MaterialTheme.typography.titleSmall, color = G.ink)
                        GaliaisTextField(value = stopTaskIdInput, onValueChange = { stopTaskIdInput = it }, placeholder = "输入 taskId")
                        SecondaryPillButton(
                            "停止任务",
                            enabled = stopTaskIdInput.isNotBlank(),
                            onClick = {
                                val tid = stopTaskIdInput.trim()
                                scope.launch {
                                    runCatching { claude.stopTask(key, tid) }
                                        .onSuccess { stopTaskIdInput = ""; app.conversations.notify("已请求停止后台任务 $tid") }
                                        .onFailure { app.conversations.notify("停止任务失败：${it.message}") }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

/** Codex 长期记忆与会话目标面板（`/memory` · `/goal`）。 */
@Composable
fun MemoryAndGoalSheet(
    app: GaliaisApplication,
    key: ConversationKey,
    currentGoal: String?,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var goalInput by remember(currentGoal) { mutableStateOf(currentGoal.orEmpty()) }
    var memory by remember { mutableStateOf<MemoryStatusSummary?>(null) }
    var loading by remember { mutableStateOf(true) }
    var confirmReset by remember { mutableStateOf(false) }

    LaunchedEffect(key) {
        scope.launch {
            loading = true
            if (key.engine.isCodexFamily) {
                val codex = app.conversations.codexFor(key.engine)
                runCatching { codex.getGoal(key) }.getOrNull()?.let { if (goalInput.isBlank()) goalInput = it }
                memory = runCatching { codex.memoryStatus(key) }.getOrNull()
            }
            loading = false
        }
    }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 22.dp)
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("长期记忆与目标锚点", style = MaterialTheme.typography.titleLarge, color = G.ink)
            if (key.engine.isCodexFamily) {
                val codex = app.conversations.codexFor(key.engine)
                CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("会话目标锚点", style = MaterialTheme.typography.titleSmall, color = G.ink)
                        GaliaisTextField(value = goalInput, onValueChange = { goalInput = it }, placeholder = "为当前长任务设定明确目标…")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PrimaryPillButton("保存目标", enabled = goalInput.isNotBlank(), onClick = {
                                scope.launch {
                                    runCatching { codex.setGoal(key, goalInput) }
                                        .onSuccess { app.conversations.notify("已更新会话目标") }
                                        .onFailure { app.conversations.notify("设置目标失败：${it.message}") }
                                }
                            })
                            if (!currentGoal.isNullOrBlank()) {
                                SecondaryPillButton("清除目标", onClick = {
                                    scope.launch {
                                        runCatching { codex.clearGoal(key) }
                                            .onSuccess { goalInput = ""; app.conversations.notify("已清除会话目标") }
                                            .onFailure { app.conversations.notify("清除失败：${it.message}") }
                                    }
                                })
                            }
                        }
                    }
                }

                CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Codex 长期记忆状态", style = MaterialTheme.typography.titleSmall, color = G.ink)
                        if (loading) {
                            GaliaisProgressBar(progress = null)
                        } else {
                            val m = memory
                            if (m != null) {
                                Text(
                                    "状态：${if (m.ready) "已就绪" else "未就绪"} · 已整合线程：${m.consolidatedThreads}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = G.inkMuted,
                                )
                                m.mode?.let { Text("当前线程记忆模式：$it", fontFamily = Mono, fontSize = 12.sp, color = G.inkMuted) }
                                if (m.content.isNotBlank()) {
                                    Text(m.content.take(2500), fontFamily = Mono, fontSize = 12.sp, color = G.ink)
                                }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    SecondaryPillButton("启用记忆", onClick = {
                                        scope.launch {
                                            runCatching { codex.setMemoryMode(key, "enabled") }
                                                .onSuccess { app.conversations.notify("已启用本线程记忆") }
                                                .onFailure { app.conversations.notify("切换失败：${it.message}") }
                                        }
                                    })
                                    SecondaryPillButton("禁用记忆", onClick = {
                                        scope.launch {
                                            runCatching { codex.setMemoryMode(key, "disabled") }
                                                .onSuccess { app.conversations.notify("已禁用本线程记忆") }
                                                .onFailure { app.conversations.notify("切换失败：${it.message}") }
                                        }
                                    })
                                    SecondaryPillButton("重置全部记忆", onClick = { confirmReset = true })
                                }
                            } else {
                                Text("暂无法读取记忆状态（请确认 Codex 实验性功能 memories 已开启）。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmReset) {
        GaliaisConfirmDialog(
            title = "重置 Codex 长期记忆？",
            message = "此操作将清空所有已整合的跨会话记忆索引，不会删除对话记录。",
            confirmText = "确认重置",
            danger = true,
            onConfirm = {
                confirmReset = false
                scope.launch {
                    runCatching { app.conversations.codexFor(key.engine).resetMemory() }
                        .onSuccess { app.conversations.notify("已重置 Codex 长期记忆") }
                        .onFailure { app.conversations.notify("重置失败：${it.message}") }
                }
            },
            onDismiss = { confirmReset = false },
        )
    }
}

private val SUBAGENT_WS_RE = Regex("\\s+")

private fun normalizeSubagentPrompt(text: String?): String =
    text.orEmpty().replace(SUBAGENT_WS_RE, " ").trim().lowercase()

internal fun subagentPromptsMatch(a: String?, b: String?): Boolean {
    val na = normalizeSubagentPrompt(a)
    val nb = normalizeSubagentPrompt(b)
    if (na.isEmpty() || nb.isEmpty()) return false
    val minLen = minOf(na.length, nb.length)
    if (minLen < 20) return na == nb
    val probe = minOf(minLen, 120)
    val pa = na.take(probe)
    val pb = nb.take(probe)
    if (pa == pb || na.startsWith(pb) || nb.startsWith(pa)) return true
    if (probe >= 40 && nb.contains(pa.take(48))) return true
    return false
}

internal fun mergeSubagentDescriptors(
    backend: List<SubagentDescriptor>,
    timelineCalls: List<TimelineItem.ToolCall>,
): List<SubagentDescriptor> {
    val merged = backend.toMutableList()
    val matchedBackendIdx = mutableSetOf<Int>()

    for (call in timelineCalls) {
        if (!isInspectableSubagentToolCall(call)) continue
        val target = extractSubagentInspectTarget(call)
        val idx = findMatchingDescriptorIndex(merged, target, excludeIndices = matchedBackendIdx)
        if (idx >= 0) {
            matchedBackendIdx += idx
            val cur = merged[idx]
            val betterTitle = if (cur.title.isBlank() || cur.title == cur.id.take(12)) {
                target.title?.takeIf(String::isNotBlank) ?: cur.title
            } else cur.title
            merged[idx] = cur.copy(
                title = betterTitle,
                role = cur.role ?: target.role,
                promptPreview = cur.promptPreview ?: target.prompt?.take(320),
                preview = cur.preview ?: target.prompt?.take(220),
                toolCallId = cur.toolCallId ?: target.toolCallId,
                fallbackEntries = cur.fallbackEntries.ifEmpty { target.fallbackEntries },
            )
        } else {
            merged += SubagentDescriptor(
                id = target.hintId ?: target.toolCallId ?: call.id,
                title = target.title?.takeIf(String::isNotBlank) ?: call.name,
                role = target.role,
                agentType = call.name.trim().removePrefix("Run ").trim(),
                status = call.status.name.lowercase(),
                preview = target.prompt?.take(220) ?: call.result?.trim()?.take(220),
                promptPreview = target.prompt?.take(320),
                toolCallId = target.toolCallId,
                remoteId = target.hintId,
                fallbackEntries = target.fallbackEntries,
            )
        }
    }
    return merged
}

private fun findMatchingDescriptorIndex(
    entries: List<SubagentDescriptor>,
    target: SubagentInspectTarget,
    excludeIndices: Set<Int> = emptySet(),
): Int {
    val hint = target.hintId?.trim()?.takeIf(String::isNotBlank)
    val toolId = target.toolCallId?.trim()?.takeIf(String::isNotBlank)
    val prompt = target.prompt?.trim()?.takeIf(String::isNotBlank)
    val role = target.role?.trim()?.takeIf(String::isNotBlank)
    val title = target.title?.trim()?.takeIf(String::isNotBlank)

    if (hint != null) {
        entries.indexOfFirst { e ->
            (e.remoteId != null && e.remoteId.equals(hint, ignoreCase = true)) || e.id.equals(hint, ignoreCase = true)
        }.takeIf { it >= 0 }?.let { return it }
        if (hint.length >= 6) {
            entries.indexOfFirst { e ->
                (e.remoteId != null && e.remoteId.startsWith(hint, ignoreCase = true)) || e.id.startsWith(hint, ignoreCase = true)
            }.takeIf { it >= 0 }?.let { return it }
        }
    }
    if (toolId != null) {
        entries.indexOfFirst { e -> e.toolCallId == toolId || e.id == toolId }
            .takeIf { it >= 0 }?.let { return it }
    }
    if (prompt != null) {
        entries.indices.firstOrNull { i ->
            i !in excludeIndices && (subagentPromptsMatch(entries[i].promptPreview, prompt) || subagentPromptsMatch(entries[i].preview, prompt))
        }?.let { return it }
    }
    val nameNeedles = listOfNotNull(role, title).map(String::lowercase).distinct()
    if (nameNeedles.isNotEmpty()) {
        entries.indices.firstOrNull { i ->
            if (i in excludeIndices) return@firstOrNull false
            val e = entries[i]
            val eRole = e.role?.trim()?.lowercase()
            val eTitle = e.title.trim().lowercase()
            nameNeedles.any { needle -> needle == eRole || needle == eTitle }
        }?.let { return it }
    }
    return -1
}

internal fun matchSubagentDescriptor(
    entries: List<SubagentDescriptor>,
    target: SubagentInspectTarget?,
): SubagentDescriptor? {
    if (target == null) return null
    val idx = findMatchingDescriptorIndex(entries, target)
    if (idx >= 0) return entries[idx]
    if (entries.size == 1 && target.hintId == null && target.prompt.isNullOrBlank() && target.role.isNullOrBlank()) {
        return entries.first()
    }
    val fallbackTitle = target.title?.takeIf(String::isNotBlank)
        ?: target.role?.takeIf(String::isNotBlank)
        ?: target.hintId?.take(16)
        ?: "子代理"
    return SubagentDescriptor(
        id = target.hintId ?: target.toolCallId ?: "subagent",
        title = fallbackTitle,
        role = target.role,
        promptPreview = target.prompt?.take(320),
        toolCallId = target.toolCallId,
        remoteId = target.hintId,
        fallbackEntries = target.fallbackEntries,
    )
}

/** 全 Agent 统一子代理独立时间线查看器（Claude / Antigravity / Codex / 外部 ACP & CLI & 插件 Agent）。 */
@Composable
fun SubagentsInspectorSheet(
    app: GaliaisApplication,
    key: ConversationKey,
    initialTarget: SubagentInspectTarget? = null,
    onOpenConversation: ((ConversationKey) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var refreshTick by remember { mutableStateOf(0) }
    var subagentEntries by remember { mutableStateOf<List<SubagentDescriptor>>(emptyList()) }
    var selectedAgent by remember(key, initialTarget) { mutableStateOf<SubagentDescriptor?>(null) }
    var initialTargetConsumed by remember(key, initialTarget) { mutableStateOf(false) }
    var transcript by remember { mutableStateOf<List<SubagentMessageEntry>>(emptyList()) }
    var loadingTranscript by remember { mutableStateOf(false) }

    suspend fun loadTranscriptFor(desc: SubagentDescriptor): List<SubagentMessageEntry> {
        val remote: List<SubagentMessageEntry> = when {
            key.engine.isClaudeFamily -> runCatching {
                app.conversations.claudeFor(key.engine).subagentMessages(
                    key = key,
                    agentId = desc.remoteId ?: desc.id,
                    toolUseId = desc.toolCallId,
                    role = desc.role ?: desc.title,
                    prompt = desc.promptPreview,
                )
            }.getOrDefault(emptyList())
            key.engine.isAntigravityFamily -> runCatching {
                app.conversations.hub.agySubagentMessages(
                    key = key,
                    subagentId = desc.remoteId,
                    role = desc.role ?: desc.title,
                    prompt = desc.promptPreview,
                    includeThoughts = true,
                )
            }.getOrDefault(emptyList())
            key.engine.isCodexFamily -> {
                val tid = desc.remoteId?.takeIf(String::isNotBlank)
                if (tid != null) {
                    runCatching { app.conversations.codexFor(key.engine).subagentMessages(tid) }.getOrDefault(emptyList())
                } else emptyList()
            }
            key.engine.isOmpFamily || key.engine.isOpenCodeFamily -> runCatching {
                app.conversations.hub.nativeSubagentMessages(
                    key = key,
                    subagentId = desc.remoteId ?: desc.id,
                    role = desc.role ?: desc.title,
                    prompt = desc.promptPreview,
                    title = desc.title,
                    includeThoughts = true,
                )
            }.getOrDefault(emptyList())
            else -> emptyList()
        }
        return remote.ifEmpty { desc.fallbackEntries }
    }

    LaunchedEffect(key, initialTarget, refreshTick) {
        loading = true
        val timelineCalls = app.conversations.state(key)?.items.orEmpty().filterIsInstance<TimelineItem.ToolCall>()
        val referencedIds = timelineCalls.mapNotNull(::extractSubagentHintId).toSet()
        val backend: List<SubagentDescriptor> = when {
            key.engine.isClaudeFamily ->
                runCatching { app.conversations.claudeFor(key.engine).listSubagentDescriptors(key) }.getOrDefault(emptyList())
            key.engine.isAntigravityFamily ->
                runCatching { app.conversations.hub.listAgySubagentDescriptors(key) }.getOrDefault(emptyList())
            key.engine.isCodexFamily ->
                runCatching { app.conversations.codexFor(key.engine).listSubagents(key, referencedIds = referencedIds) }.getOrDefault(emptyList())
            key.engine.isOmpFamily || key.engine.isOpenCodeFamily ->
                runCatching { app.conversations.hub.listNativeSubagentDescriptors(key) }.getOrDefault(emptyList())
            else -> emptyList()
        }
        val merged = mergeSubagentDescriptors(backend, timelineCalls)
        subagentEntries = merged
        loading = false

        val activeSelection = selectedAgent?.let { prev ->
            matchSubagentDescriptor(
                merged,
                SubagentInspectTarget(
                    hintId = prev.remoteId,
                    toolCallId = prev.toolCallId,
                    title = prev.title,
                    role = prev.role,
                    prompt = prev.promptPreview,
                    fallbackEntries = prev.fallbackEntries,
                ),
            )
        } ?: if (!initialTargetConsumed && initialTarget != null) {
            initialTargetConsumed = true
            matchSubagentDescriptor(merged, initialTarget)
        } else null

        if (activeSelection != null) {
            selectedAgent = activeSelection
            loadingTranscript = true
            transcript = loadTranscriptFor(activeSelection)
            loadingTranscript = false
        }
    }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 22.dp)
                .heightIn(max = 580.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (selectedAgent != null) {
                    IconButton(onClick = { selectedAgent = null; transcript = emptyList() }) {
                        Icon(GaliaisIcons.ArrowBack, contentDescription = "返回列表", tint = G.ink, modifier = Modifier.size(18.dp))
                    }
                }
                Text(
                    selectedAgent?.let { "子代理 · ${it.title}" } ?: "子代理执行记录",
                    style = MaterialTheme.typography.titleLarge,
                    color = G.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                CompactActionButton(text = "刷新", tonal = true, enabled = !loading && !loadingTranscript, onClick = { refreshTick++ })
                val codexThreadId = selectedAgent?.remoteId?.takeIf(String::isNotBlank)
                if (codexThreadId != null && key.engine.isCodexFamily && onOpenConversation != null) {
                    CompactActionButton(text = "进入线程", primary = true, onClick = {
                        val ck = ConversationKey(key.engine, codexThreadId)
                        onDismiss()
                        onOpenConversation(ck)
                    })
                }
            }

            if (loading) {
                GaliaisProgressBar(progress = null)
            } else if (selectedAgent == null) {
                if (subagentEntries.isEmpty()) {
                    CrispCard { Text("当前会话暂无子代理执行记录。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted) }
                } else {
                    ScrollableItems(subagentEntries) { entry ->
                        Surface(
                            onClick = {
                                selectedAgent = entry
                                scope.launch {
                                    loadingTranscript = true
                                    transcript = loadTranscriptFor(entry)
                                    loadingTranscript = false
                                }
                            },
                            shape = D.shape(12.dp),
                            color = G.surface,
                            border = BorderStroke(1.dp, G.border),
                        ) {
                            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(entry.title, style = MaterialTheme.typography.bodyMedium, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    val subMeta = listOfNotNull(
                                        entry.role?.takeIf { it != entry.title },
                                        entry.agentType?.takeIf { it != entry.title && it != entry.role },
                                        entry.remoteId?.take(12),
                                    ).joinToString(" · ")
                                    if (subMeta.isNotBlank()) {
                                        Text(subMeta, fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    entry.preview?.takeIf(String::isNotBlank)?.let { prev ->
                                        Text(prev, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                TagPill("查看详情", fg = G.accent, bg = G.accentContainer)
                            }
                        }
                    }
                }
            } else if (loadingTranscript) {
                GaliaisProgressBar(progress = null)
            } else if (transcript.isEmpty()) {
                CrispCard { Text("未读取到该子代理的详细记录，可点击右上角「刷新」重试。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted) }
            } else {
                ScrollableItems(transcript, maxHeight = 440.dp) { entry ->
                    val roleColor = when (entry.role.lowercase()) {
                        "user" -> G.accent
                        "thought" -> G.inkMuted
                        "tool" -> G.codex
                        "system" -> G.warning
                        else -> G.claude
                    }
                    CrispCard {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(entry.title, style = MaterialTheme.typography.labelMedium, color = roleColor)
                            CodeContent(AnnotatedString(entry.body, SpanStyle(color = G.ink)), baseSize = 11.5f, softWrap = true)
                        }
                    }
                }
            }
        }
    }
}

/** Claude Code 会话内热重载、输出风格与 Ultracode 面板（`/reload`）。 */
@Composable
fun ClaudeSessionControlSheet(
    app: GaliaisApplication,
    key: ConversationKey,
    currentStyle: String?,
    availableStyles: List<String>,
    ultracode: Boolean,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val claude = app.conversations.claudeFor(key.engine)
    var busy by remember { mutableStateOf(false) }
    var heldResult by remember { mutableStateOf<PluginReloadResult?>(null) }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 22.dp)
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("热重载与输出风格", style = MaterialTheme.typography.titleLarge, color = G.ink)

            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("会话内热重载", style = MaterialTheme.typography.titleSmall, color = G.ink)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        PrimaryPillButton("重新加载插件", enabled = !busy, onClick = {
                            scope.launch {
                                busy = true
                                try {
                                    val res = claude.reloadPlugins(key, holdOnCacheImpact = true)
                                    if (res.held) heldResult = res
                                    else app.conversations.notify("已重新加载插件（${res.pluginCount} 插件 · ${res.commandCount} 命令）")
                                } catch (e: Exception) {
                                    app.conversations.notify("重新加载插件失败：${e.message}")
                                } finally { busy = false }
                            }
                        })
                        SecondaryPillButton("重新加载技能", enabled = !busy, onClick = {
                            scope.launch {
                                busy = true
                                runCatching { claude.reloadSkills(key) }
                                    .onSuccess { app.conversations.notify("已重新加载技能") }
                                    .onFailure { app.conversations.notify("重新加载技能失败：${it.message}") }
                                busy = false
                            }
                        })
                        SecondaryPillButton("刷新输出风格", enabled = !busy, onClick = {
                            scope.launch {
                                busy = true
                                runCatching { claude.reloadOutputStyles(key) }
                                    .onSuccess { app.conversations.notify("已刷新输出风格（${it.size} 项）") }
                                    .onFailure { app.conversations.notify("刷新失败：${it.message}") }
                                busy = false
                            }
                        })
                    }
                    heldResult?.let { h ->
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(D.shape(10.dp))
                                .background(G.warningTint)
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text("检测到工具列表变更将导致当前会话 Prompt Cache 失效", style = MaterialTheme.typography.labelMedium, color = G.warning)
                            if (h.addedMcps.isNotEmpty()) Text("新增 MCP：${h.addedMcps.joinToString()}", fontFamily = Mono, fontSize = 11.sp, color = G.ink)
                            if (h.removedMcps.isNotEmpty()) Text("移除 MCP：${h.removedMcps.joinToString()}", fontFamily = Mono, fontSize = 11.sp, color = G.ink)
                            h.lspChange?.let { Text("LSP 工具变更：$it", fontFamily = Mono, fontSize = 11.sp, color = G.ink) }
                            PrimaryPillButton("确认仍要应用热重载", onClick = {
                                scope.launch {
                                    busy = true
                                    heldResult = null
                                    runCatching { claude.reloadPlugins(key, holdOnCacheImpact = false) }
                                        .onSuccess { app.conversations.notify("已强制应用插件热重载（${it.pluginCount} 插件）") }
                                        .onFailure { app.conversations.notify("应用失败：${it.message}") }
                                    busy = false
                                }
                            })
                        }
                    }
                }
            }

            if (availableStyles.isNotEmpty()) {
                CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("输出风格", style = MaterialTheme.typography.titleSmall, color = G.ink)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            availableStyles.forEach { st ->
                                val selected = st == currentStyle
                                TagPill(
                                    text = st,
                                    fg = if (selected) G.onAccent else G.ink,
                                    bg = if (selected) G.accent else G.surfaceSubtle,
                                    onClick = {
                                        scope.launch {
                                            runCatching { claude.setOutputStyle(key, st) }
                                                .onFailure { app.conversations.notify("切换失败：${it.message}") }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }

            CrispCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Ultracode 模式", style = MaterialTheme.typography.titleSmall, color = G.ink)
                        Text("在本会话中启用 Ultracode 深度编码模式", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    }
                    GaliaisSwitch(checked = ultracode, onCheckedChange = { enabled ->
                        scope.launch {
                            runCatching { claude.setUltracode(key, enabled) }
                                .onFailure { app.conversations.notify("设置失败：${it.message}") }
                        }
                    })
                }
            }
        }
    }
}
