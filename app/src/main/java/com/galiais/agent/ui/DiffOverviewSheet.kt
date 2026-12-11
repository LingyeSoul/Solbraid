package com.galiais.agent.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.FileDiff
import com.galiais.agent.ui.ds.SolBadge
import com.galiais.agent.ui.ds.SolSingleLineText
import com.galiais.agent.ui.ds.SolTone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class DiffFileGroup(val path: String, val changes: List<FileDiff>)

internal fun groupDiffFiles(edits: List<FileDiff>, checkCancelled: () -> Unit = {}): List<DiffFileGroup> {
    val groups = LinkedHashMap<String, MutableList<FileDiff>>()
    for (edit in edits) {
        checkCancelled()
        groups.getOrPut(edit.path) { mutableListOf() }.add(edit)
    }
    return groups.map { (path, changes) -> DiffFileGroup(path, changes.toList()) }
}

/** Reuse summaries when additional history arrives; weak keys do not retain closed conversations. */
internal class DiffOverviewStats {
    private val summaries = java.util.WeakHashMap<FileDiff, DiffSummary>()
    fun totals(edits: List<FileDiff>, checkCancelled: () -> Unit = {}): Pair<Int, Int> {
        var added = 0; var removed = 0
        for (edit in edits) {
            checkCancelled()
            val summary = synchronized(summaries) { summaries[edit] } ?: diffSummary(edit.diff, checkCancelled).also {
                synchronized(summaries) { summaries[edit] = it }
            }
            added += summary.added; removed += summary.removed
        }
        return added to removed
    }
}

@Composable
fun DiffOverviewSheet(
    turnDiff: String?,
    edits: List<FileDiff>,
    cwd: String? = null,
    onDismiss: () -> Unit,
    loadingHistory: Boolean = false,
    historyPages: Int = 0,
    historyError: String? = null,
    onRetryHistory: () -> Unit = {},
) {
    var selectedPath by remember { mutableStateOf<String?>(null) }
    var selectedSummary by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val fileListState = rememberLazyListState()
    val stats = remember { DiffOverviewStats() }
    val files by produceState<List<DiffFileGroup>?>(null, edits) {
        value = withContext(Dispatchers.Default) {
            val context = currentCoroutineContext()
            groupDiffFiles(edits) { context.ensureActive() }
        }
    }
    val totals by produceState<Pair<Int, Int>?>(null, edits, turnDiff) {
        value = null
        value = withContext(Dispatchers.Default) {
            val context = currentCoroutineContext()
            if (edits.isNotEmpty()) stats.totals(edits) { context.ensureActive() }
            else turnDiff?.let { diffSummary(it) { context.ensureActive() }.let { it.added to it.removed } } ?: (0 to 0)
        }
    }
    val filtered by produceState(emptyList<DiffFileGroup>(), files, query) {
        value = withContext(Dispatchers.Default) {
            files.orEmpty().filter { it.path.contains(query.trim(), ignoreCase = true) }
        }
    }
    val selected = files?.firstOrNull { it.path == selectedPath }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().heightIn(min = 240.dp, max = 650.dp).navigationBarsPadding()
            .padding(horizontal = 16.dp).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("文件改动", style = MaterialTheme.typography.titleLarge, color = G.ink)
                    files?.let { entries ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            SolSingleLineText(
                                text = "${entries.size} 个文件",
                                style = MaterialTheme.typography.labelSmall,
                                color = G.inkMuted,
                                tabularNumbers = true,
                            )
                            totals?.let { (added, removed) ->
                                SolBadge(text = "+$added", tone = SolTone.Success, tabularNumbers = true)
                                SolBadge(text = "-$removed", tone = SolTone.Danger, tabularNumbers = true)
                            } ?: SolSingleLineText(
                                text = "统计中…",
                                color = G.inkMuted,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }
                SecondaryPillButton("关闭", onClick = onDismiss)
            }
            if (loadingHistory) {
                SolSingleLineText(
                    text = "正在补充更早改动 · 已读取 $historyPages 页，可先查看下方文件",
                    color = G.inkMuted,
                    style = MaterialTheme.typography.labelSmall,
                    tabularNumbers = true,
                )
                GaliaisProgressBar(Modifier.fillMaxWidth())
            }
            historyError?.let { error ->
                Text(error, color = G.danger, style = MaterialTheme.typography.bodySmall)
                CompactActionButton("重试读取更早改动", onClick = onRetryHistory)
            }
            if (selected != null || selectedSummary) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryPillButton("全部文件", onClick = { selectedPath = null; selectedSummary = false })
                    Text(if (selectedSummary) "本轮汇总改动" else stripCwdPrefix(selected!!.path, cwd),
                        color = G.inkMuted, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f))
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (selectedSummary) item(key = "summary", contentType = "diff") {
                        DiffView(FileDiff("本轮汇总改动", "update", turnDiff.orEmpty()))
                    } else itemsIndexed(selected!!.changes, key = { idx, edit -> "${edit.path}:$idx" }, contentType = { _, _ -> "diff" }) { _, edit -> DiffView(edit) }
                }
            } else {
                SearchBar(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = "搜索文件路径",
                )
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), state = fileListState, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!turnDiff.isNullOrBlank() && query.isBlank()) item(key = "summary", contentType = "summary-row") {
                        Row(Modifier.fillMaxWidth().clickable { selectedSummary = true }.padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("本轮汇总改动", color = G.accent)
                            AnimatedChevron(expanded = false, tint = G.accent)
                        }
                    }
                    items(filtered, key = { "file:${it.path}" }, contentType = { "file-row" }) { file ->
                        val counts by produceState<Pair<Int, Int>?>(null, file.changes) {
                            value = withContext(Dispatchers.Default) {
                                val context = currentCoroutineContext()
                                stats.totals(file.changes) { context.ensureActive() }
                            }
                        }
                        Row(Modifier.fillMaxWidth().clickable { selectedPath = file.path }.padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            Icon(GaliaisIcons.FileDiff, null, tint = G.accent, modifier = Modifier.size(16.dp))
                            Text(stripCwdPrefix(file.path, cwd), color = G.ink, style = MaterialTheme.typography.bodySmall,
                                maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                            AnimatedChevron(expanded = false, tint = G.inkMuted)
                            counts?.let { (added, removed) ->
                                Text("+$added", color = G.success, style = MaterialTheme.typography.labelSmall)
                                Text("-$removed", color = G.danger, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    if (files == null) item { Text("正在整理文件列表…", color = G.inkMuted) }
                    else if (filtered.isEmpty() && (query.isNotBlank() || turnDiff.isNullOrBlank())) item {
                        Text(if (query.isNotBlank()) "没有匹配的文件" else "当前已加载记录中没有文件改动", color = G.inkMuted)
                    }
                }
            }
        }
    }
}
