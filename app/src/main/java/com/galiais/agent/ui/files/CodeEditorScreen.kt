package com.galiais.agent.ui.files

import com.galiais.agent.ui.GaliaisTextField

import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import com.galiais.agent.ui.CodeContent
import com.galiais.agent.ui.rememberBackgroundValue
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ArtifactKind
import com.galiais.agent.engine.ChatArtifact
import com.galiais.agent.engine.fs.CreateConflictPolicy
import com.galiais.agent.engine.fs.EditorDraft
import com.galiais.agent.engine.fs.EditorDraftStore
import com.galiais.agent.engine.fs.FileRef
import com.galiais.agent.engine.fs.RevisionConflictException
import com.galiais.agent.engine.fs.TextEncodingException
import com.galiais.agent.engine.fs.FileRevision
import com.galiais.agent.engine.fs.LargeSearchHit
import com.galiais.agent.engine.fs.LineEnding
import com.galiais.agent.engine.fs.SparseLineIndex
import com.galiais.agent.engine.fs.TextCodec
import com.galiais.agent.engine.fs.TextEncoding
import com.galiais.agent.engine.fs.TextPageChunk
import com.galiais.agent.engine.fs.formatFileSize
import com.galiais.agent.ui.ArtifactStudioSheet
import com.galiais.agent.ui.CodePalette
import com.galiais.agent.ui.CompactActionButton
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisAlertDialog
import com.galiais.agent.ui.GaliaisDropdownMenu
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.GaliaisMenuRow
import com.galiais.agent.ui.GaliaisSheet
import com.galiais.agent.ui.HeaderDivider
import com.galiais.agent.ui.HeaderProgressSlot
import com.galiais.agent.ui.MenuDivider
import com.galiais.agent.ui.Mono
import com.galiais.agent.ui.PrimaryPillButton
import com.galiais.agent.ui.RPrefs
import com.galiais.agent.ui.SecondaryPillButton
import com.galiais.agent.ui.SelectableChip
import com.galiais.agent.ui.SyncFullscreenDialogWindow
import com.galiais.agent.ui.SyntaxHighlight
import com.galiais.agent.ui.TagPill
import com.galiais.agent.ui.galiaisTextFieldColors
import com.galiais.agent.ui.visualArtifactKindForFile
import com.galiais.agent.ui.validateFileSearchRegex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.regex.PatternSyntaxException

private const val MAX_INLINE_HIGHLIGHT_CHARS = 350_000
private const val LARGE_FILE_THRESHOLD_BYTES = 1_500_000L

private val ACCESSORY_SYMBOLS = listOf(
    "{", "}", "(", ")", "[", "]", "<", ">", "=", ":", ";", "\"", "'", "/", "\\", "|", "&", "_", "-", "->", "=>", "$", "`",
)

internal data class EditorSearchResult(
    val matches: List<IntRange>,
    val truncated: Boolean = false,
    val regexError: String? = null,
)

/** Keep regex backtracking bounded even when findAll cannot yield its first match. */
private class EditorSearchText(private val text: CharSequence, private val check: () -> Unit) : CharSequence {
    override val length: Int get() = text.length
    override fun get(index: Int): Char { check(); return text[index] }
    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
        EditorSearchText(text.subSequence(startIndex, endIndex), check)
    override fun toString(): String = text.toString()
}

internal fun findEditorMatches(
    text: String,
    query: String,
    caseSensitive: Boolean,
    useRegex: Boolean,
    maxMatches: Int = 5_000,
): EditorSearchResult {
    if (query.isEmpty()) return EditorSearchResult(emptyList())
    val limit = maxMatches.coerceAtLeast(0)
    val matches = ArrayList<IntRange>(minOf(limit, 256))
    fun checkCancelled() {
        if (Thread.currentThread().isInterrupted) throw CancellationException("查找已取消")
    }
    if (!useRegex) {
        var offset = 0
        while (offset <= text.length) {
            checkCancelled()
            val start = text.indexOf(query, offset, ignoreCase = !caseSensitive)
            if (start < 0) break
            if (matches.size == limit) return EditorSearchResult(matches, truncated = true)
            matches += start until start + query.length
            // Non-overlapping ranges keep single and whole-document replacement consistent.
            offset = start + query.length
        }
        return EditorSearchResult(matches)
    }
    val regex = try {
        Regex(query, if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE))
    } catch (e: PatternSyntaxException) {
        return EditorSearchResult(emptyList(), regexError = "正则表达式无效：${e.description ?: "请检查语法"}")
    }
    val deadline = System.nanoTime() + 250_000_000L
    fun checkBudget() {
        checkCancelled()
        if (System.nanoTime() >= deadline) throw SearchBudgetExceeded()
    }
    var reads = 0
    val source = EditorSearchText(text) { if (++reads % 1024 == 0) checkBudget() }
    return try {
        for (match in regex.findAll(source)) {
            checkBudget()
            val range = match.range
            // Kotlin's iterator advances after empty matches; they must never be editable hits.
            if (range.isEmpty()) continue
            if (matches.size == limit) return EditorSearchResult(matches, truncated = true)
            matches += range
        }
        EditorSearchResult(matches)
    } catch (e: SearchBudgetExceeded) {
        EditorSearchResult(emptyList(), regexError = e.message)
    } catch (_: StackOverflowError) {
        EditorSearchResult(emptyList(), regexError = "正则表达式过于复杂，请简化表达式")
    }
}

/** 编辑态实时窗口化语法高亮（最高支持 350KB）+ 搜索命中着色转换器（严格 1:1 OffsetMapping.Identity，中文 IME 零错位）。 */
private class CodeEditorVisualTransformation(
    private val lang: String?,
    private val palette: CodePalette,
    private val matches: List<IntRange>,
    private val activeMatchIdx: Int,
    private val matchBg: androidx.compose.ui.graphics.Color,
    private val activeMatchBg: androidx.compose.ui.graphics.Color,
    private val visibleStartChar: Int = 0,
    private val visibleEndChar: Int = 36_000,
) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val raw = text.text
        if (raw.isEmpty()) return TransformedText(text, OffsetMapping.Identity)
        val base = if (raw.length <= MAX_INLINE_HIGHLIGHT_CHARS) {
            SyntaxHighlight.highlightWindowed(raw, lang, palette, visibleStartChar, visibleEndChar)
        } else {
            AnnotatedString(raw, SpanStyle(color = palette.ink))
        }
        val visibleMatches = visibleMatchRanges(matches, visibleStartChar, visibleEndChar)
        if (visibleMatches.isEmpty()) return TransformedText(base, OffsetMapping.Identity)
        val activeMatch = matches.getOrNull(activeMatchIdx)
        val combined = buildAnnotatedString {
            append(base)
            visibleMatches.forEach { r ->
                val s = r.first.coerceIn(0, raw.length)
                val e = (r.last + 1).coerceIn(s, raw.length)
                if (s < e) {
                    addStyle(SpanStyle(background = if (r == activeMatch) activeMatchBg else matchBg), s, e)
                }
            }
        }
        return TransformedText(combined, OffsetMapping.Identity)
    }
}

/** 构造磁盘最新版本与本地草稿的精准行级 Diff（复用 Myers + 锚点算法，用于 3-Way 冲突解决与文件对比）。 */
internal fun computeLineDiffLines(diskText: String, localText: String, maxLines: Int = 240): List<Pair<Char, String>> =
    com.galiais.agent.engine.computeMyersLineDiff(diskText, localText, maxLines)

/** 专业级全屏代码与文本编辑器（含实时语法高亮、行号、Undo/Redo、查找替换、符号大纲、编码/换行符切换、大文件分页与 3-Way 冲突 Diff）。 */
@Composable
fun CodeEditorDialog(
    app: GaliaisApplication,
    fileRef: FileRef,
    initialLine: Int? = null,
    onDismiss: () -> Unit,
    onSaved: () -> Unit = {},
    onSendToAgent: ((cwd: String, reference: String) -> Unit)? = null,
    onSaveExternal: ((FileRef) -> Unit)? = null,
) {
    val fm = app.fileManager
    val scope = rememberCoroutineScope()
    val prefs = RPrefs
    val lang = remember(fileRef.path) { SyntaxHighlight.languageFromPath(fileRef.path) }
    val visualKind = remember(fileRef.path) { visualArtifactKindForFile(fileRef.path) }

    var loading by remember(fileRef) { mutableStateOf(true) }
    var saving by remember(fileRef) { mutableStateOf(false) }
    var error by remember(fileRef) { mutableStateOf<String?>(null) }
    var documentLoadJob by remember(fileRef) { mutableStateOf<Job?>(null) }
    var sparseIndexJob by remember(fileRef) { mutableStateOf<Job?>(null) }
    var largePageNavJob by remember(fileRef) { mutableStateOf<Job?>(null) }
    var largePageEditEpoch by remember(fileRef) { mutableIntStateOf(0) }

    DisposableEffect(fileRef) {
        onDispose {
            documentLoadJob?.cancel()
            sparseIndexJob?.cancel()
            largePageNavJob?.cancel()
        }
    }

    // 普通可编辑文档态
    var field by remember(fileRef) { mutableStateOf(TextFieldValue("")) }
    var savedText by remember(fileRef) { mutableStateOf("") }
    var diskRevision by remember(fileRef) { mutableStateOf("") }
    var encoding by remember(fileRef) { mutableStateOf(TextEncoding.UTF_8) }
    var lineEnding by remember(fileRef) { mutableStateOf(LineEnding.LF) }
    var savedEncoding by remember(fileRef) { mutableStateOf(TextEncoding.UTF_8) }
    var savedLineEnding by remember(fileRef) { mutableStateOf(LineEnding.LF) }
    var mixedLineEndings by remember(fileRef) { mutableStateOf(false) }
    var totalFileBytes by remember(fileRef) { mutableStateOf(0L) }
    var pendingRecoveryDraft by remember(fileRef) { mutableStateOf<EditorDraft?>(null) }
    var gutterMarkers by remember(fileRef) { mutableStateOf<Map<Int, Char>>(emptyMap()) }

    // 大文件分页 + 局部窗口编辑模式（>1.5MB，零 OOM）
    var largeFileMode by remember(fileRef) { mutableStateOf(false) }
    var largeStagedFile by remember(fileRef) { mutableStateOf<File?>(null) }
    var largePage by remember(fileRef) { mutableStateOf<TextPageChunk?>(null) }
    var largePageIdx by remember(fileRef) { mutableIntStateOf(0) }
    var largeLineIndex by remember(fileRef) { mutableStateOf<SparseLineIndex?>(null) }
    var largeFileMtimeMs by remember(fileRef) { mutableStateOf(0L) }
    var editingLargePage by remember(fileRef) { mutableStateOf(false) }
    var largePageField by remember(fileRef) { mutableStateOf(TextFieldValue("")) }
    var showLargeSearch by remember(fileRef) { mutableStateOf(false) }
    var largeSearchQuery by remember(fileRef) { mutableStateOf("") }
    var largeSearchRegex by remember(fileRef) { mutableStateOf(false) }
    var largeSearchCase by remember(fileRef) { mutableStateOf(false) }
    var largeSearchBusy by remember(fileRef) { mutableStateOf(false) }
    var largeSearchGeneration by remember(fileRef) { mutableIntStateOf(0) }
    var largeSearchHits by remember(fileRef) { mutableStateOf<List<LargeSearchHit>>(emptyList()) }
    var largeSearchError by remember(fileRef) { mutableStateOf<String?>(null) }

    // Undo / Redo 历史栈
    val undoStack = remember(fileRef) { mutableStateListOf<TextFieldValue>() }
    val redoStack = remember(fileRef) { mutableStateListOf<TextFieldValue>() }
    var lastEditMs by remember(fileRef) { mutableStateOf(0L) }

    // 工具浮层态
    var showFindBar by remember { mutableStateOf(false) }
    var findQuery by remember { mutableStateOf("") }
    var replaceQuery by remember { mutableStateOf("") }
    var findRegex by remember { mutableStateOf(false) }
    var findCase by remember { mutableStateOf(false) }
    var activeMatchIdx by remember { mutableIntStateOf(0) }
    var showOutline by remember { mutableStateOf(false) }
    var showGoToLine by remember { mutableStateOf(false) }
    var showEncodingSheet by remember { mutableStateOf(false) }
    var confirmDiscard by remember(fileRef) { mutableStateOf(false) }
    var pendingDiscardAction by remember(fileRef) { mutableStateOf<(() -> Unit)?>(null) }
    var conflictRevision by remember(fileRef) { mutableStateOf("") }
    var encodingError by remember(fileRef) { mutableStateOf<String?>(null) }
    var conflictDiskText by remember(fileRef) { mutableStateOf<String?>(null) }
    var previewArtifact by remember { mutableStateOf<ChatArtifact?>(null) }
    var fontScale by remember { mutableStateOf(1.0f) }
    var showEditorMenu by remember { mutableStateOf(false) }

    val vScroll = rememberScrollState()
    val hScroll = rememberScrollState()
    val density = LocalDensity.current
    val editorFontSize = D.codeSize(12.5f * fontScale)
    val editorLineHeight = D.codeSize(19.5f * fontScale)
    val editorLineHeightPx = with(density) { editorLineHeight.toPx() }

    val largePageDirty = largeFileMode && editingLargePage && largePageField.text != largePage?.content.orEmpty()
    val isDirty = (!largeFileMode && (field.text != savedText || encoding != savedEncoding || lineEnding != savedLineEnding)) || largePageDirty
    val latestIsDirty by rememberUpdatedState(isDirty)
    var replacingAll by remember { mutableStateOf(false) }
    val textToSearch = field.text
    val queryToSearch = findQuery
    val regexToSearch = findRegex
    val caseToSearch = findCase
    val findVisible = showFindBar && !largeFileMode
    val searchResult by rememberBackgroundValue(EditorSearchResult(emptyList()), fileRef, textToSearch, queryToSearch, regexToSearch, caseToSearch, findVisible) {
        if (!findVisible) EditorSearchResult(emptyList()) else runInterruptible {
            findEditorMatches(textToSearch, queryToSearch, caseToSearch, regexToSearch, maxMatches = 5_000)
        }
    }
    val matches = searchResult.matches
    val activeIdx = activeMatchIdx.coerceIn(0, matches.lastIndex.coerceAtLeast(0))
    LaunchedEffect(matches.size) {
        if (matches.isEmpty()) activeMatchIdx = 0
        else activeMatchIdx = activeMatchIdx.coerceIn(0, matches.lastIndex)
    }

    var lastDraftSaved by remember(fileRef) { mutableStateOf<Long?>(null) }
    var draftFailure by remember(fileRef) { mutableStateOf<String?>(null) }
    suspend fun persistDraft(revision: String, text: String, enc: TextEncoding, ending: LineEnding) {
        draftFailure = withContext(Dispatchers.IO) {
            val ok = runCatching { EditorDraftStore.saveDraft(app, fileRef, revision, text, enc, ending) }.getOrDefault(false)
            when {
                ok -> null
                text.length > EditorDraftStore.MAX_SINGLE_DRAFT_BYTES ||
                    text.toByteArray(Charsets.UTF_8).size > EditorDraftStore.MAX_SINGLE_DRAFT_BYTES -> "草稿超过 2 MiB，本次修改未落盘"
                else -> "草稿写入失败，本次修改未落盘"
            }
        }
        if (draftFailure == null) lastDraftSaved = System.currentTimeMillis()
    }

    // 1.5s 防抖自动保存本地草稿，防止系统杀后台或意外闪退丢失代码
    LaunchedEffect(fileRef, diskRevision, field.text, isDirty, largeFileMode, encoding, lineEnding, saving) {
        if (largeFileMode || !isDirty || saving) return@LaunchedEffect
        delay(1500)
        persistDraft(diskRevision, field.text, encoding, lineEnding)
    }

    // 400ms 防抖计算 Gutter 实时修改边条（增/改/删）
    LaunchedEffect(field.text, savedText, largeFileMode) {
        if (largeFileMode || field.text == savedText) {
            gutterMarkers = emptyMap()
            return@LaunchedEffect
        }
        delay(400)
        val snapSaved = savedText
        val snapCurrent = field.text
        gutterMarkers = withContext(Dispatchers.Default) {
            computeGutterDiffMarkers(snapSaved, snapCurrent)
        }
    }

    // 大文件流式关键词/正则搜索防抖
    LaunchedEffect(showLargeSearch, largeSearchQuery, largeSearchRegex, largeSearchCase, largeStagedFile, encoding) {
        val gen = ++largeSearchGeneration
        val sf = largeStagedFile
        largeSearchBusy = true
        try {
            if (largeSearchGeneration == gen) {
                largeSearchError = null
                largeSearchHits = emptyList()
            }
            if (!showLargeSearch || largeSearchQuery.isBlank() || sf == null) return@LaunchedEffect
            val regexError = validateFileSearchRegex(largeSearchQuery, largeSearchRegex)
            if (regexError != null) {
                if (largeSearchGeneration == gen) largeSearchError = regexError
                return@LaunchedEffect
            }
            delay(260)
            val hits = withContext(Dispatchers.IO) {
                TextCodec.searchLargeFile(sf, largeSearchQuery, useRegex = largeSearchRegex, caseSensitive = largeSearchCase, encoding = encoding)
            }
            if (largeSearchGeneration == gen) largeSearchHits = hits
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            if (largeSearchGeneration == gen) {
                largeSearchError = e.message?.takeIf { it.isNotBlank() } ?: "搜索失败，请重试"
            }
        } finally {
            if (largeSearchGeneration == gen) largeSearchBusy = false
        }
    }

    fun applyEdit(nextRaw: TextFieldValue, forcePushUndo: Boolean = false, enableSmartIndent: Boolean = false) {
        val next = if (enableSmartIndent) applySmartEnterIndent(field, nextRaw, prefs.editorTabSize) else nextRaw
        val now = System.currentTimeMillis()
        if (next.text != field.text) {
            if (forcePushUndo || undoStack.isEmpty() || now - lastEditMs > 650L ||
                kotlin.math.abs(next.text.length - field.text.length) > 12 || next.text.endsWith("\n")
            ) {
                undoStack.add(field)
                var undoChars = undoStack.sumOf { it.text.length }
                while (undoStack.size > 1 && (undoStack.size > 180 || undoChars > 8_000_000)) {
                    undoChars -= undoStack.removeAt(0).text.length
                }
            }
            redoStack.clear()
            lastEditMs = now
        }
        field = next
    }

    fun requestDiscardingEdits(action: () -> Unit) {
        if (latestIsDirty) {
            pendingDiscardAction = action
            confirmDiscard = true
        } else {
            action()
        }
    }

    fun loadLargePage(resolvePageIndex: (File, SparseLineIndex?) -> Int) {
        if (saving || loading) return
        val sf = largeStagedFile ?: return
        requestDiscardingEdits {
            val pageEncoding = encoding
            val lineIndex = largeLineIndex
            largePageNavJob?.cancel()
            val startEpoch = largePageEditEpoch
            // The current edits have been confirmed for discard (or the page is unchanged).
            editingLargePage = false
            largePageNavJob = scope.launch {
                try {
                    val chunk = withContext(Dispatchers.IO) {
                        val pageIdx = resolvePageIndex(sf, lineIndex)
                        TextCodec.readTextPage(sf, pageIdx, encoding = pageEncoding, lineIndex = lineIndex)
                    }
                    if (startEpoch != largePageEditEpoch || editingLargePage) return@launch
                    if (largeStagedFile != sf || encoding != pageEncoding) return@launch
                    largePageIdx = chunk.pageIndex
                    largePage = chunk
                } catch (c: CancellationException) {
                    throw c
                } catch (failure: Exception) {
                    error = "读取页面失败：${failure.message}"
                }
            }
        }
    }

    fun openLargePage(pageIdx: Int) = loadLargePage { _, _ -> pageIdx }

    fun jumpToLine(lineNo: Int) {
        if (largeFileMode) {
            loadLargePage { sf, lineIndex ->
                val offset = TextCodec.byteOffsetForLine(sf, lineNo.coerceAtLeast(1), lineIndex)
                (offset / (64 * 1024)).toInt()
            }
            return
        }
        val text = field.text
        var cur = 1
        var off = 0
        while (cur < lineNo && off < text.length) {
            val nl = text.indexOf('\n', off)
            if (nl < 0) { off = text.length; break }
            off = nl + 1
            cur++
        }
        field = field.copy(selection = TextRange(off))
        val targetPx = ((lineNo - 3).coerceAtLeast(0) * editorLineHeightPx).toInt()
        scope.launch { vScroll.animateScrollTo(targetPx) }
    }

    fun insertAtCursor(snippet: String) {
        applyEdit(applySymbolOrWrap(field, snippet), forcePushUndo = true)
    }

    fun indentSelectedLines(outdent: Boolean) {
        val t = field.text
        val s = field.selection.min.coerceIn(0, t.length)
        val e = field.selection.max.coerceIn(s, t.length)
        val lineStart = t.lastIndexOf('\n', (s - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
        val lineEnd = t.indexOf('\n', e).let { if (it < 0) t.length else it }
        val pad = " ".repeat(prefs.editorTabSize)
        val block = t.substring(lineStart, lineEnd)
        val updated = block.lines().joinToString("\n") { line ->
            if (!outdent) pad + line
            else when {
                line.startsWith(pad) -> line.removePrefix(pad)
                line.startsWith("\t") -> line.removePrefix("\t")
                else -> line.dropWhile { it == ' ' }.let { rest ->
                    val stripped = (line.length - rest.length).coerceAtMost(prefs.editorTabSize)
                    line.substring(stripped)
                }
            }
        }
        val next = t.substring(0, lineStart) + updated + t.substring(lineEnd)
        applyEdit(TextFieldValue(next, TextRange(lineStart, lineStart + updated.length)), forcePushUndo = true)
    }

    fun toggleLineComment() {
        val prefix = when (lang) {
            "python", "bash", "yaml", "toml", "conf", "dockerfile", "makefile", "ruby" -> "# "
            "sql", "lua" -> "-- "
            else -> "// "
        }
        val t = field.text
        val s = field.selection.min.coerceIn(0, t.length)
        val lineStart = t.lastIndexOf('\n', (s - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
        val lineEnd = t.indexOf('\n', s).let { if (it < 0) t.length else it }
        val line = t.substring(lineStart, lineEnd)
        val trimmed = line.trimStart()
        val indent = line.substring(0, line.length - trimmed.length)
        val replaced = if (trimmed.startsWith(prefix.trim())) {
            indent + trimmed.removePrefix(prefix).removePrefix(prefix.trim())
        } else {
            indent + prefix + trimmed
        }
        val next = t.substring(0, lineStart) + replaced + t.substring(lineEnd)
        applyEdit(TextFieldValue(next, TextRange(lineStart + replaced.length)), forcePushUndo = true)
    }

    fun loadDocument(encodingOverride: TextEncoding? = null, discardDraft: Boolean = false) {
        if (saving) return
        documentLoadJob?.cancel()
        sparseIndexJob?.cancel()
        largePageNavJob?.cancel()
        largeLineIndex = null
        documentLoadJob = scope.launch {
            loading = true; error = null
            try {
                val node = try {
                    fm.stat(fileRef)
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Exception) {
                    null
                }
                totalFileBytes = node?.size ?: 0L
                if (totalFileBytes > LARGE_FILE_THRESHOLD_BYTES) {
                    val staged = fm.stageReadableFile(fileRef)
                    val headSample = try {
                        fm.readHeaderBytes(fileRef, 65_536)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Exception) {
                        ByteArray(0)
                    }
                    val detectedEnc = encodingOverride ?: if (headSample.isNotEmpty()) TextCodec.detectEncoding(headSample) else TextEncoding.UTF_8
                    encoding = detectedEnc
                    lineEnding = TextCodec.decodeBytes(headSample, encodingOverride = detectedEnc).lineEnding
                    largeStagedFile = staged
                    largeFileMtimeMs = node?.lastModifiedMs ?: staged.lastModified()
                    largeFileMode = true
                    editingLargePage = false
                    val targetPageIdx = if (encodingOverride != null) largePageIdx else 0
                    largePageIdx = targetPageIdx
                    largePage = withContext(Dispatchers.IO) { TextCodec.readTextPage(staged, targetPageIdx, encoding = detectedEnc) }
                    // 后台流式构建稀疏行号索引，支持真实行号显示与精准跳行
                    sparseIndexJob?.cancel()
                    val startEpoch = largePageEditEpoch
                    sparseIndexJob = scope.launch {
                        try {
                            val idx = withContext(Dispatchers.IO) { TextCodec.buildSparseLineIndex(staged, encoding = detectedEnc) }
                            if (largeStagedFile != staged || encoding != detectedEnc) return@launch
                            largeLineIndex = idx
                            val cur = largePage
                            if (cur != null && !editingLargePage) {
                                val indexedPage = withContext(Dispatchers.IO) {
                                    TextCodec.readTextPage(staged, cur.pageIndex, encoding = detectedEnc, lineIndex = idx)
                                }
                                if (largePage === cur && largeStagedFile == staged && encoding == detectedEnc &&
                                    startEpoch == largePageEditEpoch && !editingLargePage && !latestIsDirty
                                ) {
                                    largePage = indexedPage
                                }
                            }
                            if (encodingOverride == null && initialLine != null && initialLine > 1 &&
                                largePageIdx == targetPageIdx && startEpoch == largePageEditEpoch &&
                                !editingLargePage && !latestIsDirty
                            ) jumpToLine(initialLine)
                        } catch (c: CancellationException) {
                            throw c
                        } catch (e: Exception) {
                            error = "构建行号索引失败：${e.message}"
                        }
                    }
                } else {
                    largeFileMode = false
                    editingLargePage = false
                    val (doc, rev) = fm.readTextDocument(fileRef, encodingOverride = encodingOverride, maxBytes = 8L * 1024 * 1024)
                    field = TextFieldValue(doc.text)
                    savedText = doc.text
                    diskRevision = rev
                    savedEncoding = doc.encoding
                    savedLineEnding = doc.lineEnding
                    encoding = doc.encoding
                    lineEnding = doc.lineEnding
                    mixedLineEndings = doc.mixedLineEndings
                    totalFileBytes = doc.totalBytes
                    undoStack.clear(); redoStack.clear()
                    val draft = if (discardDraft) null else withContext(Dispatchers.IO) { EditorDraftStore.loadDraft(app, fileRef) }
                    lastDraftSaved = draft?.updatedAtMs
                    pendingRecoveryDraft = draft?.takeIf {
                        it.draftText != doc.text || it.encodingId != doc.encoding.id || it.lineEndingName != doc.lineEnding.name
                    }
                    if (initialLine != null && initialLine > 1) jumpToLine(initialLine)
                }
                if (discardDraft) withContext(Dispatchers.IO) { EditorDraftStore.clearDraft(app, fileRef) }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                error = "打开文件失败：${e.message}"
            } finally {
                if (isActive) loading = false
            }
        }
    }

    fun performSave(force: Boolean = false) {
        if (saving || loading) return
        val textToSave = field.text
        val encodingToSave = encoding
        val lineEndingToSave = lineEnding
        val baseRevision = if (force) conflictRevision else diskRevision
        saving = true
        scope.launch {
            error = null
            try {
                val newRev = try {
                    fm.writeTextDocument(fileRef, textToSave, encodingToSave, lineEndingToSave, expectedRevision = baseRevision)
                } catch (_: RevisionConflictException) {
                    val latest = fm.readTextDocument(fileRef)
                    conflictRevision = if (latest.first.truncated) "" else latest.second
                    conflictDiskText = latest.first.text
                    return@launch
                }
                savedText = textToSave
                savedEncoding = encodingToSave
                savedLineEnding = lineEndingToSave
                diskRevision = newRev
                mixedLineEndings = false
                conflictDiskText = null
                pendingRecoveryDraft = null
                val remainingText = field.text
                if (remainingText == textToSave) {
                    withContext(Dispatchers.IO) { EditorDraftStore.clearDraft(app, fileRef) }
                    lastDraftSaved = null
                    draftFailure = null
                } else persistDraft(newRev, remainingText, encoding, lineEnding)
                app.conversations.notify("已保存 ${fileRef.name}")
                onSaved()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                if (e is TextEncodingException) encodingError = e.message else error = "保存失败：${e.message}"
            } finally {
                saving = false
            }
        }
    }

    fun performSaveAsCopy() {
        if (saving || loading) return
        saving = true
        scope.launch {
            saving = true; error = null
            try {
                val base = fileRef.name
                val stem = base.substringBeforeLast('.', base)
                val ext = base.substringAfterLast('.', "").let { if (it == base || it.isEmpty()) "" else ".$it" }
                val bytes = TextCodec.encodeText(field.text, encoding, lineEnding)
                val created = fm.createFileInDirectory(
                    scope = fileRef.scope,
                    parentDir = fileRef.parentPath,
                    relativePath = "${stem}_copy$ext",
                    initialBytes = bytes,
                    conflictPolicy = CreateConflictPolicy.AUTO_RENAME,
                )
                conflictDiskText = null
                withContext(Dispatchers.IO) { EditorDraftStore.clearDraft(app, fileRef) }
                app.conversations.notify("已另存为副本：${created.name}")
                onSaved()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                if (e is TextEncodingException) {
                    conflictDiskText = null
                    encodingError = e.message
                } else error = "另存为副本失败：${e.message}"
            } finally {
                saving = false
            }
        }
    }

    fun performSaveLargePage() {
        val chunk = largePage ?: return
        if (saving || loading) return
        val pageText = largePageField.text
        val pageEncoding = encoding
        val pageLineEnding = lineEnding
        sparseIndexJob?.cancel()
        largePageNavJob?.cancel()
        saving = true
        scope.launch {
            saving = true; error = null
            try {
                // 非末页且原切片以换行结尾时保留尾部换行，避免与下一页首行意外粘连
                val needTrailingNl = chunk.endOffset < chunk.totalBytes && chunk.content.endsWith("\n") && !pageText.endsWith("\n")
                val patchedText = if (needTrailingNl) pageText + "\n" else pageText
                val replacement = TextCodec.encodeText(patchedText, pageEncoding, pageLineEnding, includeBom = chunk.startOffset == 0L)
                val updatedNode = fm.patchFileByteRange(
                    ref = fileRef,
                    startOffset = chunk.startOffset,
                    endOffset = chunk.endOffset,
                    replacementBytes = replacement,
                    expectedSizeBytes = chunk.totalBytes,
                    expectedMtimeMs = largeFileMtimeMs,
                    expectedRevision = FileRevision(largeFileMtimeMs, chunk.totalBytes, chunk.rangeSha256).encode(),
                )
                totalFileBytes = updatedNode.size
                largeFileMtimeMs = updatedNode.lastModifiedMs
                val refreshedStaged = fm.stageReadableFile(fileRef)
                val previousStaged = largeStagedFile
                largeStagedFile = refreshedStaged
                if (previousStaged != null && previousStaged.absolutePath != refreshedStaged.absolutePath) {
                    val viewerRoot = java.io.File(app.cacheDir, "file-viewer").canonicalPath
                    if (runCatching { previousStaged.canonicalPath.startsWith(viewerRoot + java.io.File.separator) }.getOrDefault(false)) {
                        runCatching { previousStaged.delete() }
                    }
                }
                val refreshedIdx = withContext(Dispatchers.IO) { TextCodec.buildSparseLineIndex(refreshedStaged, encoding = pageEncoding) }
                largeLineIndex = refreshedIdx
                largePage = withContext(Dispatchers.IO) {
                    TextCodec.readTextPage(refreshedStaged, chunk.pageIndex, encoding = pageEncoding, lineIndex = refreshedIdx)
                }
                editingLargePage = false
                app.conversations.notify("已局部保存第 ${chunk.pageIndex + 1} 页（${formatFileSize(updatedNode.size)}）")
                onSaved()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                if (e is TextEncodingException) encodingError = e.message else error = "局部保存失败：${e.message}"
            } finally {
                saving = false
            }
        }
    }

    LaunchedEffect(fileRef) { loadDocument() }
    DisposableEffect(fileRef) {
        onDispose {
            val staged = largeStagedFile
            largeStagedFile = null
            if (staged != null) {
                val viewerRoot = java.io.File(app.cacheDir, "file-viewer").canonicalPath
                if (runCatching { staged.canonicalPath.startsWith(viewerRoot + java.io.File.separator) }.getOrDefault(false)) {
                    runCatching { staged.delete() }
                }
            }
        }
    }

    val requestClose = { requestDiscardingEdits(onDismiss) }

    Dialog(
        onDismissRequest = requestClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        SyncFullscreenDialogWindow()
        Surface(color = G.canvas, modifier = Modifier.fillMaxSize()) {
            Column(
                Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
            ) {
                // 单层融合顶栏（56/64dp）：保留高频操作（撤销 / 查找 / 保存），其余收入「⋯」菜单，释放 40dp 编码区
                Row(
                    modifier = Modifier.fillMaxWidth().height(if (D.material) 64.dp else 56.dp).padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    IconButton(onClick = requestClose) {
                        Icon(GaliaisIcons.ArrowBack, contentDescription = "关闭编辑器", tint = G.ink, modifier = Modifier.size(20.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(
                                (if (isDirty) "● " else "") + fileRef.name,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isDirty) G.accent else G.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (fileRef.scope.isRootElevated) {
                                Surface(shape = D.shape(4.dp), color = G.warningTint) {
                                    Text("ROOT", fontFamily = Mono, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = G.warning, maxLines = 1, modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp))
                                }
                            }
                        }
                        Text(fileRef.path, fontFamily = Mono, fontSize = 11.sp, color = G.inkSubtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (!largeFileMode) {
                        IconButton(
                            enabled = undoStack.isNotEmpty(),
                            onClick = {
                                val prev = undoStack.removeAt(undoStack.lastIndex)
                                redoStack.add(field)
                                field = prev
                            },
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(GaliaisIcons.Undo, contentDescription = "撤销", tint = if (undoStack.isNotEmpty()) G.ink else G.inkSubtle, modifier = Modifier.size(18.dp))
                        }
                        IconButton(onClick = { showFindBar = !showFindBar }, modifier = Modifier.size(36.dp)) {
                            Icon(GaliaisIcons.Search, contentDescription = "查找替换", tint = if (showFindBar) G.accent else G.inkMuted, modifier = Modifier.size(18.dp))
                        }
                        CompactActionButton(
                            text = if (saving) "保存中" else "保存",
                            primary = isDirty && !saving,
                            enabled = !saving && !loading && isDirty,
                            onClick = { performSave(force = false) },
                        )
                    } else {
                        IconButton(onClick = { showLargeSearch = !showLargeSearch }, modifier = Modifier.size(36.dp)) {
                            Icon(GaliaisIcons.Search, contentDescription = "大文件流式搜索", tint = if (showLargeSearch) G.accent else G.inkMuted, modifier = Modifier.size(18.dp))
                        }
                        if (editingLargePage) {
                            CompactActionButton(
                                text = if (saving) "写入中" else "保存本页",
                                primary = largePageDirty && !saving,
                                enabled = largePageDirty && !saving && !loading,
                                onClick = { performSaveLargePage() },
                            )
                        } else {
                            CompactActionButton(
                                text = "编辑本页",
                                primary = false,
                                enabled = largePage != null && !loading,
                                onClick = {
                                    largePageEditEpoch++
                                    largePageNavJob?.cancel()
                                    largePageField = TextFieldValue(largePage?.content.orEmpty())
                                    editingLargePage = true
                                },
                            )
                        }
                    }
                    Box {
                        IconButton(onClick = { showEditorMenu = true }, modifier = Modifier.size(36.dp)) {
                            Icon(GaliaisIcons.MoreHoriz, contentDescription = "编辑器工具", tint = G.inkMuted, modifier = Modifier.size(18.dp))
                        }
                        GaliaisDropdownMenu(expanded = showEditorMenu, onDismissRequest = { showEditorMenu = false }) {
                            Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                if (!largeFileMode) {
                                    if (redoStack.isNotEmpty()) {
                                        GaliaisMenuRow("重做编辑", icon = GaliaisIcons.Redo, onClick = {
                                            showEditorMenu = false
                                            val next = redoStack.removeAt(redoStack.lastIndex)
                                            undoStack.add(field)
                                            field = next
                                        })
                                    }
                                    GaliaisMenuRow("符号与标题大纲", icon = GaliaisIcons.ListCheck, onClick = { showEditorMenu = false; showOutline = true })
                                    GaliaisMenuRow("跳转至指定行", icon = GaliaisIcons.Search, onClick = { showEditorMenu = false; showGoToLine = true })
                                    GaliaisMenuRow(
                                        title = if (prefs.fileEditorWordWrap) "关闭自动换行（显示行号）" else "开启自动换行",
                                        icon = GaliaisIcons.WrapText,
                                        onClick = { showEditorMenu = false; app.settings.setFileEditorWordWrap(!prefs.fileEditorWordWrap) },
                                    )
                                    GaliaisMenuRow(
                                        title = "切换字号（当前 ${(fontScale * 100).toInt()}%）",
                                        icon = GaliaisIcons.FontSize,
                                        onClick = {
                                            showEditorMenu = false
                                            fontScale = when {
                                                fontScale < 0.95f -> 1.0f
                                                fontScale < 1.15f -> 1.2f
                                                else -> 0.85f
                                            }
                                        },
                                    )
                                    GaliaisMenuRow("去除行尾多余空格", icon = GaliaisIcons.Code, onClick = {
                                        showEditorMenu = false
                                        val cleaned = trimTrailingWhitespace(field.text)
                                        if (cleaned != field.text) {
                                            applyEdit(TextFieldValue(cleaned, TextRange(field.selection.start.coerceAtMost(cleaned.length))), forcePushUndo = true)
                                            app.conversations.notify("已清理行尾多余空格")
                                        } else {
                                            app.conversations.notify("没有发现行尾多余空格")
                                        }
                                    })
                                    if (lang == "json") {
                                        GaliaisMenuRow("格式化 JSON", icon = GaliaisIcons.Code, onClick = {
                                            showEditorMenu = false
                                            val t = field.text.trim()
                                            val formatted = runCatching {
                                                if (t.startsWith("[")) JSONArray(t).toString(2) else JSONObject(t).toString(2)
                                            }.getOrElse { e -> error = "JSON 语法错误：${e.message}"; null }
                                            if (formatted != null) {
                                                error = null
                                                applyEdit(TextFieldValue(formatted), forcePushUndo = true)
                                            }
                                        })
                                    } else if (lang == "xml") {
                                        GaliaisMenuRow("格式化 XML / HTML", icon = GaliaisIcons.Code, onClick = {
                                            showEditorMenu = false
                                            val formatted = formatXmlBasic(field.text, prefs.editorTabSize)
                                            if (formatted != null) {
                                                applyEdit(TextFieldValue(formatted), forcePushUndo = true)
                                                app.conversations.notify("已整理 XML/HTML 缩进")
                                            } else {
                                                error = "未能识别合法 XML/HTML 根节点"
                                            }
                                        })
                                    }
                                    if (visualKind != null) {
                                        GaliaisMenuRow(
                                            title = if (visualKind == ArtifactKind.LATEX) "离线 LaTeX 预览" else "实时可视化预览",
                                            icon = GaliaisIcons.Sparkles,
                                            tintOverride = G.artifact,
                                            onClick = {
                                                showEditorMenu = false
                                                previewArtifact = ChatArtifact(
                                                    id = "edit:${fileRef.path}",
                                                    identifier = fileRef.name.substringBeforeLast('.').ifBlank { "file" },
                                                    title = fileRef.name,
                                                    kind = visualKind,
                                                    language = fileRef.name.substringAfterLast('.', visualKind.extension),
                                                    content = field.text,
                                                )
                                            },
                                        )
                                    }
                                    if (onSendToAgent != null) {
                                        GaliaisMenuRow("引用选区发给 AI", icon = GaliaisIcons.AtSign, tintOverride = G.codex, onClick = {
                                            showEditorMenu = false
                                            val t = field.text
                                            val s = field.selection.min.coerceIn(0, t.length)
                                            val e = field.selection.max.coerceIn(s, t.length)
                                            val startLine = t.substring(0, s).count { it == '\n' } + 1
                                            val endLine = t.substring(0, e).count { it == '\n' } + 1
                                            val refText = if (e > s) "${fileRef.name}:L$startLine-L$endLine" else fileRef.name
                                            onDismiss()
                                            onSendToAgent(fileRef.parentPath, refText)
                                        })
                                    }
                                } else {
                                    GaliaisMenuRow("跳转至指定行", icon = GaliaisIcons.Search, onClick = { showEditorMenu = false; showGoToLine = true })
                                    GaliaisMenuRow("跳至日志末尾", icon = GaliaisIcons.ArrowDown, onClick = {
                                        showEditorMenu = false
                                        val lastIdx = ((largePage?.totalPages ?: 1) - 1).coerceAtLeast(0)
                                        openLargePage(lastIdx)
                                    })
                                    GaliaisMenuRow("切换为完整编辑（谨慎）", icon = GaliaisIcons.AlertTriangle, tintOverride = G.warning, onClick = {
                                        showEditorMenu = false
                                        requestDiscardingEdits { loadDocument(encoding) }
                                    })
                                }
                                if (onSaveExternal != null) {
                                    MenuDivider()
                                    GaliaisMenuRow("导出 / 另存到外部存储", icon = GaliaisIcons.Download, onClick = { showEditorMenu = false; onSaveExternal(fileRef) })
                                }
                            }
                        }
                    }
                }
                HeaderProgressSlot(loading || saving)

                // 查找与替换浮层（宽输入框 + 独立匹配控制条，窄屏清晰输入）
                if (showFindBar && !largeFileMode) {
                    Surface(
                        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                        shape = D.shape(10.dp),
                        color = G.surface,
                        border = BorderStroke(0.75.dp, G.border),
                    ) {
                        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                GaliaisTextField(
                                    value = findQuery,
                                    onValueChange = { findQuery = it },
                                    placeholder = { Text("查找内容…", fontSize = 12.sp) },
                                    singleLine = true,
                                    isError = searchResult.regexError != null,
                                    shape = D.fieldShape,
                                    colors = galiaisTextFieldColors(),
                                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(
                                    enabled = matches.isNotEmpty(),
                                    onClick = {
                                        activeMatchIdx = if (activeIdx <= 0) matches.lastIndex else activeIdx - 1
                                        val r = matches[activeMatchIdx]
                                        val targetLine = field.text.substring(0, r.first).count { it == '\n' } + 1
                                        field = field.copy(selection = TextRange(r.first, r.last + 1))
                                        scope.launch { vScroll.animateScrollTo(((targetLine - 3).coerceAtLeast(0) * editorLineHeightPx).toInt()) }
                                    },
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(GaliaisIcons.ArrowUp, contentDescription = "上一个匹配", tint = if (matches.isNotEmpty()) G.ink else G.inkSubtle, modifier = Modifier.size(16.dp))
                                }
                                IconButton(
                                    enabled = matches.isNotEmpty(),
                                    onClick = {
                                        activeMatchIdx = if (activeIdx >= matches.lastIndex) 0 else activeIdx + 1
                                        val r = matches[activeMatchIdx]
                                        val targetLine = field.text.substring(0, r.first).count { it == '\n' } + 1
                                        field = field.copy(selection = TextRange(r.first, r.last + 1))
                                        scope.launch { vScroll.animateScrollTo(((targetLine - 3).coerceAtLeast(0) * editorLineHeightPx).toInt()) }
                                    },
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(GaliaisIcons.ArrowDown, contentDescription = "下一个匹配", tint = if (matches.isNotEmpty()) G.ink else G.inkSubtle, modifier = Modifier.size(16.dp))
                                }
                                IconButton(onClick = { showFindBar = false }, modifier = Modifier.size(38.dp)) {
                                    Icon(GaliaisIcons.Close, contentDescription = "关闭查找", tint = G.inkMuted, modifier = Modifier.size(16.dp))
                                }
                            }
                            searchResult.regexError?.let { message ->
                                Surface(Modifier.fillMaxWidth(), shape = D.shape(6.dp), color = G.dangerTint) {
                                    Text(message, style = MaterialTheme.typography.bodySmall, color = G.danger, modifier = Modifier.padding(8.dp))
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                GaliaisTextField(
                                    value = replaceQuery,
                                    onValueChange = { replaceQuery = it },
                                    placeholder = { Text("替换为…", fontSize = 12.sp) },
                                    singleLine = true,
                                    shape = D.fieldShape,
                                    colors = galiaisTextFieldColors(),
                                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                                    modifier = Modifier.weight(1f),
                                )
                                TagPill("替换", fg = G.accent, bg = G.accentContainer, onClick = if (matches.isNotEmpty()) ({
                                    val r = matches[activeIdx]
                                    val next = field.text.substring(0, r.first) + replaceQuery + field.text.substring(r.last + 1)
                                    applyEdit(TextFieldValue(next, TextRange(r.first + replaceQuery.length)), forcePushUndo = true)
                                }) else null)
                                TagPill(if (replacingAll) "替换中…" else "全部", fg = G.onAccent, bg = G.accent, onClick = if (matches.isNotEmpty() && !replacingAll && !searchResult.truncated && searchResult.regexError == null) ({
                                    val source = field.text
                                    val query = findQuery
                                    val replacement = replaceQuery
                                    val regex = findRegex
                                    val caseSensitive = findCase
                                    replacingAll = true
                                    scope.launch {
                                        try {
                                            val next = withContext(Dispatchers.Default) {
                                                val context = kotlinx.coroutines.currentCoroutineContext()
                                                replaceEditorMatches(source, query, replacement, regex, caseSensitive, checkCancelled = { context.ensureActive() })
                                            }
                                            if (field.text == source) {
                                                applyEdit(TextFieldValue(next, TextRange(0)), forcePushUndo = true)
                                                app.conversations.notify("已替换全部匹配")
                                            } else app.conversations.notify("内容已变化，请重新执行替换")
                                        } catch (c: CancellationException) {
                                            throw c
                                        } catch (error: Exception) {
                                            app.conversations.notify(error.message ?: "替换失败")
                                        } finally {
                                            replacingAll = false
                                        }
                                    }
                                }) else null)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                SelectableChip(".* 正则", selected = findRegex, role = androidx.compose.ui.semantics.Role.Checkbox, onClick = { findRegex = !findRegex })
                                SelectableChip("Aa 区分大小写", selected = findCase, role = androidx.compose.ui.semantics.Role.Checkbox, onClick = { findCase = !findCase })
                                Spacer(Modifier.weight(1f))
                                Text(
                                    if (matches.isEmpty()) "0/0 处匹配" else "${activeIdx + 1}/${matches.size}${if (searchResult.truncated) "+" else ""} 处匹配",
                                    fontFamily = Mono,
                                    fontSize = 11.sp,
                                    color = G.inkMuted,
                                )
                            }
                            if (searchResult.truncated) {
                                Text("仅显示前 5,000 处匹配；请缩小查找范围后全部替换。", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                            }
                        }
                    }
                }

                error?.let {
                    Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), shape = D.shape(8.dp), color = G.dangerTint) {
                        Text(it, color = G.danger, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(8.dp))
                    }
                }

                // 自动草稿防崩溃恢复条
                if (isDirty && !largeFileMode) {
                    lastDraftSaved?.let { Text("最近草稿保存于 ${formatDraftAge(it)}", style = MaterialTheme.typography.bodySmall) }
                    draftFailure?.let { message ->
                        Text(message, color = G.danger)
                        CompactActionButton(text = "另存为副本", ghost = true, onClick = { performSaveAsCopy() })
                    }
                }
                pendingRecoveryDraft?.let { draft ->
                    Surface(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                        shape = D.shape(10.dp),
                        color = G.accentContainer.copy(alpha = 0.85f),
                        border = BorderStroke(0.75.dp, G.accent.copy(alpha = 0.4f)),
                    ) {
                        Row(
                            Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                "检测到未保存草稿（${formatDraftAge(draft.updatedAtMs)}）",
                                style = MaterialTheme.typography.labelSmall,
                                color = G.ink,
                                modifier = Modifier.weight(1f),
                            )
                            CompactActionButton(text = "恢复", primary = true, onClick = {
                                val openedRevision = diskRevision
                                diskRevision = draft.baseRevision
                                encoding = TextEncoding.entries.firstOrNull { it.id == draft.encodingId } ?: encoding
                                lineEnding = LineEnding.entries.firstOrNull { it.name == draft.lineEndingName } ?: lineEnding
                                applyEdit(TextFieldValue(draft.draftText), forcePushUndo = true)
                                if (draft.conflictsWith(openedRevision)) {
                                    conflictRevision = openedRevision
                                    conflictDiskText = savedText
                                }
                                loading = true
                                scope.launch {
                                    try {
                                        val latest = fm.readTextDocument(fileRef)
                                        if (draft.conflictsWith(latest.second)) {
                                            conflictRevision = if (latest.first.truncated) "" else latest.second
                                            conflictDiskText = latest.first.text
                                        }
                                    } catch (c: CancellationException) {
                                        throw c
                                    } catch (e: Exception) {
                                        error = "核对草稿基线失败：${e.message}"
                                    } finally {
                                        loading = false
                                    }
                                }
                                pendingRecoveryDraft = null
                                app.conversations.notify("已恢复未保存草稿")
                            })
                            CompactActionButton(text = "忽略", onClick = {
                                pendingRecoveryDraft = null
                                scope.launch(Dispatchers.IO) { EditorDraftStore.clearDraft(app, fileRef) }
                            })
                        }
                    }
                }

                // 主体编辑区（普通编辑态带行号、Gutter Diff 色条与窗口化高亮 / 超大文件对齐分页、流式搜索与局部窗口编辑）
                val initialLoading = loading && savedText.isEmpty() && largePage == null && error == null
                if (initialLoading) {
                    Surface(
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                        shape = D.codeShape,
                        color = G.codeBg,
                        border = BorderStroke(0.75.dp, G.codeBorder),
                    ) {
                        Box(Modifier.fillMaxSize())
                    }
                } else if (largeFileMode) {
                    val page = largePage
                    Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = if (editingLargePage) G.accentContainer else G.warningTint) {
                            Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                val lineRange = if (page != null) "L${page.startLineNumber}–${page.startLineNumber + (page.lineCount - 1).coerceAtLeast(0)}" else ""
                                Text(
                                    (if (editingLargePage) "局部编辑中 · " else "超大文件 · ") +
                                        "${formatFileSize(totalFileBytes)} · 第 ${(page?.pageIndex ?: 0) + 1}/${page?.totalPages ?: 1} 页" +
                                        (if (lineRange.isNotEmpty()) " ($lineRange)" else ""),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = G.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (editingLargePage) {
                                    CompactActionButton(text = "退出编辑", onClick = {
                                        if (!saving) requestDiscardingEdits { editingLargePage = false }
                                    })
                                } else {
                                    TagPill("上一页", fg = G.ink, bg = G.surface, onClick = if (largePageIdx > 0 && largeStagedFile != null) ({
                                        openLargePage(largePageIdx - 1)
                                    }) else null)
                                    TagPill("下一页", fg = G.ink, bg = G.surface, onClick = if (largePage != null && largePageIdx < largePage!!.totalPages - 1 && largeStagedFile != null) ({
                                        openLargePage(largePageIdx + 1)
                                    }) else null)
                                }
                            }
                        }

                        // 超大文件流式搜索浮层
                        if (showLargeSearch) {
                            Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.surface, border = BorderStroke(0.75.dp, G.border)) {
                                Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        GaliaisTextField(
                                            value = largeSearchQuery,
                                            onValueChange = { largeSearchQuery = it },
                                            placeholder = { Text("搜索整份文件…", fontSize = 12.sp) },
                                            singleLine = true,
                                            isError = largeSearchError != null,
                                            shape = D.fieldShape,
                                            colors = galiaisTextFieldColors(),
                                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                                            modifier = Modifier.weight(1f),
                                        )
                                        IconButton(onClick = { showLargeSearch = false }, modifier = Modifier.size(38.dp)) {
                                            Icon(GaliaisIcons.Close, contentDescription = "关闭搜索", tint = G.inkMuted, modifier = Modifier.size(16.dp))
                                        }
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        SelectableChip(".* 正则", selected = largeSearchRegex, role = androidx.compose.ui.semantics.Role.Checkbox, onClick = { largeSearchRegex = !largeSearchRegex })
                                        SelectableChip("Aa", selected = largeSearchCase, role = androidx.compose.ui.semantics.Role.Checkbox, onClick = { largeSearchCase = !largeSearchCase })
                                        Spacer(Modifier.weight(1f))
                                        Text(
                                            if (largeSearchBusy) "流式扫描中…" else if (largeSearchError != null) "搜索失败" else "命中 ${largeSearchHits.size} 处",
                                            fontFamily = Mono,
                                            fontSize = 11.sp,
                                            color = G.inkMuted,
                                        )
                                    }
                                    largeSearchError?.let { message ->
                                        Surface(Modifier.fillMaxWidth(), shape = D.shape(6.dp), color = G.dangerTint) {
                                            Text(message, style = MaterialTheme.typography.bodySmall, color = G.danger, modifier = Modifier.padding(8.dp))
                                        }
                                    }
                                    if (largeSearchHits.isNotEmpty()) {
                                        Column(Modifier.fillMaxWidth().heightIn(max = 150.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                            largeSearchHits.take(40).forEach { hit ->
                                                Surface(
                                                    onClick = { openLargePage(hit.pageIndex); showLargeSearch = false },
                                                    shape = D.shape(6.dp),
                                                    color = G.surfaceSubtle,
                                                    modifier = Modifier.fillMaxWidth(),
                                                ) {
                                                    Row(Modifier.padding(horizontal = 8.dp, vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                                        Text("L${hit.lineNumber}", fontFamily = Mono, fontSize = 11.sp, color = G.accent, fontWeight = FontWeight.SemiBold)
                                                        Text(hit.previewLine, fontFamily = Mono, fontSize = 11.sp, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        val pageText = if (editingLargePage) largePageField.text else page?.content.orEmpty()
                        val startLineNo = page?.startLineNumber ?: 1
                        val pageLineCount = remember(pageText) { (pageText.count { it == '\n' } + 1).coerceAtLeast(1) }
                        val largeGutterText = remember(startLineNo, pageLineCount) {
                            (startLineNo until (startLineNo + pageLineCount)).joinToString("\n")
                        }
                        Surface(
                            Modifier.weight(1f).fillMaxWidth(),
                            shape = D.codeShape,
                            color = G.codeBg,
                            border = BorderStroke(0.75.dp, if (largePageDirty) G.accent.copy(alpha = 0.6f) else G.codeBorder),
                        ) {
                            Row(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                                Text(
                                    largeGutterText,
                                    fontFamily = Mono,
                                    fontSize = D.codeSize(12f * fontScale),
                                    lineHeight = D.codeSize(18f * fontScale),
                                    color = G.codeMuted.copy(alpha = 0.65f),
                                    textAlign = TextAlign.End,
                                    modifier = Modifier
                                        .background(G.codeHeader.copy(alpha = 0.5f))
                                        .padding(start = 8.dp, end = 8.dp, top = 12.dp, bottom = 48.dp)
                                        .widthIn(min = 34.dp),
                                )
                                if (editingLargePage) {
                                    val palette = D.code
                                    val pageMatchBg = G.warning.copy(alpha = 0.25f)
                                    val pageActiveBg = G.accent.copy(alpha = 0.4f)
                                    val pageTransform = remember(lang, palette, pageMatchBg, pageActiveBg) {
                                        CodeEditorVisualTransformation(lang, palette, emptyList(), 0, pageMatchBg, pageActiveBg)
                                    }
                                    BasicTextField(
                                        value = largePageField,
                                        readOnly = saving,
                                        onValueChange = { largePageField = applySmartEnterIndent(largePageField, it, prefs.editorTabSize) },
                                        visualTransformation = pageTransform,
                                        textStyle = TextStyle(fontFamily = Mono, fontSize = D.codeSize(12f * fontScale), lineHeight = D.codeSize(18f * fontScale), color = G.codeInk),
                                        cursorBrush = SolidColor(G.accent),
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight()
                                            .horizontalScroll(rememberScrollState())
                                            .padding(start = 10.dp, end = 12.dp, top = 12.dp, bottom = 48.dp),
                                    )
                                } else {
                                    Box(Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(start = 10.dp, end = 12.dp, top = 12.dp, bottom = 48.dp)) {
                                        Text(
                                            pageText,
                                            fontFamily = Mono,
                                            fontSize = D.codeSize(12f * fontScale),
                                            lineHeight = D.codeSize(18f * fontScale),
                                            color = G.codeInk,
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    val palette = D.code
                    val matchBg = G.warning.copy(alpha = 0.28f)
                    val activeMatchBg = G.accent.copy(alpha = 0.45f)
                    // 依据垂直滚动位置估算可视区字符窗口（每 40 行量化步进，经 derivedStateOf 隔离避免滚动逐像素全屏重组）
                    val scrollBucketLine by remember(editorLineHeightPx) {
                        derivedStateOf { ((vScroll.value / editorLineHeightPx.coerceAtLeast(1f)).toInt() / 40) * 40 }
                    }
                    val visibleCharWindow = remember(field.text.length, scrollBucketLine) {
                        if (field.text.length <= 40_000) 0 to field.text.length
                        else {
                            val totalLines = (field.text.count { it == '\n' } + 1).coerceAtLeast(1)
                            val avgChars = (field.text.length / totalLines).coerceIn(24, 160)
                            val startLine = (scrollBucketLine - 80).coerceAtLeast(0)
                            val startChar = (startLine * avgChars).coerceIn(0, field.text.length)
                            val endChar = (startChar + 34_000).coerceAtMost(field.text.length)
                            startChar to endChar
                        }
                    }
                    val visualTransformation = remember(lang, palette, matches, activeIdx, matchBg, activeMatchBg, visibleCharWindow) {
                        CodeEditorVisualTransformation(
                            lang = lang,
                            palette = palette,
                            matches = matches,
                            activeMatchIdx = activeIdx,
                            matchBg = matchBg,
                            activeMatchBg = activeMatchBg,
                            visibleStartChar = visibleCharWindow.first,
                            visibleEndChar = visibleCharWindow.second,
                        )
                    }
                    val lineCount = remember(field.text) { field.text.count { it == '\n' } + 1 }
                    val gutterText = remember(lineCount) { (1..lineCount).joinToString("\n") }
                    val addBarColor = G.success
                    val modBarColor = G.accent
                    val delBarColor = G.danger

                    Surface(
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                        shape = D.codeShape,
                        color = G.codeBg,
                        border = BorderStroke(0.75.dp, if (isDirty) G.accent.copy(alpha = 0.55f) else G.codeBorder),
                    ) {
                        Row(Modifier.fillMaxSize().verticalScroll(vScroll)) {
                            // 仅在不自动换行时显示固定行号栏 + 实时 Gutter 修改色条（绿=增、蓝=改、红=删）
                            if (D.codeLineNumbers && !prefs.fileEditorWordWrap) {
                                Text(
                                    gutterText,
                                    fontFamily = Mono,
                                    fontSize = editorFontSize,
                                    lineHeight = editorLineHeight,
                                    color = G.codeMuted.copy(alpha = 0.65f),
                                    textAlign = TextAlign.End,
                                    modifier = Modifier
                                        .background(G.codeHeader.copy(alpha = 0.5f))
                                        .drawBehind {
                                            if (gutterMarkers.isNotEmpty()) {
                                                val topPadPx = 12.dp.toPx()
                                                val barW = 2.5.dp.toPx()
                                                val x = size.width - barW
                                                for ((ln, kind) in gutterMarkers) {
                                                    val y = topPadPx + (ln - 1) * editorLineHeightPx
                                                    when (kind) {
                                                        '+' -> drawRect(addBarColor, Offset(x, y + 1f), Size(barW, (editorLineHeightPx - 2f).coerceAtLeast(2f)))
                                                        '~' -> drawRect(modBarColor, Offset(x, y + 1f), Size(barW, (editorLineHeightPx - 2f).coerceAtLeast(2f)))
                                                        '-' -> drawRect(delBarColor, Offset(x - 1.5.dp.toPx(), y + editorLineHeightPx - 3.dp.toPx()), Size(barW + 1.5.dp.toPx(), 3.dp.toPx()))
                                                    }
                                                }
                                            }
                                        }
                                        .padding(start = 8.dp, end = 9.dp, top = 12.dp, bottom = 48.dp)
                                        .widthIn(min = 30.dp),
                                )
                            }
                            BasicTextField(
                                value = field,
                                onValueChange = { applyEdit(it, enableSmartIndent = true) },
                                visualTransformation = visualTransformation,
                                textStyle = TextStyle(fontFamily = Mono, fontSize = editorFontSize, lineHeight = editorLineHeight, color = G.codeInk),
                                cursorBrush = SolidColor(G.accent),
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .let { m -> if (prefs.fileEditorWordWrap) m else m.horizontalScroll(hScroll) }
                                    .padding(start = 10.dp, end = 12.dp, top = 12.dp, bottom = 48.dp),
                            )
                        }
                    }

                    // 键盘上方编码辅助符号条
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(G.surface)
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CompactActionButton(text = "Tab", tonal = true, onClick = { indentSelectedLines(outdent = false) })
                        CompactActionButton(text = "反缩进", onClick = { indentSelectedLines(outdent = true) })
                        CompactActionButton(text = "注释", onClick = { toggleLineComment() })
                        ACCESSORY_SYMBOLS.forEach { sym ->
                            Surface(
                                onClick = { insertAtCursor(sym) },
                                shape = D.shape(7.dp),
                                color = G.surfaceSubtle,
                                border = BorderStroke(0.5.dp, G.border),
                            ) {
                                Text(sym, fontFamily = Mono, fontSize = 13.sp, color = G.ink, modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp))
                            }
                        }
                    }
                }

                // 底部状态栏（行:列 · 编码 · 换行符 · 语言）
                HeaderDivider()
                val cursorInfo = remember(field.text, field.selection) {
                    val pos = field.selection.start.coerceIn(0, field.text.length)
                    val prefix = field.text.substring(0, pos)
                    val line = prefix.count { it == '\n' } + 1
                    val col = pos - prefix.lastIndexOf('\n')
                    val total = field.text.count { it == '\n' } + 1
                    "L$line:C$col · $total 行"
                }
                Row(
                    modifier = Modifier.fillMaxWidth().background(G.surfaceSubtle).padding(horizontal = 12.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        if (largeFileMode) {
                            val totalLines = largeLineIndex?.totalLines
                            if (totalLines != null) "${formatFileSize(totalFileBytes)} · 共 $totalLines 行" else formatFileSize(totalFileBytes)
                        } else cursorInfo,
                        fontFamily = Mono,
                        fontSize = 11.sp,
                        color = G.inkMuted,
                    )
                    Spacer(Modifier.weight(1f))
                    if (mixedLineEndings && !largeFileMode) {
                        TagPill("混合换行", fg = G.warning, bg = G.warningTint, onClick = {
                            mixedLineEndings = false
                            app.conversations.notify("保存时将自动统一换行符为 ${lineEnding.label}")
                        })
                    }
                    Text(
                        encoding.label,
                        fontFamily = Mono,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = G.accent,
                        modifier = Modifier
                            .clip(D.shape(6.dp))
                            .background(G.surface)
                            .clickable { showEncodingSheet = true }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                    Text(
                        lineEnding.label,
                        fontFamily = Mono,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = G.accent,
                        modifier = Modifier
                            .clip(D.shape(6.dp))
                            .background(G.surface)
                            .clickable {
                                lineEnding = if (lineEnding == LineEnding.LF) LineEnding.CRLF else LineEnding.LF
                                app.conversations.notify("换行符已切换为 ${lineEnding.label}（保存后生效）")
                            }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                    Text((lang ?: "text").uppercase(), fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted)
                }
            }
        }
    }

    if (confirmDiscard) {
        GaliaisAlertDialog(
            onDismissRequest = { confirmDiscard = false; pendingDiscardAction = null },
            title = "放弃未保存的修改？",
            text = { Text("${fileRef.name} 有未保存的更改。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted) },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CompactActionButton(text = "不保存退出", danger = true, onClick = {
                        val action = pendingDiscardAction ?: onDismiss
                        pendingDiscardAction = null
                        confirmDiscard = false
                        scope.launch(Dispatchers.IO) { EditorDraftStore.clearDraft(app, fileRef) }
                        action()
                    })
                    CompactActionButton(text = "立即保存", primary = true, onClick = {
                        confirmDiscard = false
                        pendingDiscardAction = null
                        if (largeFileMode && editingLargePage) performSaveLargePage() else performSave(force = false)
                    })
                }
            },
            dismissButton = { CompactActionButton(text = "继续编辑", ghost = true, onClick = { confirmDiscard = false; pendingDiscardAction = null }) },
        )
    }

    // 3-Way 冲突行级 Diff 对话框（含「另存为副本」安全兜底）
    conflictDiskText?.let { disk ->
        val diffLines by rememberBackgroundValue<List<Pair<Char, String>>?>(null, disk, field.text) { computeLineDiffLines(disk, field.text) }
        GaliaisAlertDialog(
            onDismissRequest = { conflictDiskText = null },
            title = "检测到外部修改冲突",
            scrollable = false,
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("编辑期间磁盘文件已变化（红色 - 为磁盘最新，绿色 + 为你的修改）：", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    Surface(Modifier.fillMaxWidth().heightIn(max = 260.dp), shape = D.codeShape, color = G.codeBg, border = BorderStroke(0.75.dp, G.codeBorder)) {
                        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 260.dp), contentPadding = PaddingValues(8.dp)) {
                            if (diffLines == null) item(key = "loading", contentType = "loading") { Text("正在计算差异…", color = G.codeMuted) }
                            val resolved = diffLines.orEmpty()
                            items(resolved.size, key = { it }, contentType = { "diff-line" }) { idx ->
                                val (prefix, content) = resolved[idx]
                                val col = when (prefix) { '+' -> G.diffAddedInk; '-' -> G.diffRemovedInk; else -> G.codeMuted }
                                val bg = when (prefix) { '+' -> G.diffAddedBg; '-' -> G.diffRemovedBg; else -> androidx.compose.ui.graphics.Color.Transparent }
                                CodeContent(AnnotatedString("$prefix $content", SpanStyle(color = col)), modifier = Modifier.background(bg), baseSize = 11f, contentPadding = 4.dp)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                androidx.compose.foundation.layout.FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CompactActionButton(text = "另存为副本", ghost = true, onClick = { performSaveAsCopy() })
                    CompactActionButton(text = "加载最新", ghost = true, onClick = {
                        if (loading || saving) return@CompactActionButton
                        conflictDiskText = null
                        loadDocument(discardDraft = true)
                    })
                    if (conflictRevision.isNotEmpty()) {
                        CompactActionButton(text = "强制覆盖", danger = true, enabled = !loading && !saving, onClick = {
                            conflictDiskText = null
                            performSave(force = true)
                        })
                    }
                }
            },
            dismissButton = { CompactActionButton(text = "取消", ghost = true, onClick = { conflictDiskText = null }) },
        )
    }

    if (showOutline) {
        val symbolResult by rememberBackgroundValue<List<CodeSymbolItem>?>(null, field.text, lang) {
            val context = kotlinx.coroutines.currentCoroutineContext()
            extractCodeSymbols(field.text, lang, checkCancelled = { context.ensureActive() })
        }
        val symbols = symbolResult.orEmpty()
        GaliaisSheet(onDismissRequest = { showOutline = false }) {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 18.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("符号与标题大纲 (${symbols.size})", style = MaterialTheme.typography.titleMedium, color = G.ink)
                if (symbolResult == null) {
                    Text("正在提取大纲…", color = G.inkMuted)
                } else if (symbols.isEmpty()) {
                    Text("当前文件未提取到类、函数或标题符号。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                } else {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(symbols.size, key = { idx -> "${symbols[idx].line}:${symbols[idx].label}:$idx" }, contentType = { "symbol" }) { idx ->
                            val sym = symbols[idx]
                            Surface(
                                onClick = { showOutline = false; jumpToLine(sym.line) },
                                shape = D.shape(8.dp),
                                color = G.surfaceSubtle,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TagPill(sym.kind.uppercase(), fg = G.accent, bg = G.accentContainer)
                                    Text(sym.label, fontFamily = Mono, fontSize = 12.sp, color = G.ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("L${sym.line}", fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showGoToLine) {
        var lineInput by remember { mutableStateOf("") }
        GaliaisAlertDialog(
            onDismissRequest = { showGoToLine = false },
            title = "跳转至指定行",
            text = {
                val maxLine = if (largeFileMode) (largeLineIndex?.totalLines ?: 1) else (field.text.count { it == '\n' } + 1)
                GaliaisTextField(
                    value = lineInput,
                    onValueChange = { lineInput = it.filter(Char::isDigit) },
                    label = { Text("行号 (1..$maxLine)") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                CompactActionButton(text = "跳转", primary = true, enabled = lineInput.isNotBlank(), onClick = {
                    lineInput.toIntOrNull()?.let { jumpToLine(it) }
                    showGoToLine = false
                })
            },
            dismissButton = { CompactActionButton(text = "取消", ghost = true, onClick = { showGoToLine = false }) },
        )
    }

    encodingError?.let { message ->
        GaliaisAlertDialog(
            onDismissRequest = { encodingError = null },
            title = "无法按当前编码保存",
            text = { Text(if (largeFileMode) "$message。局部保存需沿用原文件编码。" else message) },
            confirmButton = {
                if (!largeFileMode) CompactActionButton(text = "选择保存编码", primary = true, onClick = {
                    encodingError = null
                    showEncodingSheet = true
                })
            },
            dismissButton = { CompactActionButton(text = "取消", ghost = true, onClick = { encodingError = null }) },
        )
    }
    if (showEncodingSheet) {
        GaliaisSheet(onDismissRequest = { showEncodingSheet = false }) {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 18.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("选择字符编码", style = MaterialTheme.typography.titleMedium, color = G.ink)
                Text("可切换编码重新解码查看，或直接按新编码保存。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                TextEncoding.entries.forEach { enc ->
                    Surface(
                        onClick = {
                            showEncodingSheet = false
                            if (!saving && isDirty && !largeFileMode) encoding = enc
                            else if (!saving) requestDiscardingEdits { encoding = enc; loadDocument(encodingOverride = enc) }
                        },
                        shape = D.shape(10.dp),
                        color = if (enc == encoding) G.accentContainer else G.surfaceSubtle,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(enc.label, style = MaterialTheme.typography.bodyMedium, color = if (enc == encoding) G.accent else G.ink, modifier = Modifier.weight(1f))
                            if (enc == encoding) Text("当前", style = MaterialTheme.typography.labelSmall, color = G.accent)
                        }
                    }
                }
            }
        }
    }

    previewArtifact?.let { art ->
        ArtifactStudioSheet(
            app = app,
            artifacts = listOf(art),
            initialArtifactId = art.id,
            cwd = fileRef.parentPath,
            savePath = if (fileRef.scope.id.startsWith("linux")) fileRef.path else null,
            onDismiss = { previewArtifact = null },
        )
    }
}
