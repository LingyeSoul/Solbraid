package com.galiais.agent

import com.galiais.agent.engine.ssh.*
import com.galiais.agent.engine.terminal.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.net.Socket
import java.nio.charset.CharacterCodingException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AuditBatch3M5TermSshTest {
    @Test fun editorRequiresReversibleEncodingAndPreservesBom() {
        val gb = charset("GB18030")
        val bytes = "中文原文".toByteArray(gb)
        assertNull(decodeRemoteText(bytes, "rev").encoding)
        val selected = decodeRemoteText(bytes, "rev", gb)
        assertEquals("中文原文", selected.content)
        assertArrayEquals(bytes, selected.encoding!!.encode(selected.content))
        val bom = byteArrayOf(-1, -2)
        val utf16 = bom + "原文".toByteArray(Charsets.UTF_16LE)
        val doc = decodeRemoteText(utf16, "rev")
        assertEquals("原文", doc.content)
        assertArrayEquals(bom + "改文".toByteArray(Charsets.UTF_16LE), doc.encoding!!.encode("改文"))
        assertNull(decodeRemoteText(byteArrayOf(-17,-69,-65,-1), "rev").encoding)
        assertThrows(CharacterCodingException::class.java) { SftpEncoding(Charsets.ISO_8859_1).encode("文") }
        assertThrows(CharacterCodingException::class.java) { SftpEncoding(Charsets.UTF_8).encode("\uD800") }
    }

    @Test fun limitsApplyToActualChunksAndRevisionsUseRawBytes() {
        val sink = ByteArrayOutputStream()
        val bounded = LimitedOutput(sink, 4)
        bounded.write(byteArrayOf(1,2,3))
        assertThrows(IOException::class.java) { bounded.write(byteArrayOf(4,5)) }
        bounded.write(4)
        assertThrows(IOException::class.java) { bounded.write(5) }
        assertArrayEquals(byteArrayOf(1,2,3,4), sink.toByteArray())
        val hash = remoteRevision { it.write('a'.code); it.write("bc".toByteArray()) }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hash)
        verifyRevision(hash, hash)
        assertThrows(SftpRevisionConflict::class.java) { verifyRevision(hash, null) }
        assertThrows(SftpRevisionConflict::class.java) { verifyRevision(hash, "changed") }
    }

    @Test(timeout = 2000) fun hugeChtAndCbtStopAtScreenEdges() {
        val engine = SolbraidTerminalEngine(12, 3)
        repeat(12) {
            engine.writeText("\u001b[99999999I")
            assertEquals(11, engine.captureViewport(0).cursorCol)
            engine.writeText("\u001b[99999999Z")
            assertEquals(0, engine.captureViewport(0).cursorCol)
        }
    }

    @Test fun masksWholeLogicalLineEvenForPartialCopyOrViewport() {
        val engine = SolbraidTerminalEngine(10, 2)
        val token = "ghp_" + "a".repeat(36)
        engine.writeText("界 " + token)
        val frame = engine.captureViewport(0, redact = true)
        assertTrue(frame.firstAbsRow > 0)
        assertTrue(frame.secretSpans!!.getValue(frame.firstAbsRow).any { it.startCol == 0 })
        assertEquals("***", engine.extractText(0, 3, 0, 5, redact = true))
        assertEquals("ghp", engine.extractText(0, 3, 0, 5))
        assertEquals("界 " + "*".repeat(40), engine.exportFullTranscript(true))
        engine.writeText("\r\n")
        assertFalse(engine.extractAllVisible(0, true).contains("aaa"))
    }

    @Test fun rawCommandHistoryPolicy() {
        assertNull(historyCommand(" echo private"))
        assertNull(historyCommand("\techo private"))
        assertNull(historyCommand("export API_KEY=private"))
        assertNull(historyCommand("echo ghp_" + "z".repeat(36)))
        assertEquals("pwd", historyCommand("pwd  "))
    }

    private fun session(scope: CoroutineScope, envId: String? = null, renew: EnvTerminalBridge? = null,
                        recorded: (String) -> Unit = {}): LiveTerminalSession =
        LiveTerminalSession("test", "term", "/work", null, "", 12, 3, scope, { TerminalThemes.CASCADIA_DARK },
            {}, recorded, { _, _ -> }, {}, linuxEnvId = envId, renewBridge = renew)

    @Test fun reconnectRequestsFreshCredentialForOriginalDistribution() = runBlocking {
        var generation = 0
        val s = session(this, "alpine") { }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { s.freshBridge(90, 24) } }
        val alpine = session(this, "alpine", renew = { id, cwd, cols, rows ->
            assertEquals("alpine", id)
            assertEquals("/work", cwd)
            assertEquals(90 to 24, cols to rows)
            10000 to "token-${++generation}"
        })
        assertEquals(10000 to "token-1", alpine.freshBridge(90, 24))
        assertEquals(10000 to "token-2", alpine.freshBridge(90, 24))
        assertNull(session(this, "default").freshBridge(90, 24))
    }

    @Test(timeout = 5000) fun closingInterruptsBlockedWriterAndFullQueueRejectsWithoutRecording() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val entered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val recorded = mutableListOf<String>()
        val session = session(scope, recorded = { recorded += it })
        val socket = object : Socket() { override fun close() { closed.countDown() } }
        val blocked = object : OutputStream() {
            override fun write(b: Int) {
                entered.countDown()
                closed.await()
                throw IOException("closed")
            }
        }
        try {
            session.attachLocal("id", socket, DataOutputStream(blocked), Job())
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            repeat(600) { assertTrue(session.engine.sendText("x")) }
            assertFalse(session.engine.sendText("v".repeat(TEXT_LIMIT) + "\r"))
            assertTrue(recorded.isEmpty())
            session.dispose()
            assertTrue(closed.await(2, TimeUnit.SECONDS))
        } finally { socket.close(); scope.cancel() }
    }

    @Test(timeout = 5000) fun idleTimerWaitsForRequestAndCanBeRearmed() = runBlocking {
        val mutex = Mutex()
        val timer = SftpIdleTimer(mutex)
        var evictions = 0
        val closed = CompletableDeferred<Unit>()
        mutex.withLock {
            timer.arm(this, 10) { evictions++ }
            delay(40)
            assertEquals(0, evictions)
            timer.cancel()
            timer.arm(this, 20) { evictions++; closed.complete(Unit) }
        }
        withTimeout(1500) { closed.await() }
        assertEquals(1, evictions)
    }
}
