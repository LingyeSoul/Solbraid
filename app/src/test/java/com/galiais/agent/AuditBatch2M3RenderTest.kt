package com.galiais.agent

import com.galiais.agent.ui.*
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class AuditBatch2M3RenderTest {
    @Test fun primesHaveOneSuperscriptAndNegationUsesTheSharedBudget() {
        val primes = MathTexParser.parse("x" + "'".repeat(2000)) as MathNode.Script
        assertEquals("′".repeat(2000), (primes.sup as MathNode.TextAtom).text)
        assertTrue(MathTexParser.isSafe(primes))
        val negated = "\\not ".repeat(700) + "x"
        assertEquals(MathNode.TextAtom(negated), MathTexParser.parse(negated))
        assertTrue(MathTexParser.parse("x".repeat(2000)) is MathNode.TextAtom)
        var nested: MathNode = MathNode.TextAtom("x")
        repeat(2000) { nested = MathNode.Boxed(nested) }
        assertFalse(MathTexParser.isSafe(nested))
        assertFalse(MathTexParser.isSafe(MathNode.Row(List(512) { MathNode.Space(1f) })))
    }

    @Test fun wideTablesCountAllColumnsAndBudgetPaddedCellsIncludingTheHeader() {
        val line = (1..500).joinToString(",")
        val preview = parseCsvPreview(List(32) { line }.joinToString("\n"))
        assertEquals(31, preview.totalRows)
        assertEquals(500, preview.totalColumns)
        assertTrue(preview.rowsTruncated && preview.columnsTruncated)
        assertEquals(24, preview.headers.size)
        assertTrue(preview.rows.all { it.size == 24 })
        assertTrue((1 + preview.rows.size) * preview.headers.size <= 400)
        val narrow = parseCsvPreview("a,b\n\"x,y\",\"a\"\"b\"")
        assertEquals(listOf("x,y", "a\"b"), narrow.rows.single())
        assertFalse(narrow.rowsTruncated || narrow.columnsTruncated)
    }

    private fun uiFile(name: String): String {
        val path = "src/main/java/com/galiais/agent/ui/$name.kt"
        return listOf(File(path), File("app/$path")).first { it.exists() }.readText()
    }

    @Test fun cacheHoldsBitmapsUnderCompactContentKeys() {
        val prefix = "data:image/png;base64," + "a".repeat(1024 * 1024)
        val key = messageBitmapCacheKey(prefix + "Aa", 640)
        assertTrue(key.length < 100)
        assertNotEquals(key, messageBitmapCacheKey(prefix + "BB", 640))
        assertNotEquals(key, messageBitmapCacheKey(prefix + "Aa", 320))
        assertTrue(uiFile("MessageImages").contains("LruCache<String, Bitmap>"))
    }

    @Test fun crashedVisibleAndIdleInstancesCannotReenterThePool() {
        val registry = WebViewRegistry<Any>()
        val studio = Any()
        val live = Any()
        assertTrue(registry.show(studio))
        assertTrue(registry.show(live))
        assertFalse(registry.hide(studio))
        val events = mutableListOf<String>()
        fun crash(view: Any) = registry.rendererGone(view, {
            assertTrue(registry.isDestroyed(it))
            events.add("destroy")
        }, { events.add("notify") })
        assertTrue(crash(studio))
        assertTrue(crash(studio))
        assertEquals(listOf("destroy", "notify"), events)
        assertFalse(registry.show(studio))
        assertTrue(registry.hide(live))
        assertTrue(registry.show(live))
        assertTrue(crash(live))
        assertFalse(registry.retire(live))
        assertFalse(registry.show(live))
        val recovery = PreviewRecovery()
        recovery.crashed()
        recovery.retry()
        assertFalse(recovery.failed)
        recovery.crashed()
        recovery.retry()
        assertTrue(recovery.failed && recovery.sourceOnly)
    }

    @Test fun everyClientHandlesRendererDeathIncludingIdleClients() {
        for (file in listOf("LivePreviewSheet", "RichInlineRenderer", "ArtifactStudioSheet")) {
            val source = uiFile(file)
            assertTrue(source.contains("object : ArtifactWebViewClient("))
            assertTrue(source.contains("ArtifactWebViewPool.onWebViewVisible("))
            assertTrue(source.contains("onRelease = "))
        }
        val pool = uiFile("ArtifactWebViewPool")
        assertTrue(pool.contains("view.webViewClient = ArtifactWebViewClient()"))
        assertTrue(pool.contains("ArtifactWebViewPool.rendererGone(view, onGone)"))
    }
}
