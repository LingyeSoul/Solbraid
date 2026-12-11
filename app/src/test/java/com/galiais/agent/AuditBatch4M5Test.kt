package com.galiais.agent

import com.galiais.agent.engine.fs.*
import com.galiais.agent.engine.planDirectoryUpload
import com.galiais.agent.engine.ssh.TranscriptDecoder
import com.galiais.agent.engine.terminal.TerminalImageStore
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AuditBatch4M5Test {
    @get:Rule val temp = TemporaryFolder()

    @Test fun visibleImageSurvivesEvictionAcrossFormats() {
        val store = TerminalImageStore(maxSourceBytes = 16)
        fun encoded(row: Int) = store.handleOsc1337("File=inline=1:AAAAAAAAAAA=", row, 0, 80, 24)
        assertTrue(encoded(0) > 0)
        assertTrue(encoded(30) > 0)
        store.snapshotVisible(0, 2)
        assertTrue(store.handleSixel("q!2@", 60, 0, 80, 24) > 0)
        assertEquals(listOf(0, 60), store.snapshotVisible(0, 100).map { it.absRow })
        assertEquals(0, store.handleSixel("q!100~", 90, 0, 80, 24))
        assertEquals(2, store.count())
    }

    @Test fun archiveBudgetsCountFilteredNamesAndUtf8Bytes() {
        fun preview(count: Int, name: (Int) -> String): ArchiveEngine.ZipPreview {
            val file = temp.newFile()
            ZipOutputStream(file.outputStream().buffered()).use { zip ->
                repeat(count) {
                    zip.putNextEntry(ZipEntry(name(it)))
                    zip.closeEntry()
                }
            }
            return ArchiveEngine.previewZip(file)
        }
        assertFalse(preview(2) { "$it" }.truncated)
        val display = preview(2001) { "$it" }
        assertEquals(2000, display.items.size)
        assertTrue(display.truncated)
        val filtered = preview(8193) { "__MACOSX/$it" }
        assertTrue(filtered.truncated)
        assertTrue(filtered.items.isEmpty())
        val names = preview(200) { "名".repeat(1000) + it }
        assertTrue(names.truncated)
        assertTrue(names.items.size in 1 until 200)
    }

    @Test fun alignedSearchAgreesWithPagesInBothByteOrders() {
        for (enc in listOf(TextEncoding.UTF_16_LE, TextEncoding.UTF_16_BE)) {
            val prefix = "a".repeat(32765) + "\u0a0a\r\n"
            val file = temp.newFile().apply {
                writeBytes(TextCodec.encodeText(prefix + "目标😀\u010a\n尾", enc, LineEnding.CRLF))
            }
            val hit = TextCodec.searchLargeFile(file, "^目标😀", true, encoding = enc).single()
            assertEquals(2, hit.lineNumber)
            assertEquals(2L + prefix.length * 2L, hit.byteOffset)
            val page = TextCodec.readTextPage(file, hit.pageIndex, encoding = enc)
            assertTrue(hit.byteOffset in page.startOffset until page.endOffset)
            assertTrue(page.content.contains("目标😀"))
        }
    }

    @Test fun transcriptPreservesUtf8AndFiltersSplitControlStrings() {
        val decoder = TranscriptDecoder()
        val bytes = "中\u001b[31m😀\u001b]0;标题\u001b\\\r\n\u001bPpayload\u001b\\尾".toByteArray()
        val result = buildString {
            for (i in bytes.indices) append(decoder.decode(bytes, i, 1))
            append(decoder.decode(byteArrayOf(), end = true))
        }
        assertEquals("中😀\n尾", result)
    }

    @Test fun uploadManifestIncludesEmptyDirectoriesAndReportsSkippedPaths() {
        val root = temp.newFolder()
        File(root, "a/b/empty").mkdirs()
        val (all, skipped) = planDirectoryUpload(root)
        assertEquals(listOf("a", "a/b", "a/b/empty"), all.map { it.relativeTo(root).path })
        assertTrue(skipped.isEmpty())
        assertEquals(listOf("a/b"), planDirectoryUpload(root, maxDepth = 1).second)
        assertEquals(listOf("a/b/empty"), planDirectoryUpload(root, maxEntries = 2).second)
    }

    @Test fun failedDraftSaveKeepsPreviousCopy() {
        val dir = temp.newFolder()
        val ref = FileRef(FileScope.LINUX_WORKSPACE, "/test")
        fun save(dir: File, body: String) =
            EditorDraftStore.saveDraftToDir(dir, ref, "base", body, TextEncoding.UTF_8, LineEnding.LF)
        assertTrue(save(dir, "old"))
        assertFalse(save(dir, "界".repeat(700000)))
        assertEquals("old", EditorDraftStore.loadDraftFromDir(dir, ref)?.draftText)
        assertFalse(save(temp.newFile(), "new"))
    }
}
