package com.galiais.agent

import com.galiais.agent.engine.ForwardFrame
import com.galiais.agent.engine.drainForwardFrames
import com.galiais.agent.engine.ForwardProgress
import com.galiais.agent.engine.debug.*
import com.galiais.agent.engine.fs.RootFsDaemon.CommandHandle
import com.galiais.agent.engine.mobile.MobileDriverStop
import com.galiais.agent.engine.mobile.MobileUseEngine.DisplayTarget
import com.galiais.agent.engine.mobile.withRecordingCleanup
import com.galiais.agent.engine.mobile.rotateRecordings
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AuditBatch3M6DebugTest {
    @Test fun stopInterruptsBlockedDriverBeforeAcknowledgingExit() = runBlocking {
        val controller = MobileDriverStop()
        val handle = CommandHandle()
        val pipe = java.io.PipedInputStream()
        val writer = java.io.PipedOutputStream(pipe)
        val started = CompletableDeferred<Unit>()
        val interrupted = CompletableDeferred<Unit>()
        val finishCleanup = CompletableDeferred<Unit>()
        val reader = launch(Dispatchers.IO) {
            controller.operation.withLock {
                handle.attach { writer.close(); interrupted.complete(Unit) }
                started.complete(Unit)
                assertEquals(-1, pipe.use { it.read() })
                finishCleanup.await()
                handle.detach()
            }
        }
        started.await()
        controller.interrupt(handle)
        assertTrue(interrupted.isCompleted)
        val ack = launch(start = CoroutineStart.UNDISPATCHED) { controller.awaitExit {} }
        assertTrue(controller.stopping.value)
        assertFalse(ack.isCompleted)
        finishCleanup.complete(Unit)
        joinAll(reader, ack)
        assertFalse(controller.stopping.value)
        assertThrows(CancellationException::class.java) { handle.checkActive() }

        val late = CommandHandle()
        late.interrupt()
        var killed = false
        late.attach { killed = true }
        assertTrue(killed)
    }

    @Test fun debugMainDisplayIgnoresPreviousOperation() {
        for (foreground in listOf(false, true)) {
            assertFalse(DisplayTarget.MAIN_DISPLAY.usesPrivateDisplay(foreground))
            assertEquals(!foreground, DisplayTarget.OPERATION.usesPrivateDisplay(foreground))
        }
    }

    @Test fun unboundRemoteTargetsNeverReachLocalhost() = runBlocking {
        val app = GaliaisApplication()
        val lab = DebugNetworkLab(app, DebugMultiOsExecutor(app))
        for (kind in listOf(DebugTargetKind.PC_AGENT, DebugTargetKind.SSH_HOST)) {
            val target = DebugTarget("remote", "remote", "", kind, DebugOsKind.UNKNOWN,
                DebugPrivilegeLevel.SANDBOX, emptySet(), online = false)
            val results = listOf(lab.runDnsLookup("localhost", target), lab.runTcpProbe("localhost:80", target),
                lab.runHttpProbe("http://localhost", target = target), lab.runTlsInspect("localhost", target))
            for (result in results) {
                assertFalse(result.ok)
                assertEquals("未执行", result.originLabel)
                assertTrue(result.summary.contains("目标执行器不可用"))
            }
        }
    }

    @Test fun wiretapBudgetsFieldsAndNeverSerializesInputOrResponse() {
        val secret = "clipboard-content"
        val payload = object : JSONObject() {
            override fun toString(): String = error("unbounded serialization")
        }
        payload.put("text", secret).put("imageBase64", "A".repeat(3 * 1024 * 1024))
        repeat(1000) { payload.put("secret-field-$it", secret) }
        val summary = DebugRedactor.rpcSummary("computerUse/execute", payload)
        assertTrue(summary.length <= 1200)
        assertTrue(summary.contains("…"))
        assertFalse(summary.contains(secret))
        assertFalse(summary.contains("secret-field"))
        val image = JSONObject().put("imageBase64", "A".repeat(8192))
        assertTrue(DebugRedactor.rpcSummary("screenshot", image).contains("chars=8192"))
    }

    @Test fun recordingRotationKeepsTenExportsAndTheScreenshot() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("recording-test").toFile()
        try {
            val recordings = (1..13).map { n ->
                java.io.File(dir, "rec-$n.mp4").apply {
                    createNewFile()
                    setLastModified(n * 1000L)
                }
            }
            val screenshot = java.io.File(dir, "shot.jpg").apply { createNewFile() }
            rotateRecordings(dir, recordings.last())
            assertEquals(recordings.takeLast(10), recordings.filter { it.exists() })
            assertTrue(screenshot.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun recordingCleansUpOnFailureAndDuringCancellation() = runBlocking {
        var cleaned = 0
        val failure = runCatching {
            withRecordingCleanup({ yield(); cleaned++ }) { error("copy failed") }
        }
        assertTrue(failure.isFailure)
        val started = CompletableDeferred<Unit>()
        val job = launch {
            withRecordingCleanup({ yield(); cleaned++ }) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        job.cancelAndJoin()
        assertEquals(2, cleaned)
    }

    @Test fun earlyEofDoesNotCloseBrowserSocketUntilFinalFrame() = runBlocking {
        java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
            java.net.Socket(server.inetAddress, server.localPort).use { browser ->
                browser.soTimeout = 2000
                val client = server.accept()
                val frames = kotlinx.coroutines.channels.Channel<ForwardFrame>(4)
                frames.send(ForwardFrame(0, byteArrayOf(65)))
                frames.send(ForwardFrame(2))
                val writer = launch(start = CoroutineStart.UNDISPATCHED) {
                    client.use { drainForwardFrames(frames, it.getOutputStream()) }
                }
                assertEquals(65, browser.getInputStream().read())
                assertFalse(client.isClosed)
                frames.send(ForwardFrame(1, byteArrayOf(66)))
                writer.join()
                assertEquals(66, browser.getInputStream().read())
                assertEquals(-1, browser.getInputStream().read())
                frames.close()
            }
        }
        Unit
    }

    @Test fun eofWaitsForLastSuccessfulSocketWrite() {
        val p = ForwardProgress()
        p.checkFrame(0, 3)
        p.advanced(3)
        p.finish(8)
        assertFalse(p.complete)
        assertThrows(IllegalArgumentException::class.java) { p.checkFrame(4, 4) }
        assertThrows(IllegalArgumentException::class.java) { p.checkFrame(3, 6) }
        p.checkFrame(3, 5)
        assertFalse(p.complete)
        p.advanced(5)
        assertTrue(p.complete)
    }
}
