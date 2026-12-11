package com.galiais.agent.ui

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.ui.files.flattenJsonTree
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

@Immutable
data class TestBuildReport(
    val framework: String,
    val passed: Int,
    val failed: Int,
    val skipped: Int,
    val durationLabel: String = "",
    val failedCases: List<String> = emptyList(),
)

private val PYTEST_PASS_RE = Regex("""(\d+)\s+passed""")
private val PYTEST_FAIL_RE = Regex("""(\d+)\s+failed""")
private val PYTEST_SKIP_RE = Regex("""(\d+)\s+skipped""")
private val NODE_PASS_RE = Regex("""(?m)^[#ℹ]\s*pass\s+(\d+)""")
private val NODE_FAIL_RE = Regex("""(?m)^[#ℹ]\s*fail\s+(\d+)""")
private val NODE_SKIP_RE = Regex("""(?m)^[#ℹ]\s*(?:skipped|cancelled)\s+(\d+)""")
private val JEST_TESTS_RE = Regex("""Tests:\s*(?:(\d+)\s+failed,\s*)?(?:(\d+)\s+skipped,\s*)?(?:(\d+)\s+passed)""")
private val CARGO_RE = Regex("""test result:\s*(?:ok|FAILED)\.\s*(\d+)\s+passed;\s*(\d+)\s+failed;\s*(\d+)\s+ignored""")
private val GRADLE_TEST_RE = Regex("""(\d+)\s+tests?\s+completed,\s*(\d+)\s+failed""")
private val GO_PASS_RE = Regex("""(?m)^---\s+PASS:\s+""")
private val GO_FAIL_RE = Regex("""(?m)^---\s+FAIL:\s+([^\s(]+)""")
private val FAILED_CASE_RE = Regex("""(?m)^(?:FAILED|FAIL|✖|×)\s+([^\n]{3,140})""")
private val GRADLE_FAIL_LINE_RE = Regex("""(?m)^([A-Za-z0-9_$.]+ > [^\n]{2,120}) FAILED$""")

/** 从命令输出解析测试报告（支持 Gradle/JUnit、pytest、Node --test、Jest/Vitest、Cargo、Go test）。 */
internal fun parseTestBuildReport(command: String, output: String, exitCode: Int?): TestBuildReport? {
    if (output.length < 12) return null
    val cmdLow = command.lowercase()
    val looksLikeTest = cmdLow.contains("test") || cmdLow.contains("pytest") || cmdLow.contains("vitest") ||
        cmdLow.contains("jest") || cmdLow.contains("gradle") || cmdLow.contains("cargo") ||
        output.contains("test result:") || output.contains("Tests:") || output.contains("# pass ")
    if (!looksLikeTest) return null

    val failedCases = buildList {
        GRADLE_FAIL_LINE_RE.findAll(output).take(12).forEach { add(it.groupValues[1].trim()) }
        if (isEmpty()) {
            FAILED_CASE_RE.findAll(output).take(12).forEach { add(it.groupValues[1].trim()) }
        }
        if (isEmpty()) {
            GO_FAIL_RE.findAll(output).take(12).forEach { add(it.groupValues[1].trim()) }
        }
    }.distinct()

    CARGO_RE.find(output)?.let { m ->
        return TestBuildReport("Cargo Test", m.groupValues[1].toIntOrNull() ?: 0, m.groupValues[2].toIntOrNull() ?: 0, m.groupValues[3].toIntOrNull() ?: 0, failedCases = failedCases)
    }
    JEST_TESTS_RE.find(output)?.let { m ->
        return TestBuildReport("Jest / Vitest", m.groupValues[3].toIntOrNull() ?: 0, m.groupValues[1].toIntOrNull() ?: 0, m.groupValues[2].toIntOrNull() ?: 0, failedCases = failedCases)
    }
    val nPass = NODE_PASS_RE.find(output)?.groupValues?.get(1)?.toIntOrNull()
    val nFail = NODE_FAIL_RE.find(output)?.groupValues?.get(1)?.toIntOrNull()
    if (nPass != null || nFail != null) {
        val nSkip = NODE_SKIP_RE.find(output)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return TestBuildReport("Node Test", nPass ?: 0, nFail ?: 0, nSkip, failedCases = failedCases)
    }
    GRADLE_TEST_RE.find(output)?.let { m ->
        val total = m.groupValues[1].toIntOrNull() ?: 0
        val failed = m.groupValues[2].toIntOrNull() ?: 0
        return TestBuildReport("Gradle / JUnit", (total - failed).coerceAtLeast(0), failed, 0, failedCases = failedCases)
    }
    val pPass = PYTEST_PASS_RE.find(output)?.groupValues?.get(1)?.toIntOrNull()
    val pFail = PYTEST_FAIL_RE.find(output)?.groupValues?.get(1)?.toIntOrNull()
    if (pPass != null || pFail != null) {
        val pSkip = PYTEST_SKIP_RE.find(output)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return TestBuildReport("pytest", pPass ?: 0, pFail ?: 0, pSkip, failedCases = failedCases)
    }
    val goPass = GO_PASS_RE.findAll(output).count()
    val goFail = GO_FAIL_RE.findAll(output).count()
    if (goPass > 0 || goFail > 0) {
        return TestBuildReport("Go Test", goPass, goFail, 0, failedCases = failedCases)
    }
    if ((output.contains("BUILD SUCCESSFUL") || output.contains("BUILD FAILED")) && cmdLow.contains("gradle")) {
        val ok = output.contains("BUILD SUCCESSFUL") && (exitCode == null || exitCode == 0)
        return TestBuildReport("Gradle Build", if (ok) 1 else 0, if (ok) 0 else 1, 0, failedCases = failedCases)
    }
    return null
}

@Immutable
data class GrepHit(val path: String, val line: Int?, val text: String)

private val GREP_LINE_RE = Regex("""^([A-Za-z0-9_./\\-]+\.[A-Za-z0-9_]+):(\d+)(?::\d+)?:(.*)$""")

internal fun parseGrepHits(toolName: String, result: String): List<GrepHit> {
    val nameLow = toolName.lowercase()
    val likelyGrep = nameLow.contains("grep") || nameLow.contains("search") || nameLow.contains("find_in") || nameLow.contains("rg")
    if (!likelyGrep || result.isBlank()) return emptyList()
    val hits = mutableListOf<GrepHit>()
    for (line in result.lineSequence().take(120)) {
        val m = GREP_LINE_RE.matchEntire(line.trim()) ?: continue
        hits += GrepHit(m.groupValues[1], m.groupValues[2].toIntOrNull(), m.groupValues[3].trim())
        if (hits.size >= 40) break
    }
    return if (hits.size >= 2) hits else emptyList()
}

@Immutable
data class WebCitation(val title: String, val url: String, val domain: String, val snippet: String = "")

private val URL_RE = Regex("""https?://[^\s)\]"'<>]+""")

internal fun parseWebCitations(toolName: String, result: String): List<WebCitation> {
    val nameLow = toolName.lowercase()
    val likelyWeb = nameLow.contains("web") || nameLow.contains("search") || nameLow.contains("fetch") || nameLow.contains("url") || nameLow.contains("browse")
    if (!likelyWeb || result.isBlank()) return emptyList()
    val out = mutableListOf<WebCitation>()
    val seen = HashSet<String>()
    // Try JSON array/object first
    runCatching {
        val trimmed = result.trim()
        val arr = when {
            trimmed.startsWith("[") -> JSONArray(trimmed)
            trimmed.startsWith("{") -> {
                val o = JSONObject(trimmed)
                o.optJSONArray("results") ?: o.optJSONArray("items") ?: o.optJSONArray("citations")
            }
            else -> null
        }
        if (arr != null) {
            for (i in 0 until minOf(arr.length(), 16)) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optString("url").ifBlank { obj.optString("link") }.trim()
                if (!url.startsWith("http") || !seen.add(url)) continue
                val domain = url.substringAfter("://").substringBefore('/').removePrefix("www.")
                out += WebCitation(
                    title = obj.optString("title").ifBlank { domain },
                    url = url,
                    domain = domain,
                    snippet = obj.optString("snippet").ifBlank { obj.optString("description") },
                )
            }
        }
    }
    if (out.isEmpty()) {
        URL_RE.findAll(result).take(12).forEach { m ->
            val url = m.value.trimEnd('.', ',', ';')
            if (seen.add(url)) {
                val domain = url.substringAfter("://").substringBefore('/').removePrefix("www.")
                out += WebCitation(title = domain, url = url, domain = domain)
            }
        }
    }
    return out
}

@Immutable
data class DirectoryTreeEntry(val path: String, val isDir: Boolean)

internal fun parseDirectoryTree(toolName: String, result: String): List<DirectoryTreeEntry> {
    val nameLow = toolName.lowercase()
    val likelyDir = nameLow.contains("list_dir") || nameLow.contains("find_by_name") || nameLow.contains("glob") || nameLow == "ls" || nameLow == "find_files"
    if (!likelyDir || result.isBlank()) return emptyList()
    val entries = result.lineSequence()
        .map { it.trim().removePrefix("- ").removePrefix("* ") }
        .filter { it.isNotEmpty() && !it.startsWith("{") && !it.startsWith("[") && it.length <= 180 && ' ' !in it }
        .take(50)
        .map { raw -> DirectoryTreeEntry(raw.trimEnd('/'), raw.endsWith("/") || '.' !in raw.substringAfterLast('/')) }
        .toList()
    return if (entries.size >= 3) entries else emptyList()
}


@Composable
internal fun TestBuildReportCard(
    report: TestBuildReport,
    modifier: Modifier = Modifier,
) {
    val promptSender = LocalChatPromptSender.current
    var showFailed by remember(report) { mutableStateOf(report.failed > 0 && report.failedCases.isNotEmpty()) }
    val total = (report.passed + report.failed + report.skipped).coerceAtLeast(1)
    val passFrac = report.passed.toFloat() / total
    val failFrac = report.failed.toFloat() / total
    val skipFrac = report.skipped.toFloat() / total

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = D.shape(10.dp),
        color = G.surface,
        border = BorderStroke(D.borderWidth, if (report.failed > 0) G.danger.copy(alpha = 0.35f) else G.success.copy(alpha = 0.35f)),
    ) {
        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(report.framework, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = G.ink, modifier = Modifier.weight(1f))
                if (report.passed > 0) TagPill("通过 ${report.passed}", fg = G.success, bg = G.successTint)
                if (report.failed > 0) TagPill("失败 ${report.failed}", fg = G.danger, bg = G.dangerTint)
                if (report.skipped > 0) TagPill("跳过 ${report.skipped}", fg = G.warning, bg = G.warningTint)
            }
            Row(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(G.surfaceSubtle)) {
                if (passFrac > 0f) Box(Modifier.weight(passFrac).fillMaxHeight().background(G.success))
                if (failFrac > 0f) Box(Modifier.weight(failFrac).fillMaxHeight().background(G.danger))
                if (skipFrac > 0f) Box(Modifier.weight(skipFrac).fillMaxHeight().background(G.warning))
            }
            if (report.failedCases.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth().clickable { showFailed = !showFailed },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(if (showFailed) GaliaisIcons.ChevronDown else GaliaisIcons.ChevronRight, null, tint = G.danger, modifier = Modifier.size(14.dp))
                    Text("失败用例 (${report.failedCases.size})", style = MaterialTheme.typography.labelSmall, color = G.danger, modifier = Modifier.weight(1f))
                    if (promptSender != null) {
                        CompactActionButton("让 Agent 修复", onClick = {
                            val listText = report.failedCases.joinToString("\n") { "- $it" }
                            promptSender("请定位并修复以下 ${report.framework} 失败用例：\n$listText")
                        })
                    }
                }
                if (showFailed) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        report.failedCases.forEach { tc ->
                            Text("• $tc", fontFamily = Mono, fontSize = 11.sp, color = G.danger, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun GrepHitsVisualCard(
    hits: List<GrepHit>,
    modifier: Modifier = Modifier,
) {
    val fileLink = LocalFileLinkHandler.current
    val grouped = remember(hits) { hits.groupBy { it.path } }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = D.shape(10.dp),
        color = G.surface,
        border = BorderStroke(D.borderWidth, G.border),
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState()).padding(9.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("命中 ${hits.size} 处 · ${grouped.size} 个文件", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = G.inkMuted)
            }
            grouped.entries.take(12).forEach { (path, fileHits) ->
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(D.shape(6.dp))
                            .clickable(enabled = fileLink != null) { fileLink?.invoke(path, fileHits.firstOrNull()?.line?.toString()) }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(GaliaisIcons.FileLines, null, tint = G.accent, modifier = Modifier.size(13.dp))
                        Text(path.substringAfterLast('/'), fontFamily = Mono, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        TagPill("${fileHits.size}", fg = G.inkMuted, bg = G.surfaceSubtle)
                    }
                    fileHits.take(5).forEach { hit ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(D.shape(5.dp))
                                .background(G.surfaceSubtle.copy(alpha = 0.6f))
                                .clickable(enabled = fileLink != null) { fileLink?.invoke(hit.path, hit.line?.toString()) }
                                .padding(horizontal = 7.dp, vertical = 3.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            hit.line?.let { ln ->
                                Text(":$ln", fontFamily = Mono, fontSize = 10.5.sp, color = G.accent)
                            }
                            Text(hit.text, fontFamily = Mono, fontSize = 11.sp, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun WebCitationVisualCard(
    citations: List<WebCitation>,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("参考来源 (${citations.size})", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = G.inkMuted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            citations.take(10).forEach { c ->
                Surface(
                    shape = D.shape(9.dp),
                    color = G.surface,
                    border = BorderStroke(D.borderWidth, G.border),
                    modifier = Modifier.clip(D.shape(9.dp)).clickable {
                        runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(c.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    },
                ) {
                    Row(Modifier.padding(horizontal = 9.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(GaliaisIcons.Globe, null, tint = G.accent, modifier = Modifier.size(13.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(c.title, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(c.domain, fontFamily = Mono, fontSize = 10.sp, color = G.inkMuted, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DirectoryTreeVisualCard(
    entries: List<DirectoryTreeEntry>,
    modifier: Modifier = Modifier,
) {
    val fileLink = LocalFileLinkHandler.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = D.shape(10.dp),
        color = G.surface,
        border = BorderStroke(D.borderWidth, G.border),
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = 200.dp).verticalScroll(rememberScrollState()).padding(8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            entries.take(30).forEach { e ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(D.shape(6.dp))
                        .clickable(enabled = !e.isDir && fileLink != null) { fileLink?.invoke(e.path, null) }
                        .padding(horizontal = 5.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        if (e.isDir) GaliaisIcons.Folder else GaliaisIcons.FileLines,
                        contentDescription = null,
                        tint = if (e.isDir) G.warning else G.inkMuted,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(e.path, fontFamily = Mono, fontSize = 11.5.sp, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
internal fun InlineJsonTreeCard(
    rawJson: String,
    modifier: Modifier = Modifier,
) {
    val parsed = remember(rawJson) {
        val t = rawJson.trim()
        runCatching {
            when {
                t.startsWith("{") -> JSONObject(t)
                t.startsWith("[") -> JSONArray(t)
                else -> null
            }
        }.getOrNull()
    } ?: return
    val collapsed = remember(rawJson) { mutableStateMapOf<String, Boolean>() }
    val rows = remember(parsed, collapsed.toMap()) { flattenJsonTree(parsed, collapsed, query = "", limit = 160) }
    val clipboard = LocalClipboard.current
    val notifier = LocalChatNotifier.current
    val scope = rememberCoroutineScope()

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = D.shape(9.dp),
        color = G.codeBg,
        border = BorderStroke(D.borderWidth, G.codeBorder),
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = 200.dp).verticalScroll(rememberScrollState()).padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            rows.forEach { row ->
                val isCollapsed = collapsed[row.path] == true
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(D.shape(5.dp))
                        .clickable {
                            if (row.expandable) {
                                collapsed[row.path] = !isCollapsed
                            } else {
                                scope.launch {
                                    clipboard.setClipEntry(ClipData.newPlainText(row.keyLabel, row.valuePreview).toClipEntry())
                                    notifier?.invoke("已复制 ${row.keyLabel}")
                                }
                            }
                        }
                        .padding(start = (row.depth * 12).dp, top = 2.dp, bottom = 2.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (row.expandable) {
                        Icon(
                            if (isCollapsed) GaliaisIcons.ChevronRight else GaliaisIcons.ChevronDown,
                            contentDescription = null,
                            tint = G.codeMuted,
                            modifier = Modifier.size(12.dp),
                        )
                    } else {
                        Spacer(Modifier.width(12.dp))
                    }
                    Text(row.keyLabel, fontFamily = Mono, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = G.codeAccent)
                    Text(":", fontFamily = Mono, fontSize = 11.sp, color = G.codeMuted)
                    Text(row.valuePreview, fontFamily = Mono, fontSize = 11.sp, color = G.codeInk, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}
