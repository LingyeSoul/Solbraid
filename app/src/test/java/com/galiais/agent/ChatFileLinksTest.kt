package com.galiais.agent

import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.fs.FileNode
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.ui.fileRevealListIndex
import com.galiais.agent.ui.parseFileLinkTarget
import com.galiais.agent.ui.resolveChatFileLink
import org.junit.Assert.*
import org.junit.Test

class ChatFileLinksTest {
    @Test
    fun linksFromAllAgentsResolveToTheirDirectoryAndOptionalLine() {
        val cases = listOf(
            "/home/agent/project/src/main.kt:12" to "/home/agent/project/src/main.kt",
            "src/main.kt#L12-L24" to "/home/agent/project/src/main.kt",
            "./src/../src/main.kt:12:3" to "/home/agent/project/src/main.kt",
            "file://localhost/home/agent/project/src/main.kt#L12" to "/home/agent/project/src/main.kt",
            "file:///home/agent/project/%E6%96%87%E6%A1%A3%20a+b.md#L12" to "/home/agent/project/文档 a+b.md",
        )
        for ((url, expected) in cases) {
            val parsed = requireNotNull(parseFileLinkTarget(url))
            val target = resolveChatFileLink(parsed.first, parsed.second, "/home/agent/project")
            assertEquals(expected, target.ref.path)
            assertEquals(expected.substringBeforeLast('/'), target.ref.parentPath)
            assertEquals(12, target.line)
            assertEquals(FileScope.LINUX_WORKSPACE, target.ref.scope)
        }
    }

    @Test
    fun encodedFilenameCharactersAreNotMistakenForLineOrQuerySyntax() {
        assertEquals("a+b.md" to null, parseFileLinkTarget("a+b.md"))
        assertEquals("a#b:12.md" to null, parseFileLinkTarget("a%23b%3A12.md"))
        assertEquals("a:12" to null, parseFileLinkTarget("a%3A12"))
        assertEquals("README.md" to null, parseFileLinkTarget("README.md"))
        assertEquals(FileScope.ANDROID_STORAGE, resolveChatFileLink("/sdcard/Download/test.pdf", null, "/home/agent").ref.scope)
    }

    @Test
    fun webAnchorsRemoteAuthoritiesAndMalformedDestinationsAreNotLocalFiles() {
        for (url in listOf("https://example.com/file.kt:12", "mailto:me@example.com", "javascript:alert(1)",
            "file://other-host/etc/passwd", "//example.com/path", "#L12", "", "/tmp/%00bad", "/tmp/bad%", "?query")) {
            assertNull(url, parseFileLinkTarget(url))
        }
    }

    @Test
    fun fileListScrollAccountsForBothSectionHeaders() {
        fun node(name: String, directory: Boolean) = FileNode(FileScope.LINUX_WORKSPACE, "/project/$name", name, directory)
        val dirs = listOf(node("src", true), node("tests", true))
        val files = listOf(node("a.md", false), node("b.md", false))
        assertEquals(1, fileRevealListIndex(dirs, files, "/project/src"))
        assertEquals(5, fileRevealListIndex(dirs, files, "/project/b.md"))
        assertEquals(1, fileRevealListIndex(emptyList(), files, "/project/b.md"))
        assertEquals(0, fileRevealListIndex(dirs, emptyList(), "/project/src"))
        assertEquals(-1, fileRevealListIndex(dirs, files, "/project/missing"))
    }

    @Test
    fun sessionLinksRoundTripAndExtractAcrossEngines() {
        val agy = ConversationKey(EngineKind.of("antigravity"), "683d13a7-04f6-4b05-ae95-921d661e9c46")
        assertEquals("solbraid://session/antigravity/683d13a7-04f6-4b05-ae95-921d661e9c46", agy.sessionLink)
        assertEquals("sb://s/agy/683d13a7", agy.shortSessionLink)
        assertEquals("683d13a7", agy.shortId)
        assertEquals("测试 · #683d13a7", agy.sessionBadgeLabel("测试"))
        assertEquals("Antigravity #683d13a7", agy.sessionBadgeLabel(null))
        assertEquals(agy, ConversationKey.parseSessionLink(agy.sessionLink))
        assertEquals(agy, ConversationKey.parseSessionLink("「${agy.sessionLink}」，"))
        assertEquals(ConversationKey(EngineKind.of("antigravity"), "683d13a7"), ConversationKey.parseSessionLink(agy.shortSessionLink))
        assertEquals(ConversationKey(EngineKind.CLAUDE, "abcd1234"), ConversationKey.parseSessionLink("sb://s/cc/abcd1234"))
        assertEquals(ConversationKey(EngineKind.CODEX, "01a253b3"), ConversationKey.parseSessionLink("sb://s/cx/01a253b3"))

        val encoded = ConversationKey(EngineKind.CODEX, "sess:with space")
        assertEquals(encoded, ConversationKey.parseSessionLink(encoded.sessionLink))
        assertEquals(encoded, ConversationKey.parseSessionLink(encoded.shortSessionLink))

        val text = "请读取 sb://s/agy/683d13a7，并对比 solbraid://session/codex/01a253b3-2eef-7d83-83ec-d2139b1e4e0a。"
        val extracted = ConversationKey.extractSessionLinks(text)
        assertEquals(2, extracted.size)
        assertEquals(ConversationKey(EngineKind.of("antigravity"), "683d13a7"), extracted[0])
        assertEquals(ConversationKey(EngineKind.CODEX, "01a253b3-2eef-7d83-83ec-d2139b1e4e0a"), extracted[1])
        assertEquals("修复问题", ConversationKey.stripSessionLinksForDisplay("修复问题 solbraid://session/antigravity/df39370c-4026-4ac6-8bc1-e33b8cb70e4b"))

        assertNull(ConversationKey.parseSessionLink("solbraid://session/antigravity/../etc/passwd"))
        assertNull(ConversationKey.parseSessionLink("sb://s/agy/../etc/passwd"))
        assertNull(ConversationKey.parseSessionLink("https://example.com/session/a/b"))
        assertNull(ConversationKey.parseSessionLink(""))
    }
}
