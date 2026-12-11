package com.galiais.agent

import com.galiais.agent.engine.*
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AuditBatch4M2Test {
    private val key = ConversationKey(EngineKind.CLAUDE, "snapshot")
    private fun state(text: String) = ConversationState(
        ConversationSummary(key, "", "", null, 0L),
        items = listOf(TimelineItem.UserMessage("u", text)), model = text,
    )

    @Test fun snapshotRejectsDamagedBytesAndRecoversAfterPruning() {
        val dir = Files.createTempDirectory("m2-cache").toFile()
        try {
            val cache = ConversationSnapshotCache(dir, chunkSizeBytes = 32, maxCachedConversations = 1)
            val original = state("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
            assertTrue(cache.save(key, original))
            val slot = dir.listFiles()!!.single()
            val header = slot.resolve("header.json")
            val first = JSONObject(header.readText()).getLong("generation")
            assertTrue(cache.save(key, state("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")))
            val second = JSONObject(header.readText()).getLong("generation")
            assertTrue(second > first)
            assertFalse(slot.resolve("chunk-$first-0.bin").exists())
            val chunk = slot.listFiles()!!.first { it.extension == "bin" && it.readText().contains("bb") }
            val bytes = chunk.readBytes()
            val offset = bytes.indexOf('b'.code.toByte())
            assertTrue(offset >= 0)
            bytes[offset] = 'x'.code.toByte()
            chunk.writeBytes(bytes)
            assertNull(cache.load(key))
            assertTrue(cache.save(key, original))
            val last = slot.listFiles()!!.first { it.extension == "bin" }
            last.writeBytes(last.readBytes().dropLast(1).toByteArray())
            assertNull(cache.load(key))
            assertTrue(cache.save(key, original))
            header.setLastModified(1L)
            assertTrue(cache.save(key.copy(id = "other"), original))
            assertNull(cache.load(key))
            assertTrue(cache.save(key, original))
            assertEquals(original.items, cache.load(key)!!.items)
        } finally { dir.deleteRecursively() }
    }

    @Test fun concurrentCacheInstancesReadCompleteGenerations() {
        val root = Files.createTempDirectory("m2-generation").toFile()
        val pool = Executors.newFixedThreadPool(3)
        try {
            val jobs = (1..3).map { writer -> Callable {
                val cache = ConversationSnapshotCache(root, chunkSizeBytes = 64)
                repeat(12) { index ->
                    cache.save(key, state("$writer-$index".repeat(30)))
                    val snapshot = cache.load(key)!!
                    assertEquals(snapshot.model, (snapshot.items.single() as TimelineItem.UserMessage).text)
                }
            } }
            pool.invokeAll(jobs).forEach { it.get() }
        } finally {
            pool.shutdownNow()
            root.deleteRecursively()
        }
    }

    @Test fun userChunksSeparateLocalEchoFromRemoteMessages() {
        val stream = AcpUserStream("local", "hello")
        val rows = mutableMapOf("local" to TimelineItem.UserMessage("local", "hello", imageCount = 1))
        val emit = { id: String, text: String ->
            val row = rows[id] ?: TimelineItem.UserMessage(id, "")
            rows[id] = row.appendStreamingText(text) as TimelineItem.UserMessage
        }
        stream.append(null, "he", emit = emit)
        stream.append(null, "llo", emit = emit)
        stream.append("local", "hello", emit = emit)
        stream.append("server-echo", "hel", "local", emit)
        stream.append("server-echo", "lo", emit = emit)
        assertEquals(1, rows.size)
        assertEquals(TimelineItem.UserMessage("local", "hello", imageCount = 1), rows["local"])
        stream.append("remote", "hel", emit = emit)
        stream.append("remote", "lo", emit = emit)
        stream.boundary(emit)
        stream.append(null, "a", emit = emit)
        stream.append(null, "b", emit = emit)
        assertEquals(listOf("hello", "hello", "ab").sorted(), rows.values.map { it.text }.sorted())

        val ambiguous = AcpUserStream("local", "hello")
        ambiguous.append(null, "he", emit = emit)
        ambiguous.append(null, "y", emit = emit)
        assertTrue(rows.values.any { it.text == "hey" })
        val longer = AcpUserStream("local", "hello")
        longer.append(null, "hello", emit = emit)
        longer.append(null, " again", emit = emit)
        assertTrue(rows.values.any { it.text == "hello again" })
        val shorter = AcpUserStream("local", "hello")
        shorter.append(null, "he", emit = emit)
        shorter.boundary(emit)
        assertTrue(rows.values.any { it.text == "he" })
    }

    @Test fun stoppedClaudeTasksSettleCardsWithoutInventingExitCodes() {
        val command = TimelineItem.CommandRun("c", "sleep", null, "", null, ItemStatus.COMPLETED)
        val tool = TimelineItem.ToolCall("t", "Task", "", null, ItemStatus.RUNNING)
        for (raw in listOf("stopped", "cancelled", "canceled")) {
            val status = claudeTaskStatus(raw)
            val stopped = command.settleClaudeTask(status, null, 123L) as TimelineItem.CommandRun
            assertEquals(ItemStatus.DECLINED, stopped.status)
            assertNull(stopped.exitCode)
            assertEquals(123L, stopped.durationMs)
            assertEquals(ItemStatus.DECLINED, (tool.settleClaudeTask(status, null, null) as TimelineItem.ToolCall).status)
            assertEquals(stopped, stopped.settleClaudeTask(ItemStatus.COMPLETED, null, null))
        }
        val failed = command.settleClaudeTask(claudeTaskStatus("failed"), 17, null) as TimelineItem.CommandRun
        assertEquals(ItemStatus.FAILED, failed.status)
        assertEquals(17, failed.exitCode)
        assertNull((command.settleClaudeTask(claudeTaskStatus("completed"), null, null) as TimelineItem.CommandRun).exitCode)
    }

    @Test fun networkLossAtBackoffOrSettleBoundaryKeepsRetryWaiting() = runBlocking {
        for (initiallyOnline in listOf(true, false)) {
            var probes = 0
            val ready = NetworkRecoveryGate.awaitRecovery(
                minDelayMs = 1, maxWaitMs = 5000, pollIntervalMs = 1, settleDelayMs = 1,
                hasNetwork = {
                    probes++
                    when (probes) {
                        1 -> initiallyOnline
                        2 -> !initiallyOnline
                        3 -> false
                        else -> true
                    }
                },
            )
            assertTrue(ready)
            assertTrue(probes >= 5)
        }
        var probes = 0
        assertFalse(NetworkRecoveryGate.awaitRecovery(
            minDelayMs = 1, maxWaitMs = 20, pollIntervalMs = 1, settleDelayMs = 1,
            hasNetwork = { ++probes == 1 },
        ))
    }
}
