package com.galiais.agent.ui

import android.content.ClipData
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.engine.FileDiff
import com.galiais.agent.ui.ds.SolActionStrip
import com.galiais.agent.ui.ds.SolButton
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolSize
import com.galiais.agent.ui.ds.SolTone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 聊天页 Diff 卡片协同动作回调：一键跳编辑器定位改动行 + 单文件一键撤回。 */
data class DiffActionCallbacks(
    val onOpenInEditor: ((path: String, lineNumber: Int) -> Unit)? = null,
    val onRevertFile: ((path: String) -> Unit)? = null,
)

val LocalDiffActions = compositionLocalOf<DiffActionCallbacks?> { null }

/** 识别 Agent 大范围覆写（非纯新增文件且删除 >= 200 行且总变更 >= 350 行），提醒用户注意核验或一键回滚。 */
internal fun isLargeOverwriteDiff(added: Int, removed: Int, kind: String): Boolean =
    kind != "add" && removed >= 200 && (added + removed) >= 350

/** 现代 IDE 风格 Diff 查看器：带状态色条、双行号分隔栏、增删徽章与内联有界高度保护。 */
@Composable
fun DiffView(
    change: FileDiff,
    modifier: Modifier = Modifier,
    inlineCompact: Boolean = false,
) {
    val syncIndexed = remember(change.diff) {
        if (change.diff.length <= 16_000) indexDiff(change.diff) else null
    }
    val indexed = syncIndexed ?: produceState<IndexedDiff?>(null, change.diff) {
        value = withContext(Dispatchers.Default) {
            val jobContext = currentCoroutineContext()
            indexDiff(change.diff) { jobContext.ensureActive() }
        }
    }.value
    val parsed = indexed?.takeIf { it.source == change.diff }
    if (parsed == null) {
        Text("正在整理文件差异…", color = G.inkMuted, modifier = modifier.padding(12.dp))
        return
    }
    val initialLimit = if (inlineCompact) 16 else 28
    var expanded by remember(change.diff, inlineCompact) { mutableStateOf(false) }
    val visibleCount = if (expanded) parsed.size else minOf(parsed.size, initialLimit)
    val added = parsed.summary.added
    val removed = parsed.summary.removed
    val addedBg = G.diffAddedBg; val addedInk = G.diffAddedInk
    val removedBg = G.diffRemovedBg; val removedInk = G.diffRemovedInk
    val hunkBg = G.diffHunkBg; val hunkInk = G.diffHunkInk
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1300); copied = false } }

    val diffActions = LocalDiffActions.current
    val promptSender = LocalChatPromptSender.current
    var reviewMode by remember(change.path, change.diff) { mutableStateOf(false) }
    var activeCommentRow by remember(change.path, change.diff) { mutableStateOf<Int?>(null) }
    var commentDraft by remember(change.path, change.diff) { mutableStateOf("") }
    val rowComments = remember(change.path, change.diff) { mutableStateMapOf<Int, Pair<String, String>>() }
    val addedWordBg = if (G.dark) G.success.copy(alpha = 0.36f) else G.success.copy(alpha = 0.24f)
    val removedWordBg = if (G.dark) G.danger.copy(alpha = 0.36f) else G.danger.copy(alpha = 0.24f)
    val isRealFilePath = remember(change.path) {
        val p = change.path.trim()
        p.isNotEmpty() && !p.startsWith("本轮汇总") && p != "代码变更"
    }
    val largeOverwrite = remember(added, removed, change.kind) { isLargeOverwriteDiff(added, removed, change.kind) }
    val firstLine = parsed.summary.firstChangedLine

    val cleanPath = change.path.trimStart('/')
    val slash = cleanPath.lastIndexOf('/')
    val dir = if (slash >= 0) cleanPath.substring(0, slash + 1) else ""
    val fileName = if (slash >= 0) cleanPath.substring(slash + 1) else cleanPath

    Surface(
        modifier.fillMaxWidth(),
        shape = D.shape(11.dp),
        color = G.surface,
        border = BorderStroke(D.borderWidth, if (largeOverwrite) G.warning.copy(alpha = 0.55f) else G.border),
    ) {
        Column {
            val badge = when (change.kind) { "add" -> "新增"; "delete" -> "删除"; else -> "修改" }
            val kindFg = when (change.kind) { "add" -> G.success; "delete" -> G.danger; else -> G.accent }
            val kindBg = when (change.kind) { "add" -> G.successTint; "delete" -> G.dangerTint; else -> G.accentContainer }
            val headerBg = if (G.dark) G.surfaceElevated else G.surfaceSubtle
            val hasActions = (promptSender != null && parsed.size > 0) ||
                (isRealFilePath && diffActions?.onOpenInEditor != null && change.kind != "delete") ||
                (isRealFilePath && diffActions?.onRevertFile != null) ||
                change.diff.isNotBlank()

            Column(Modifier.fillMaxWidth().background(headerBg)) {
                // 第一行：文件类型 + 文件路径（始终拥有充足水平空间）+ 增删行数徽章
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(fileDiffIcon(change.kind), contentDescription = null, tint = kindFg, modifier = Modifier.size(13.5.dp))
                    TagPill(badge, fg = kindFg, bg = kindBg)
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        if (dir.isNotEmpty()) {
                            Text(
                                dir,
                                fontFamily = Mono,
                                fontSize = 10.5.sp,
                                color = G.inkSubtle,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }
                        Text(
                            fileName,
                            fontFamily = Mono,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = G.ink,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (added > 0) {
                        Text(
                            "+$added",
                            fontFamily = Mono,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = addedInk,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .clip(D.shape(5.dp))
                                .background(addedBg)
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                    if (removed > 0) {
                        Text(
                            "-$removed",
                            fontFamily = Mono,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = removedInk,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .clip(D.shape(5.dp))
                                .background(removedBg)
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                }
                // 第二行：独立轻量操作条（批注 / 编辑 / 撤回 / 复制），可横向滚动防窄屏挤压，杜绝文字竖排或被挤出屏幕
                if (hasActions) {
                    Hairline()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (promptSender != null && parsed.size > 0) {
                            DiffHeaderActionChip(
                                label = if (rowComments.isNotEmpty()) "批注 ${rowComments.size}" else if (reviewMode) "批注中" else "批注",
                                icon = GaliaisIcons.Quote,
                                fg = if (reviewMode || rowComments.isNotEmpty()) G.accent else G.inkMuted,
                                bg = if (reviewMode || rowComments.isNotEmpty()) G.accentContainer else G.surface,
                                onClick = { reviewMode = !reviewMode; if (!reviewMode) activeCommentRow = null },
                            )
                        }
                        if (isRealFilePath && diffActions?.onOpenInEditor != null && change.kind != "delete") {
                            DiffHeaderActionChip(
                                label = "编辑",
                                icon = GaliaisIcons.Edit,
                                fg = G.accent,
                                bg = G.surface,
                                onClick = { diffActions.onOpenInEditor.invoke(change.path, firstLine) },
                            )
                        }
                        if (isRealFilePath && diffActions?.onRevertFile != null) {
                            DiffHeaderActionChip(
                                label = "撤回",
                                icon = GaliaisIcons.Undo,
                                fg = G.warning,
                                bg = G.surface,
                                onClick = { diffActions.onRevertFile.invoke(change.path) },
                            )
                        }
                        if (change.diff.isNotBlank()) {
                            DiffHeaderActionChip(
                                label = if (copied) "已复制" else "复制",
                                icon = if (copied) GaliaisIcons.Check else GaliaisIcons.Copy,
                                fg = if (copied) G.success else G.inkMuted,
                                bg = if (copied) G.successTint else G.surface,
                                onClick = {
                                    scope.launch {
                                        clipboard.setClipEntry(ClipData.newPlainText("diff", change.diff).toClipEntry())
                                        copied = true
                                    }
                                },
                            )
                        }
                    }
                }
            }
            if (largeOverwrite) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(G.warningTint)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(GaliaisIcons.AlertTriangle, contentDescription = null, tint = G.warning, modifier = Modifier.size(13.dp))
                    Text(
                        "大范围覆写（+$added / -$removed 行），请仔细核验改动",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = G.ink,
                        modifier = Modifier.weight(1f),
                    )
                    if (isRealFilePath && diffActions?.onRevertFile != null) {
                        TagPill("回滚此文件", fg = G.warning, bg = G.surface, border = G.warning.copy(alpha = 0.45f), onClick = {
                            diffActions.onRevertFile.invoke(change.path)
                        })
                    }
                }
            }
            Hairline()
            val maxLineNo = parsed.summary.maxLineNumber
            val numDigits = remember(maxLineNo) { maxLineNo.toString().length.coerceAtLeast(3) }
            val numColWidth = (numDigits * 7.2f + 10f).dp
            val gutterDividerOffset = 3.dp + numColWidth * 2
            val dividerColor = G.border.copy(alpha = 0.65f)
            val renderDiffRow: @Composable (Int) -> Unit = { row ->
                val line = remember(parsed, row) { parsed[row] }
                val highlightSpan = remember(parsed, row) { pairedInlineHighlightForRow(parsed, row) }
                val (bg, fg, stripe) = when (line.kind) {
                    '+' -> Triple(addedBg, addedInk, G.success)
                    '-' -> Triple(removedBg, removedInk, G.danger)
                    '@' -> Triple(hunkBg, hunkInk, G.accent)
                    else -> Triple(Color.Transparent, G.ink, Color.Transparent)
                }
                val wordHiBg = when (line.kind) {
                    '+' -> addedWordBg
                    '-' -> removedWordBg
                    else -> Color.Transparent
                }
                val lineLabel = when {
                    line.newNumber != null -> "L${line.newNumber}"
                    line.oldNumber != null -> "旧L${line.oldNumber}"
                    else -> "行${row + 1}"
                }
                val existingNote = rowComments[row]?.second
                Column(Modifier.fillMaxWidth()) {
                // 使用 drawBehind 绘制左侧状态色条与动态宽度的行号分隔线，消除逐行 IntrinsicSize.Min 双次测量卡顿。
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(bg)
                        .then(
                            if (reviewMode && line.kind != '@') Modifier.clickable {
                                activeCommentRow = if (activeCommentRow == row) null else row
                                commentDraft = rowComments[row]?.second.orEmpty()
                            } else Modifier,
                        )
                        .drawBehind {
                            if (stripe != Color.Transparent) {
                                drawRect(color = stripe, size = Size(3.dp.toPx(), size.height))
                            }
                            drawRect(
                                color = dividerColor,
                                topLeft = Offset(gutterDividerOffset.toPx(), 0f),
                                size = Size(0.75.dp.toPx(), size.height),
                            )
                        }
                        .padding(start = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        line.oldNumber?.toString() ?: "",
                        fontFamily = Mono,
                        fontSize = D.codeSize(10f),
                        color = G.inkSubtle,
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        modifier = Modifier.width(numColWidth).padding(horizontal = 3.dp, vertical = 1.dp),
                    )
                    Text(
                        line.newNumber?.toString() ?: "",
                        fontFamily = Mono,
                        fontSize = D.codeSize(10f),
                        color = if (existingNote != null) G.accent else G.inkSubtle,
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        modifier = Modifier.width(numColWidth).padding(end = 5.dp, top = 1.dp, bottom = 1.dp),
                    )
                    val marker = when (line.kind) {
                        '+' -> "+"
                        '-' -> "-"
                        ' ' -> " "
                        else -> ""
                    }
                    if (line.text.length > 8_000) {
                        CodeContent(AnnotatedString(marker + line.text, SpanStyle(color = fg)),
                            modifier = Modifier.weight(1f), baseSize = 11.5f, contentPadding = 4.dp, softWrap = true)
                    } else {
                        val styledLine = remember(marker, line.text, highlightSpan, fg, wordHiBg) {
                            if (highlightSpan == null || wordHiBg == Color.Transparent) {
                                AnnotatedString(marker + line.text)
                            } else {
                                buildAnnotatedString {
                                    append(marker)
                                    val base = marker.length
                                    append(line.text)
                                    val s = (base + highlightSpan.first).coerceIn(base, length)
                                    val e = (base + highlightSpan.last + 1).coerceIn(s, length)
                                    if (e > s) addStyle(SpanStyle(background = wordHiBg, fontWeight = FontWeight.SemiBold), s, e)
                                }
                            }
                        }
                        Text(
                            styledLine,
                            fontFamily = Mono,
                            fontSize = D.codeSize(11.5f),
                            lineHeight = D.codeSize(16.5f),
                            color = fg,
                            softWrap = false,
                            modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(start = 7.75.dp, end = 14.dp, top = 1.dp, bottom = 1.dp),
                        )
                    }
                }
                if (existingNote != null && activeCommentRow != row) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(G.accentContainer.copy(alpha = 0.65f))
                            .clickable { activeCommentRow = row; commentDraft = existingNote }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("批注 $lineLabel", fontFamily = Mono, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = G.accent)
                        Text(existingNote, fontSize = 11.sp, color = G.ink, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    }
                }
                if (activeCommentRow == row) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(G.surfaceSubtle)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        GaliaisTextField(
                            value = commentDraft,
                            onValueChange = { commentDraft = it },
                            placeholder = { Text("输入对 ${change.path.substringAfterLast('/')} $lineLabel 的修改意见…") },
                            singleLine = false,
                            maxLines = 3,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        SolActionStrip(spacing = 6.dp) {
                            if (existingNote != null) {
                                SolButton(
                                    text = "删除",
                                    onClick = {
                                        rowComments.remove(row)
                                        activeCommentRow = null
                                    },
                                    variant = SolButtonVariant.Tonal,
                                    tone = SolTone.Danger,
                                    size = SolSize.Sm,
                                )
                            }
                            SolButton(
                                text = "取消",
                                onClick = { activeCommentRow = null },
                                variant = SolButtonVariant.Tonal,
                                tone = SolTone.Neutral,
                                size = SolSize.Sm,
                            )
                            SolButton(
                                text = "保存批注",
                                enabled = commentDraft.isNotBlank(),
                                onClick = {
                                    rowComments[row] = "$lineLabel (${line.text.trim().take(60)})" to commentDraft.trim()
                                    activeCommentRow = null
                                },
                                variant = SolButtonVariant.Solid,
                                tone = SolTone.Accent,
                                size = SolSize.Sm,
                            )
                        }
                    }
                }
                }
            }
            if (visibleCount <= 32) {
                Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    for (row in 0 until visibleCount) renderDiffRow(row)
                }
            } else {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = if (expanded) 460.dp else 240.dp).padding(vertical = 4.dp)) {
                    items(visibleCount, key = { it }, contentType = { "diff-row" }) { row -> renderDiffRow(row) }
                }
            }
            if (rowComments.isNotEmpty() && promptSender != null) {
                Hairline()
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(G.accentContainer.copy(alpha = 0.5f))
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("已添加 ${rowComments.size} 条行级批注", fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = G.accent, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    CompactActionButton("发送给 Agent", primary = true, onClick = {
                        val msg = buildString {
                            append("请根据以下针对 `${change.path}` 的行级代码评审意见进行修改：\n")
                            rowComments.toSortedMap().values.forEach { (loc, note) ->
                                append("- $loc: $note\n")
                            }
                        }.trim()
                        promptSender(msg)
                        rowComments.clear()
                        reviewMode = false
                    })
                }
            }
            if (parsed.size > initialLimit) {
                Hairline()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(G.surfaceSubtle.copy(alpha = 0.7f))
                        .clickable { expanded = !expanded }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text(
                        if (expanded) "收起至前 $initialLimit 行" else "展开全部 ${parsed.size} 行差异（剩余 ${parsed.size - initialLimit} 行）",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = G.accent,
                    )
                }
            }
            if (parsed.size == 0) Text("（没有可显示的改动内容）", fontSize = 12.sp, color = G.inkMuted, modifier = Modifier.padding(10.dp))
        }
    }
}

@Composable
private fun DiffHeaderActionChip(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    fg: Color,
    bg: Color,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = D.shape(6.dp),
        color = bg,
        border = BorderStroke(D.hairline, G.border.copy(alpha = 0.7f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(11.5.dp))
            Text(
                text = label,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = fg,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}
