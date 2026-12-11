package com.galiais.agent

import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationSnapshotCache
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ExecutionPlanOutput
import com.galiais.agent.engine.ExecutionPlanStore
import com.galiais.agent.engine.MessageImage
import com.galiais.agent.engine.MessageImageStore
import com.galiais.agent.engine.PlanStep
import com.galiais.agent.engine.SelfRevertSuppressionTracker
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.remapClaudeRetainedTimeline
import com.galiais.agent.ui.ChatTimelinePrepCache
import com.galiais.agent.ui.SendBlockReason
import com.galiais.agent.ui.computeComposerState
import com.galiais.agent.ui.countChatTimelineRows
import com.galiais.agent.ui.groupIntoTurnBlocks
import com.galiais.agent.ui.remapTraceChoicesForMigration
import java.io.File
import java.nio.file.Files
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationRevertRetryEditTest {

    @Test
    fun `codex self-revert tracker suppresses own event once and allows external revert`() {
        val tracker = SelfRevertSuppressionTracker(windowMs = 5_000L)
        tracker.mark("thread-1", nowMs = 1_000L)
        assertTrue(tracker.consumeIfSelfReverted("thread-1", nowMs = 1_200L))
        // 第二次外部回退通知必须放行以便重新加载
        assertFalse(tracker.consumeIfSelfReverted("thread-1", nowMs = 1_300L))

        // RPC 失败时立即回滚标记
        tracker.mark("thread-2", nowMs = 2_000L)
        tracker.clearOnFailure("thread-2", nowMs = 2_050L)
        assertFalse(tracker.consumeIfSelfReverted("thread-2", nowMs = 2_100L))

        // 超过时间窗口后自动失效
        tracker.mark("thread-3", nowMs = 3_000L)
        assertFalse(tracker.consumeIfSelfReverted("thread-3", nowMs = 9_000L))
    }

    @Test
    fun `claude retained timeline remaps paginated tail via uuidMap and legacy suffix fallback`() {
        val items = listOf(
            TimelineItem.UserMessage("old-u3", "第三轮"),
            TimelineItem.AgentMessage("a3", "第三轮回复"),
            TimelineItem.UserMessage("old-u4", "第四轮"),
            TimelineItem.AgentMessage("a4", "第四轮回复"),
        )
        val durations = mapOf("old-u3" to 1200L, "old-u4" to 2400L)

        // 1. 分页场景下优先通过 uuidMap 精确 O(1) 重映射可见尾窗，不依赖前面未加载轮次
        val mapped = remapClaudeRetainedTimeline(
            retainedItems = items,
            retainedDurations = durations,
            uuidMap = mapOf("old-u3" to "new-u3", "old-u4" to "new-u4"),
            fallbackUserUuids = listOf("new-u1", "new-u2", "new-u3", "new-u4"),
        )
        assertEquals(
            listOf("new-u3", "new-u4"),
            mapped.items.filterIsInstance<TimelineItem.UserMessage>().map { it.id },
        )
        assertEquals(mapOf("new-u3" to 1200L, "new-u4" to 2400L), mapped.durations)
        assertEquals(mapOf("old-u3" to "new-u3", "old-u4" to "new-u4"), mapped.oldToNewUserId)

        // 2. 旧版运行时无 uuidMap 时，从末尾对齐可见窗口（避免把 new-u1/new-u2 错配给 old-u3/old-u4）
        val fallback = remapClaudeRetainedTimeline(
            retainedItems = items,
            retainedDurations = durations,
            uuidMap = emptyMap(),
            fallbackUserUuids = listOf("new-u1", "new-u2", "new-u3", "new-u4"),
        )
        assertEquals(
            listOf("new-u3", "new-u4"),
            fallback.items.filterIsInstance<TimelineItem.UserMessage>().map { it.id },
        )
    }

    @Test
    fun `message image store restores cached attachments and copies across remapped claude fork ids`() {
        val root = Files.createTempDirectory("msg-img-revert-test").toFile()
        try {
            val store = MessageImageStore(root)
            val oldKey = ConversationKey(EngineKind.CLAUDE, "old-session")
            val newKey = ConversationKey(EngineKind.CLAUDE, "forked-session")
            val payloadBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
            val b64 = Base64.getEncoder().encodeToString(payloadBytes)
            val original = TimelineItem.UserMessage(
                id = "old-u1",
                text = "看下这张图",
                imageCount = 1,
                images = listOf(MessageImage("data:image/png;base64,$b64", "image/png", "shot.png")),
            )

            val retained = store.retain(oldKey, original)
            assertTrue(retained.images.single().source.startsWith("attachment:"))

            // 1. 回退/重试/编辑重发可无损还原原始 ImageAttachment
            val restored = store.loadAttachments(oldKey, retained)
            assertEquals(0, restored.missingCount)
            assertEquals(1, restored.attachments.size)
            assertEquals("image/png", restored.attachments.single().mimeType)
            assertEquals("shot.png", restored.attachments.single().name)
            assertEquals(b64, restored.attachments.single().base64)

            // 2. Claude forkSession 重映射 UUID 后，图片清单同步迁移至 (newKey, new-u1)
            store.copyMappedConversationImages(oldKey, newKey, mapOf("old-u1" to "new-u1"))
            val afterFork = store.retain(newKey, TimelineItem.UserMessage("new-u1", "看下这张图", imageCount = 1))
            assertEquals(1, afterFork.images.size)
            val restoredAfterFork = store.loadAttachments(newKey, afterFork)
            assertEquals(0, restoredAfterFork.missingCount)
            assertEquals(b64, restoredAfterFork.attachments.single().base64)

            // 3. 本地未缓存远端图片时准确报告 missingCount
            val missingOnly = store.loadAttachments(oldKey, TimelineItem.UserMessage("remote-only", "无缓存图", imageCount = 2))
            assertTrue(missingOnly.attachments.isEmpty())
            assertEquals(2, missingOnly.missingCount)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `execution plan store preserves plans across remapped claude fork ids`() {
        val root = Files.createTempDirectory("exec-plan-revert-test").toFile()
        try {
            val store = ExecutionPlanStore(root)
            val oldKey = ConversationKey(EngineKind.CLAUDE, "s-old")
            val newKey = ConversationKey(EngineKind.CLAUDE, "s-new")
            val plan = ExecutionPlanOutput(listOf(PlanStep("优化回退性能", "completed")), "已落实")
            store.save(oldKey, TimelineItem.UserMessage("u-old", "请优化", executionPlan = plan))

            store.copyMappedPlans(oldKey, newKey, mapOf("u-old" to "u-new"))
            val restored = store.restore(newKey, TimelineItem.UserMessage("u-new", "请优化"))
            assertNotNull(restored.executionPlan)
            assertEquals("优化回退性能", restored.executionPlan!!.steps.single().step)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `snapshot cache delete clears persisted turns on revert to empty`() {
        val root = Files.createTempDirectory("snap-revert-test").toFile()
        try {
            val cache = ConversationSnapshotCache(root)
            val key = ConversationKey(EngineKind.CODEX, "t-1")
            val state = ConversationState(
                summary = ConversationSummary(key, "测试", "", "/workspace", 1L),
                items = listOf(TimelineItem.UserMessage("u1", "hello"), TimelineItem.AgentMessage("a1", "world")),
                loaded = true,
            )
            assertTrue(cache.save(key, state))
            assertNotNull(cache.load(key))

            cache.delete(key)
            assertNull(cache.load(key))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `timeline prep cache migrate provides instant O(1) hit on claude route switch`() {
        ChatTimelinePrepCache.clearForTests()
        val oldKey = ConversationKey(EngineKind.CLAUDE, "old-route")
        val newKey = ConversationKey(EngineKind.CLAUDE, "new-route")
        val retained = listOf(
            TimelineItem.UserMessage("new-u1", "第一轮"),
            TimelineItem.AgentMessage("a1", "第一轮回答"),
        )
        val durations = mapOf("new-u1" to 900L)

        ChatTimelinePrepCache.computeSyncAndCache(oldKey, retained, durations, running = false)
        assertNotNull(ChatTimelinePrepCache.peek(oldKey, retained, durations, running = false))

        ChatTimelinePrepCache.migrate(oldKey, newKey, retained, durations, running = false)
        assertNull(ChatTimelinePrepCache.peek(oldKey, retained, durations, running = false))
        val migrated = ChatTimelinePrepCache.peek(newKey, retained, durations, running = false)
        assertNotNull(migrated)
        assertEquals(1, migrated!!.size)
        assertEquals("new-u1", migrated.single().userMessage?.id)
        ChatTimelinePrepCache.clearForTests()
    }

    @Test
    fun `composer reverting state shows clear banner even with empty draft and row count supports image-only retry`() {
        val revertingEmpty = computeComposerState(reverting = true, submitting = true, hasText = false)
        assertEquals(SendBlockReason.REVERTING, revertingEmpty.blockReason)
        assertEquals("正在回退会话…", revertingEmpty.blockBannerText)

        val revertingWithDraft = computeComposerState(reverting = true, submitting = false, hasText = true)
        assertEquals("正在回退会话，草稿会保留", revertingWithDraft.blockBannerText)

        val submittingEmpty = computeComposerState(reverting = false, submitting = true, hasText = false)
        assertEquals(SendBlockReason.REVERTING, submittingEmpty.blockReason)
        assertEquals("正在提交消息…", submittingEmpty.blockBannerText)

        val imageOnlyTurn = listOf(
            TimelineItem.UserMessage("u-img", "", imageCount = 1),
            TimelineItem.Notice("err-1", "API Error: 502", error = true),
        )
        val blocks = groupIntoTurnBlocks(imageOnlyTurn, emptyMap(), running = false)
        val rows = countChatTimelineRows(
            turnBlocks = blocks,
            showAllLoadedCap = false,
            isEmptyConversation = false,
            showLivePlan = false,
            expandByDefault = false,
            canEditResend = false,
            canRegenerate = true,
        )
        // user_msg (1) + notice (1) + turn_footer for image-only retry (1) = 3
        assertEquals(3, rows)
    }

    @Test
    fun `migrated chat handoff remaps trace choices and consumes once for zero-flash reveal`() {
        ChatTimelinePrepCache.clearForTests()
        val newKey = ConversationKey(EngineKind.CLAUDE, "forked-reveal-route")
        val oldTraces = mapOf("old-u1" to true, "old-u2" to false, "unmapped" to true)
        val idMap = mapOf("old-u1" to "new-u1", "old-u2" to "new-u2")

        assertEquals(
            mapOf("new-u1" to true, "new-u2" to false, "unmapped" to true),
            remapTraceChoicesForMigration(oldTraces, idMap),
        )

        ChatTimelinePrepCache.recordMigratedHandoff(newKey, oldTraces, idMap)
        val first = ChatTimelinePrepCache.consumeMigratedHandoff(newKey)
        assertNotNull(first)
        assertEquals(true, first!!.traceChoices["new-u1"])
        assertEquals(false, first.traceChoices["new-u2"])
        // 一次性消费，防止后续重新进入同一路由误用陈旧迁移状态
        assertNull(ChatTimelinePrepCache.consumeMigratedHandoff(newKey))
        ChatTimelinePrepCache.clearForTests()
    }

    @Test
    fun `watchdog script installs baseline dm before launch and avoids early dex2oat cpu storm`() {
        val candidates = listOf(
            File("runtime/self-update-watchdog.sh"),
            File("../runtime/self-update-watchdog.sh"),
        )
        val scriptFile = candidates.firstOrNull { it.isFile }
        assertNotNull("Expected runtime/self-update-watchdog.sh", scriptFile)
        val script = scriptFile!!.readText(Charsets.UTF_8)
        assertTrue("watchdog should support multi-file pm install with base.dm", script.contains("pm_install_with_optional_dm"))
        assertTrue("watchdog should write base.dm during install session", script.contains("base.dm"))
        assertFalse("watchdog must not trigger dex2oat 2s after launch while user enters chat", script.contains("sleep 2\n                    cmd package compile"))
    }
}
