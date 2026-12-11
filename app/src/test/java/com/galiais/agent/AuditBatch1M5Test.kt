package com.galiais.agent

import com.galiais.agent.engine.fs.ExternalStorageBridge
import com.galiais.agent.engine.fs.LocalFsHelper
import com.galiais.agent.engine.fs.RootFsDaemon
import com.galiais.agent.engine.ssh.commitDownload
import com.galiais.agent.ui.files.PreviewLoadState
import com.galiais.agent.ui.files.loadStudioPreview
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AuditBatch1M5Test {
    @get:Rule val temp = TemporaryFolder()

    @Test fun guestLinksResolveInOrderAndAbsoluteTargetsRestartAtRoot() {
        val root = temp.newFolder("guest")
        val nested = File(root, "data/nested").apply { mkdirs() }
        val source = File(nested.parentFile, "source").apply { writeText("guest") }
        Files.createSymbolicLink(File(root, "alias").toPath(), Paths.get("/data/nested"))
        assertEquals(source, LocalFsHelper.resolveGuestPath(root, "/alias/../source"))
        assertEquals(File(root, "alias"), LocalFsHelper.resolveGuestPath(root, "/alias", followLeaf = false))
    }

    @Test fun guestTraversalCyclesAndRootLinkAreRejected() {
        val root = temp.newFolder("guest")
        Files.createSymbolicLink(File(root, "escape").toPath(), Paths.get("../outside"))
        Files.createSymbolicLink(File(root, "loop").toPath(), Paths.get("loop"))
        for (path in listOf("/escape/file", "/loop", "/../outside")) {
            assertThrows(SecurityException::class.java) { LocalFsHelper.resolveGuestPath(root, path) }
        }
        val alias = File(temp.root, "root-link")
        Files.createSymbolicLink(alias.toPath(), root.toPath())
        assertThrows(SecurityException::class.java) { LocalFsHelper.resolveGuestPath(alias, "/file") }
    }

    @Test fun privilegedGuestDirectoryRejectsRedirectedParentBeforeCreatingFile() {
        val root = temp.newFolder("root").canonicalFile
        val directory = File(root, "child").apply { mkdir() }
        val outside = temp.newFolder("outside")
        fun createMarker(): Int = ProcessBuilder("sh", "-c",
            RootFsDaemon.enterGuestDirectory(directory, root) + "touch marker").start().waitFor()
        assertEquals(0, createMarker())
        assertTrue(File(directory, "marker").delete())
        assertTrue(directory.delete())
        Files.createSymbolicLink(directory.toPath(), outside.toPath())
        assertEquals(23, createMarker())
        assertFalse(File(outside, "marker").exists())
    }

    @Test fun sameNameSizeAndTimestampGetIndependentShareSnapshots() {
        val cache = temp.newFolder("cache")
        val first = File(temp.newFolder("one"), "report.txt").apply { writeText("one") }
        val second = File(temp.newFolder("two"), first.name).apply {
            writeText("two")
            setLastModified(first.lastModified())
        }
        val a = ExternalStorageBridge.createShareSnapshot(cache, first, first.name)
        val b = ExternalStorageBridge.createShareSnapshot(cache, second, second.name)
        first.writeText("new")
        assertEquals(first.name, a.name)
        assertEquals(a.name, b.name)
        assertNotEquals(a.parentFile, b.parentFile)
        assertEquals("one", a.readText())
        assertEquals("two", b.readText())
    }

    @Test fun onlyCompletePreviewPermitsOriginalSave() {
        val file = temp.newFile()
        for (text in listOf("", "1234")) {
            file.writeText(text)
            val preview = loadStudioPreview(file, 4)
            assertEquals(PreviewLoadState.COMPLETE, preview.state)
            assertNull(preview.state.readOnlyReason)
            assertEquals(text, preview.text)
        }
        file.appendText("5")
        val prefix = loadStudioPreview(file, 4)
        assertEquals(PreviewLoadState.TRUNCATED, prefix.state)
        assertNotNull(prefix.state.readOnlyReason)
        assertEquals("1234", prefix.text)
        assertTrue(file.delete())
        val failure = loadStudioPreview(file, 4)
        assertEquals(PreviewLoadState.READ_ERROR, failure.state)
        assertNotNull(failure.state.readOnlyReason)
        assertNull(failure.text)
    }

    @Test fun interruptedOrShortDownloadPreservesExistingFileAndCleansPart() {
        val dir = temp.newFolder()
        val target = File(dir, "target").apply { writeText("old") }
        val cancel = AtomicBoolean()
        assertThrows(CancellationException::class.java) {
            commitDownload(target, 3L, cancel) { it.writeText("new"); cancel.set(true) }
        }
        assertEquals("old", target.readText())
        cancel.set(false)
        assertThrows(IOException::class.java) {
            commitDownload(target, 3L, cancel) { throw IOException("disconnected") }
        }
        assertThrows(IllegalStateException::class.java) {
            commitDownload(target, 3L, cancel) { it.writeText("n") }
        }
        assertEquals("old", target.readText())
        assertEquals(listOf(target), dir.listFiles()!!.toList())
        commitDownload(target, 3L, cancel) { it.writeText("new") }
        assertEquals("new", target.readText())
        assertEquals(listOf(target), dir.listFiles()!!.toList())
    }

    @Test fun backupRefusesLinkAndAbortsBodyOnCopyFailure() {
        val target = temp.newFile("target").apply { writeText("original") }
        val victim = temp.newFile("other").apply { writeText("other") }
        val bak = File(temp.root, "target.bak")
        val work = temp.newFolder("private")
        fun transaction(workDir: File): Int {
            val script = "__target=\$1\n__work=\$2\n" + RootFsDaemon.backupBeforeCommitScript +
                "\nprintf new > \"\$__target\""
            return ProcessBuilder("sh", "-c", script, "test", target.path, workDir.path).start().waitFor()
        }
        Files.createSymbolicLink(bak.toPath(), victim.toPath())
        assertEquals(24, transaction(work))
        assertTrue(Files.isSymbolicLink(bak.toPath()))
        assertEquals("other", victim.readText())
        assertEquals("original", target.readText())
        assertTrue(bak.delete())
        bak.writeText("previous")
        assertEquals(24, transaction(File(temp.root, "missing")))
        assertEquals("previous", bak.readText())
        assertEquals("original", target.readText())
        assertEquals(0, transaction(work))
        assertEquals("original", bak.readText())
        assertEquals("new", target.readText())
    }
}
