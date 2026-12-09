package com.galiais.agent.ui

import com.galiais.agent.engine.ArtifactKind
import com.galiais.agent.engine.GitCommit
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.extractArtifactsFromItems
import com.galiais.agent.engine.parseElicitationSchema
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InteractiveVisualComponentsTest {

    @Test
    fun `ArtifactKind and extractor recognize SDUI fenced blocks, antArtifact, and show_widget`() {
        assertEquals(ArtifactKind.SDUI, ArtifactKind.fromMimeOrLang("application/vnd.solbraid.sdui+json", null))
        assertEquals(ArtifactKind.SDUI, ArtifactKind.fromMimeOrLang(null, "sdui"))
        assertEquals(ArtifactKind.SDUI, ArtifactKind.fromMimeOrLang(null, "solbraid-ui"))

        val sduiJson = """{"title":"部署面板","nodes":[{"type":"metric","label":"状态","value":"健康"}]}"""
        val items = listOf(
            TimelineItem.AgentMessage(
                id = "m1",
                text = "```sdui\n$sduiJson\n```",
                streaming = false,
            ),
            TimelineItem.ToolCall(
                id = "t1",
                name = "show_widget",
                input = sduiJson,
                result = "ok",
                status = ItemStatus.COMPLETED,
            ),
        )
        val extracted = extractArtifactsFromItems(items)
        assertEquals(2, extracted.size)
        assertEquals(ArtifactKind.SDUI, extracted[0].kind)
        assertEquals("部署面板", extracted[0].title)
        assertEquals(ArtifactKind.SDUI, extracted[1].kind)
        assertEquals("部署面板", extracted[1].title)
    }

    @Test
    fun `parseSduiDocument and template interpolation work across document shapes`() {
        val doc = parseSduiDocument("""{"title":"向导","subtitle":"步骤","nodes":[{"type":"slider","key":"cpu","value":4}]}""")
        assertNotNull(doc)
        assertEquals("向导", doc!!.title)
        assertEquals(1, doc.nodes.size)

        val single = parseSduiDocument("""{"type":"callout","text":"hello"}""", fallbackTitle = "默认")
        assertNotNull(single)
        assertEquals("默认", single!!.title)
        assertEquals(1, single.nodes.size)

        val interpolated = interpolateSduiTemplate("部署 {{env}} 使用 {{replicas}} 副本", mapOf("env" to "prod", "replicas" to 3))
        assertEquals("部署 prod 使用 3 副本", interpolated)
    }

    @Test
    fun `formatChartCompactValue formats millions, thousands, and decimals cleanly`() {
        assertEquals("2M", formatChartCompactValue(2_000_000.0))
        assertEquals("1.5M", formatChartCompactValue(1_500_000.0))
        assertEquals("12.5k", formatChartCompactValue(12_500.0))
        assertEquals("42%", formatChartCompactValue(42.0, "%"))
        assertEquals("3.25$", formatChartCompactValue(3.25, "$"))
    }

    @Test
    fun `computeDagLayers orders acyclic dependencies and safely handles cycles`() {
        val nodes = listOf(
            NativeDagNode("a", "A"),
            NativeDagNode("b", "B"),
            NativeDagNode("c", "C"),
        )
        val edges = listOf(
            NativeDagEdge("a", "b"),
            NativeDagEdge("b", "c"),
        )
        val layers = computeDagLayers(nodes, edges)
        assertEquals(0, layers["a"])
        assertEquals(1, layers["b"])
        assertEquals(2, layers["c"])

        val cyclic = computeDagLayers(
            listOf(NativeDagNode("x", "X"), NativeDagNode("y", "Y")),
            listOf(NativeDagEdge("x", "y"), NativeDagEdge("y", "x")),
        )
        assertEquals(2, cyclic.size)
    }

    @Test
    fun `parseTestBuildReport detects Node, Gradle, pytest, Cargo, and Jest outputs`() {
        val nodeOut = "# tests 7\n# pass 6\n# fail 1\n# skipped 0\n✖ should handle timeout"
        val nodeRep = parseTestBuildReport("node --test foo.test.mjs", nodeOut, 1)
        assertNotNull(nodeRep)
        assertEquals(6, nodeRep!!.passed)
        assertEquals(1, nodeRep.failed)
        assertEquals(listOf("should handle timeout"), nodeRep.failedCases)

        val pytestRep = parseTestBuildReport("pytest -q", "12 passed, 2 failed, 1 skipped in 1.4s\nFAILED tests/test_a.py::test_x", 1)
        assertNotNull(pytestRep)
        assertEquals(12, pytestRep!!.passed)
        assertEquals(2, pytestRep.failed)
        assertEquals(1, pytestRep.skipped)

        val cargoRep = parseTestBuildReport("cargo test", "test result: ok. 15 passed; 0 failed; 2 ignored", 0)
        assertNotNull(cargoRep)
        assertEquals(15, cargoRep!!.passed)
        assertEquals(2, cargoRep.skipped)
    }

    @Test
    fun `parseGrepHits, parseWebCitations, and parseDirectoryTree extract structured items`() {
        val grepOut = "src/Main.kt:12:fun main() {\nsrc/Main.kt:24:println(\"ok\")\nsrc/Util.kt:5:val x = 1"
        val hits = parseGrepHits("grep_search", grepOut)
        assertEquals(3, hits.size)
        assertEquals("src/Main.kt", hits[0].path)
        assertEquals(12, hits[0].line)

        val webJson = """{"results":[{"title":"Kotlin Docs","url":"https://kotlinlang.org/docs","snippet":"Official docs"}]}"""
        val cites = parseWebCitations("search_web", webJson)
        assertEquals(1, cites.size)
        assertEquals("kotlinlang.org", cites[0].domain)

        val dirOut = "app/\nruntime/\nbuild.gradle.kts\nsettings.gradle.kts"
        val entries = parseDirectoryTree("list_dir", dirOut)
        assertEquals(4, entries.size)
        assertTrue(entries[0].isDir)
    }

    @Test
    fun `computeInlineCharHighlights pinpoints exact changed substring`() {
        val (oldSpan, newSpan) = computeInlineCharHighlights("val timeout = 30_000", "val timeout = 60_000")
        assertNotNull(oldSpan)
        assertNotNull(newSpan)
        assertEquals("3", "val timeout = 30_000".substring(oldSpan!!))
        assertEquals("6", "val timeout = 60_000".substring(newSpan!!))

        val (sameA, sameB) = computeInlineCharHighlights("identical", "identical")
        assertNull(sameA)
        assertNull(sameB)
    }

    @Test
    fun `parseConflictBlocks and resolveConflictText handle current, incoming, and both`() {
        val conflicted = """
            line1
            <<<<<<< HEAD
            val mode = "fast"
            =======
            val mode = "ultrafast"
            >>>>>>> feature
            lineEnd
        """.trimIndent()
        val blocks = parseConflictBlocks(conflicted)
        assertEquals(1, blocks.size)
        assertEquals("HEAD", blocks[0].currentLabel)
        assertEquals("feature", blocks[0].incomingLabel)

        val cur = resolveConflictText(conflicted, mapOf(0 to ConflictChoice.CURRENT))
        assertTrue(cur.contains("""val mode = "fast"""") && !cur.contains("ultrafast"))

        val inc = resolveConflictText(conflicted, mapOf(0 to ConflictChoice.INCOMING))
        assertTrue(inc.contains("""val mode = "ultrafast"""") && !inc.contains("<<<<<<<"))

        val both = resolveConflictText(conflicted, mapOf(0 to ConflictChoice.BOTH))
        assertTrue(both.contains("""val mode = "fast"""") && both.contains("""val mode = "ultrafast""""))

        val paths = parseConflictedPathsFromGitStatus("UU app/src/Main.kt\n M README.md\nAA docs/spec.md")
        assertEquals(listOf("app/src/Main.kt", "docs/spec.md"), paths)
    }

    @Test
    fun `computeCommitGraphLayout assigns branch lanes for merge commits`() {
        val commits = listOf(
            GitCommit("c3", "Merge feature", "dev", "1m", parents = listOf("c2", "f1"), refs = listOf("HEAD -> main")),
            GitCommit("f1", "Feature work", "dev", "2m", parents = listOf("c1")),
            GitCommit("c2", "Main hotfix", "dev", "3m", parents = listOf("c1")),
            GitCommit("c1", "Initial", "dev", "1h", parents = emptyList()),
        )
        val layout = computeCommitGraphLayout(commits)
        assertEquals(4, layout.size)
        assertEquals(0, layout[0].lane)
        assertTrue(layout[0].parentLanes.size == 2)
    }

    @Test
    fun `parseElicitationSchema extracts numeric slider bounds, step, and rich format hints`() {
        val raw = JSONObject().put(
            "requestedSchema",
            JSONObject()
                .put("required", JSONArray().put("threads"))
                .put(
                    "properties",
                    JSONObject()
                        .put(
                            "threads",
                            JSONObject()
                                .put("type", "integer")
                                .put("title", "并发线程数")
                                .put("minimum", 1)
                                .put("maximum", 16)
                                .put("multipleOf", 1)
                                .put("default", 4),
                        )
                        .put(
                            "accent",
                            JSONObject()
                                .put("type", "string")
                                .put("format", "color")
                                .put("default", "#2563EB"),
                        ),
                ),
        )
        val fields = parseElicitationSchema(raw)
        assertEquals(2, fields.size)
        val threads = fields.first { it.name == "threads" }
        assertEquals(1.0, threads.minimum!!, 0.001)
        assertEquals(16.0, threads.maximum!!, 0.001)
        assertEquals(1.0, threads.step!!, 0.001)
        assertTrue(threads.required)
        val accent = fields.first { it.name == "accent" }
        assertEquals("color", accent.format)
    }
}
