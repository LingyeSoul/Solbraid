package com.galiais.agent

import com.galiais.agent.engine.mobile.persistMobileShot
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AuditBatch4M6Test {
    @get:Rule val temp = TemporaryFolder()

    @Test fun failedRootfsWriteRotatesReadableCacheShots() {
        val root = temp.newFile("blocked-root")
        val cache = temp.newFolder("cache")
        val dir = File(cache, "mobile-shots").apply { mkdir() }
        repeat(30) { i ->
            File(dir, "old-$i.jpg").apply {
                writeText("old")
                assertTrue(setLastModified(1_000_000L + i * 2_000L))
            }
        }
        val recording = File(dir, "rec-keep.mp4").apply { writeText("keep") }
        val bytes = byteArrayOf(1, 2, 3)
        val (guestPath, hostFile) = persistMobileShot(root, cache, bytes)
        assertNull(guestPath)
        assertEquals(dir, hostFile.parentFile)
        assertArrayEquals(bytes, hostFile.readBytes())
        assertEquals(30, dir.listFiles()!!.count { it.extension == "jpg" })
        assertFalse(File(dir, "old-0.jpg").exists())
        assertTrue(recording.exists())
    }

    @Test fun rootfsSuccessReturnsMatchingGuestPath() {
        val root = temp.newFolder("root")
        val (guestPath, hostFile) = persistMobileShot(root, temp.newFolder("cache"), byteArrayOf(42))
        assertEquals("/home/agent/.galiais/mobile-shots/${hostFile.name}", guestPath)
        assertEquals(File(root, guestPath!!.removePrefix("/")), hostFile)
        assertArrayEquals(byteArrayOf(42), hostFile.readBytes())
    }
}
