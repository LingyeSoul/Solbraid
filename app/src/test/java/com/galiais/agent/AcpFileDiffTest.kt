package com.galiais.agent

import com.galiais.agent.engine.acpFileDiffs
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpFileDiffTest {
    @Test fun piEditArrayBecomesOneFileEdit() {
        val input = JSONObject(
            """{"path":"src/a.kt","edits":[{"oldText":"old line","newText":"new line"},{"oldText":"tail","newText":"head"}]}""",
        )
        val diffs = acpFileDiffs("edit", input, emptyList())
        assertEquals(1, diffs.size)
        assertEquals("src/a.kt", diffs[0].path)
        assertEquals("update", diffs[0].kind)
        assertTrue(diffs[0].diff.contains("-old line"))
        assertTrue(diffs[0].diff.contains("+new line"))
        assertTrue(diffs[0].diff.contains("-tail"))
        assertTrue(diffs[0].diff.contains("+head"))
    }

    @Test fun ompReplacePayloadBecomesOneFileEdit() {
        val input = JSONObject("""{"path":"target.txt","old_string":"old line","new_string":"new line"}""")
        val diffs = acpFileDiffs("edit", input, emptyList())
        assertEquals(1, diffs.size)
        assertEquals("target.txt", diffs[0].path)
        assertTrue(diffs[0].diff.contains("@@ -1,1 +1,1 @@"))
        assertTrue(diffs[0].diff.contains("-old line"))
        assertTrue(diffs[0].diff.contains("+new line"))
    }

    @Test fun ompContentDiffBlocksTakePrecedence() {
        val blocks = listOf(JSONObject()
            .put("type", "diff").put("path", "/workspace/a.kt")
            .put("oldText", "alpha\n").put("newText", "beta\n"))
        val diffs = acpFileDiffs("edit", JSONObject().put("path", "ignored.kt"), blocks)
        assertEquals(1, diffs.size)
        assertEquals("/workspace/a.kt", diffs[0].path)
        assertEquals("update", diffs[0].kind)
        assertTrue(diffs[0].diff.contains("-alpha"))
        assertTrue(diffs[0].diff.contains("+beta"))
    }

    @Test fun hubCompactedDiffBlockIsUsedAsIs() {
        val diff = "--- a/workspace/a.kt\n+++ b/workspace/a.kt\n@@ -1,1 +1,1 @@\n-old\n+new\n"
        val block = JSONObject()
            .put("type", "diff").put("path", "/workspace/a.kt").put("kind", "update").put("diff", diff)
        val diffs = acpFileDiffs("edit", null, listOf(block))
        assertEquals(1, diffs.size)
        assertEquals("/workspace/a.kt", diffs[0].path)
        assertEquals("update", diffs[0].kind)
        assertEquals(diff, diffs[0].diff)
    }

    @Test fun nullOldTextMarksCreatedFileAsAdd() {
        val block = JSONObject("""{"type":"diff","path":"new.kt","oldText":null,"newText":"hello\n"}""")
        val diffs = acpFileDiffs("edit", null, listOf(block))
        assertEquals(1, diffs.size)
        assertEquals("add", diffs[0].kind)
        assertTrue(diffs[0].diff.contains("+hello"))
    }
}
