package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.engine.FilePreview
import com.galiais.agent.engine.GitCommit
import com.galiais.agent.engine.WorkspaceFiles
import kotlinx.coroutines.launch

@Immutable
internal data class CommitGraphRowLayout(
    val commit: GitCommit,
    val lane: Int,
    val activeLanes: List<Int>,
    val parentLanes: List<Int>,
)

/** 计算 Git 提交历史分支泳道（支持多父节点合并连线）。 */
internal fun computeCommitGraphLayout(commits: List<GitCommit>): List<CommitGraphRowLayout> {
    val activeHashes = mutableListOf<String>()
    return commits.map { c ->
        var lane = activeHashes.indexOf(c.hash)
        if (lane < 0) {
            lane = activeHashes.size
            activeHashes.add(c.hash)
        }
        val activeBefore = activeHashes.indices.toList()
        val parentLanes = mutableListOf<Int>()
        if (c.parents.isEmpty()) {
            activeHashes.removeAt(lane)
        } else {
            val firstParent = c.parents.first()
            val existingFirst = activeHashes.indexOf(firstParent)
            if (existingFirst >= 0 && existingFirst != lane) {
                activeHashes.removeAt(lane)
                parentLanes += existingFirst.let { if (it > lane) it - 1 else it }
            } else {
                activeHashes[lane] = firstParent
                parentLanes += lane
            }
            for (extraParent in c.parents.drop(1)) {
                val idx = activeHashes.indexOf(extraParent)
                if (idx >= 0) {
                    parentLanes += idx
                } else if (activeHashes.size < 6) {
                    activeHashes.add(extraParent)
                    parentLanes += activeHashes.lastIndex
                }
            }
        }
        CommitGraphRowLayout(c, lane.coerceAtMost(5), activeBefore.filter { it < 6 }, parentLanes.distinct().filter { it < 6 })
    }
}

/** 原生 Canvas Git 提交拓扑图列表（分支泳道 + 合并弧线 + Ref 标签）。 */
@Composable
internal fun GitCommitGraphList(
    commits: List<GitCommit>,
    modifier: Modifier = Modifier,
) {
    val rows = remember(commits) { computeCommitGraphLayout(commits) }
    val palette = nativeChartPalette()
    val maxLane = remember(rows) { (rows.maxOfOrNull { maxOf(it.lane, it.activeLanes.maxOrNull() ?: 0) } ?: 0).coerceIn(0, 5) }
    val railWidth = ((maxLane + 1) * 16 + 10).dp

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = D.shape(12.dp),
        color = G.surface,
        border = BorderStroke(D.borderWidth, G.border),
    ) {
        Column(Modifier.fillMaxWidth()) {
            rows.forEachIndexed { idx, row ->
                val nodeColor = palette[row.lane % palette.size]
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Canvas(Modifier.width(railWidth).height(44.dp)) {
                        val step = 16.dp.toPx()
                        val cy = size.height / 2f
                        fun xOf(l: Int) = 8.dp.toPx() + l * step
                        row.activeLanes.forEach { l ->
                            val c = palette[l % palette.size].copy(alpha = 0.55f)
                            val x = xOf(l)
                            drawLine(c, Offset(x, 0f), Offset(x, if (l == row.lane) cy else size.height), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                        }
                        val cx = xOf(row.lane)
                        row.parentLanes.forEach { pl ->
                            val pc = palette[pl % palette.size].copy(alpha = 0.72f)
                            val px = xOf(pl)
                            if (pl == row.lane) {
                                drawLine(pc, Offset(cx, cy), Offset(px, size.height), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                            } else {
                                val path = Path().apply {
                                    moveTo(cx, cy)
                                    cubicTo(cx, cy + 12.dp.toPx(), px, cy + 10.dp.toPx(), px, size.height)
                                }
                                drawPath(path, pc, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
                            }
                        }
                        drawCircle(Color.White, radius = 5.5.dp.toPx(), center = Offset(cx, cy))
                        drawCircle(nodeColor, radius = 4.dp.toPx(), center = Offset(cx, cy))
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            TagPill(row.commit.hash, fg = nodeColor, bg = nodeColor.copy(alpha = 0.14f))
                            Text(
                                row.commit.subject,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = G.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (row.commit.refs.isNotEmpty()) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                row.commit.refs.take(4).forEach { r ->
                                    val isHead = r.startsWith("HEAD")
                                    TagPill(r, fg = if (isHead) G.accent else G.success, bg = if (isHead) G.accentContainer else G.successTint)
                                }
                            }
                        }
                        Text("${row.commit.author} · ${row.commit.relTime}", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                    }
                }
                if (idx < rows.lastIndex) Hairline()
            }
        }
    }
}

enum class ConflictChoice { CURRENT, INCOMING, BOTH }

@Immutable
data class MergeConflictBlock(
    val index: Int,
    val startLine: Int,
    val endLine: Int,
    val currentLabel: String,
    val incomingLabel: String,
    val currentText: String,
    val incomingText: String,
)

/** 从 Git 合并冲突文本解析所有 `<<<<<<< / ======= / >>>>>>>` 冲突块。 */
internal fun parseConflictBlocks(content: String): List<MergeConflictBlock> {
    val lines = content.lines()
    val blocks = mutableListOf<MergeConflictBlock>()
    var i = 0
    while (i < lines.size) {
        if (lines[i].startsWith("<<<<<<<")) {
            val start = i
            val curLabel = lines[i].removePrefix("<<<<<<<").trim().ifBlank { "当前分支" }
            val curLines = mutableListOf<String>()
            val incLines = mutableListOf<String>()
            var sepIdx = -1
            var endIdx = -1
            var j = i + 1
            while (j < lines.size) {
                val l = lines[j]
                if (l.startsWith("=======") && sepIdx < 0) {
                    sepIdx = j
                } else if (l.startsWith(">>>>>>>") && sepIdx >= 0) {
                    endIdx = j
                    break
                } else if (sepIdx < 0) {
                    curLines += l
                } else {
                    incLines += l
                }
                j++
            }
            if (endIdx > sepIdx && sepIdx > start) {
                val incLabel = lines[endIdx].removePrefix(">>>>>>>").trim().ifBlank { "传入变更" }
                blocks += MergeConflictBlock(
                    index = blocks.size,
                    startLine = start,
                    endLine = endIdx,
                    currentLabel = curLabel,
                    incomingLabel = incLabel,
                    currentText = curLines.joinToString("\n"),
                    incomingText = incLines.joinToString("\n"),
                )
                i = endIdx + 1
                continue
            }
        }
        i++
    }
    return blocks
}

/** 按用户对各冲突块的选择生成已解决的文件内容。 */
internal fun resolveConflictText(content: String, choices: Map<Int, ConflictChoice>): String {
    val blocks = parseConflictBlocks(content)
    if (blocks.isEmpty()) return content
    val lines = content.lines()
    val out = mutableListOf<String>()
    var cursor = 0
    for (b in blocks) {
        while (cursor < b.startLine) out += lines[cursor++]
        when (choices[b.index]) {
            ConflictChoice.CURRENT -> if (b.currentText.isNotEmpty()) out += b.currentText
            ConflictChoice.INCOMING -> if (b.incomingText.isNotEmpty()) out += b.incomingText
            ConflictChoice.BOTH -> {
                if (b.currentText.isNotEmpty()) out += b.currentText
                if (b.incomingText.isNotEmpty()) out += b.incomingText
            }
            null -> {
                for (k in b.startLine..b.endLine) out += lines[k]
            }
        }
        cursor = b.endLine + 1
    }
    while (cursor < lines.size) out += lines[cursor++]
    return out.joinToString("\n")
}

internal fun parseConflictedPathsFromGitStatus(statusText: String): List<String> {
    val markers = setOf("UU", "AA", "DD", "AU", "UA", "DU", "UD")
    return statusText.lineSequence().mapNotNull { line ->
        if (line.length < 4) return@mapNotNull null
        val code = line.substring(0, 2)
        if (code in markers) line.substring(3).trim().trim('"') else null
    }.toList()
}

/** 可视化 Git 合并冲突解决器：逐块对比当前与传入变更，一键选择并原子写回文件。 */
@Composable
internal fun MergeConflictResolverSheet(
    cwd: String,
    conflictPaths: List<String>,
    files: WorkspaceFiles,
    onResolved: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var activePath by remember(conflictPaths) { mutableStateOf(conflictPaths.firstOrNull().orEmpty()) }
    var rawText by remember(activePath) { mutableStateOf<String?>(null) }
    var statusMsg by remember(activePath) { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val choices = remember(activePath) { mutableStateMapOf<Int, ConflictChoice>() }
    val blocks = remember(rawText) { rawText?.let(::parseConflictBlocks).orEmpty() }

    LaunchedEffect(activePath) {
        if (activePath.isBlank()) return@LaunchedEffect
        val abs = if (activePath.startsWith("/")) activePath else "${cwd.trimEnd('/')}/$activePath"
        rawText = null
        statusMsg = null
        choices.clear()
        runCatching { files.read(abs) }
            .onSuccess { preview ->
                rawText = (preview as? FilePreview.Text)?.content ?: ""
            }
            .onFailure { statusMsg = "读取冲突文件失败：${it.message}" }
    }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("合并冲突解决器", style = MaterialTheme.typography.titleLarge, color = G.ink)
                    Text("${conflictPaths.size} 个冲突文件 · 当前 ${blocks.size} 处冲突块", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                }
                PrimaryPillButton(
                    text = if (saving) "保存中…" else "写入解决结果",
                    enabled = !saving && rawText != null && blocks.isNotEmpty() && choices.size == blocks.size,
                    onClick = {
                        val content = rawText ?: return@PrimaryPillButton
                        val abs = if (activePath.startsWith("/")) activePath else "${cwd.trimEnd('/')}/$activePath"
                        val resolved = resolveConflictText(content, choices)
                        scope.launch {
                            saving = true
                            runCatching { files.write(abs, resolved) }
                                .onSuccess {
                                    statusMsg = "已解决并保存 $activePath"
                                    onResolved()
                                }
                                .onFailure { statusMsg = "写入失败：${it.message}" }
                            saving = false
                        }
                    },
                )
            }
            if (conflictPaths.size > 1) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    conflictPaths.forEach { p ->
                        SelectableChip(text = p.substringAfterLast('/'), selected = p == activePath, onClick = { activePath = p })
                    }
                }
            }
            statusMsg?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = G.accent) }
            Column(
                Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (rawText == null) {
                    Text("正在读取冲突文件…", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                } else if (blocks.isEmpty()) {
                    CrispCard { Text("当前文件已无未解决的冲突标记。", style = MaterialTheme.typography.bodySmall, color = G.success) }
                } else {
                    blocks.forEach { block ->
                        val picked = choices[block.index]
                        CrispCard {
                            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("冲突 #${block.index + 1}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink, modifier = Modifier.weight(1f))
                                    SelectableChip("保留当前", selected = picked == ConflictChoice.CURRENT, onClick = { choices[block.index] = ConflictChoice.CURRENT })
                                    SelectableChip("采用传入", selected = picked == ConflictChoice.INCOMING, onClick = { choices[block.index] = ConflictChoice.INCOMING })
                                    SelectableChip("两者保留", selected = picked == ConflictChoice.BOTH, onClick = { choices[block.index] = ConflictChoice.BOTH })
                                }
                                Surface(shape = D.shape(8.dp), color = G.successTint.copy(alpha = 0.55f), border = BorderStroke(1.dp, G.success.copy(alpha = 0.35f))) {
                                    Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text("当前 (${block.currentLabel})", fontFamily = Mono, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = G.success)
                                        Text(block.currentText.ifEmpty { "（空）" }, fontFamily = Mono, fontSize = 11.sp, color = G.ink)
                                    }
                                }
                                Surface(shape = D.shape(8.dp), color = G.accentContainer.copy(alpha = 0.55f), border = BorderStroke(1.dp, G.accent.copy(alpha = 0.35f))) {
                                    Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text("传入 (${block.incomingLabel})", fontFamily = Mono, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = G.accent)
                                        Text(block.incomingText.ifEmpty { "（空）" }, fontFamily = Mono, fontSize = 11.sp, color = G.ink)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
