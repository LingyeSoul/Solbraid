package com.galiais.agent

import com.galiais.agent.engine.fs.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

class AuditBatch3M5FsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun strictEncodingIdentifiesFirstBadCharacter() {
        val e = assertThrows(TextEncodingException::class.java) {
            TextCodec.encodeText("ok😀", TextEncoding.ISO_8859_1, LineEnding.LF)
        }
        assertTrue(e.message!!.contains("ISO-8859-1"))
        assertTrue(e.message!!.contains("U+1F600"))
        assertTrue(e.message!!.contains("偏移 2"))
        assertThrows(TextEncodingException::class.java) {
            TextCodec.encodeText("\uD800", TextEncoding.UTF_8, LineEnding.LF)
        }
    }

    @Test fun oldDraftConflictsEvenWhenFileSizeAndTimestampMatch() {
        val base = FileRevision(10, 2, "aa")
        val draft = EditorDraft("linux", "/file", base.encode(), "edit", "gb18030", "CRLF", 20)
        assertFalse(draft.conflictsWith(base.encode()))
        assertTrue(draft.conflictsWith(base.copy(sha256 = "bb").encode()))
        assertTrue(draft.copy(baseRevision = "").conflictsWith(base.encode()))
    }

    @Test fun onlyOneWriterCanCommitAgainstTheSameRevision() = runBlocking {
        val target = temp.newFile().apply { writeText("0") }
        fun revision() = FileRevision(1, target.length(), TextCodec.sha256File(target))
        val expected = revision().encode()
        val outcomes = listOf("A", "B").map { body ->
            async {
                try {
                    TargetWrites.commit(target.canonicalPath, expected, { revision() }) {
                        yield()
                        val staged = temp.newFile().apply { writeText(body) }
                        LocalFsHelper.replaceAtomically(staged, target)
                    }
                    body
                } catch (_: RevisionConflictException) {
                    null
                }
            }
        }.awaitAll()
        assertEquals(outcomes.filterNotNull().single(), target.readText())
    }

    @Test fun pageRevisionIncludesOriginalBytes() {
        val file = temp.newFile().apply { writeText("first\r\n") }
        val page = TextCodec.readTextPage(file, 0)
        file.writeText("other\r\n")
        assertFalse(TargetWrites.matches(FileRevision(1, page.totalBytes, page.rangeSha256).encode(),
            FileRevision(1, file.length(), TextCodec.sha256File(file))))
    }

    @Test fun failedAtomicMovePreservesOriginal() {
        val target = temp.newFile().apply { writeText("original") }
        assertThrows(IOException::class.java) {
            LocalFsHelper.replaceAtomically(File(temp.root, "missing"), target)
        }
        assertEquals("original", target.readText())
    }

    @Test fun shortSafWriteRollsBackAndFailedRollbackRetainsBackup() {
        val target = temp.newFile().apply { writeText("original") }
        val staged = temp.newFile().apply { writeText("replacement") }
        val backups = temp.newFolder()
        for (restoreFails in listOf(false, true)) {
            var opens = 0
            val error = assertThrows(IOException::class.java) {
                LocalFsHelper.replaceSafContent(backups, staged, { target.inputStream() }) {
                    val out = target.outputStream()
                    if (++opens == 2 && !restoreFails) out
                    else object : java.io.OutputStream() {
                        override fun write(b: Int) = Unit
                        override fun close() = out.close()
                    }
                }
            }
            assertEquals(2, opens)
            if (restoreFails) {
                val backup = backups.listFiles()!!.single()
                assertEquals("original", backup.readText())
                assertTrue(error.message!!.contains(backup.absolutePath))
            } else {
                assertEquals("original", target.readText())
                assertTrue(backups.listFiles()!!.isEmpty())
            }
        }
    }

    @Test fun tarPreflightAndActualSizeEnforceLimits() {
        val size = TarQuota.listedSize("-rw-r--r-- owner/group ${TarQuota.single + 1} 2026-01-01 10:00 entry")
        assertThrows(IllegalStateException::class.java) { TarQuota.add(0, size) }
        assertThrows(IllegalStateException::class.java) { TarQuota.add(TarQuota.total, 1) }
        assertEquals(TarQuota.total, TarQuota.add(TarQuota.total - 1, 1))
        assertThrows(IllegalStateException::class.java) { TarQuota.listedSize("lrwxrwxrwx a/b 0 date link") }
        RandomAccessFile(temp.newFile(), "rw").use { it.setLength(size) }
        assertThrows(IllegalStateException::class.java) { TarQuota.checkOutput(temp.root) }
    }
}
