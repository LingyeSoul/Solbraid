package com.galiais.agent

import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.DraftAttachmentStore
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.FileDiff
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.PlanStep
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.ExecutionPlanOutput
import com.galiais.agent.engine.mobile.buildBaselineDexMetadata
import com.galiais.agent.ui.ChatTimelinePrepCache
import com.galiais.agent.ui.CodePalettes
import com.galiais.agent.ui.SyntaxHighlight
import com.galiais.agent.ui.countChatTimelineRows
import com.galiais.agent.ui.groupIntoTurnBlocks
import com.galiais.agent.ui.peekParsedMarkdownCache
import com.galiais.agent.ui.shouldMountChatTimeline
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class ChatEntryPerfTest {

    @After
    fun tearDown() {
        ChatTimelinePrepCache.clearForTests()
    }

    @Test
    fun shouldComputeSyncRejectsSingleHugeReplyAndLargeDiffs() {
        val tiny = listOf(
            TimelineItem.UserMessage(id = "u1", text = "你好"),
            TimelineItem.AgentMessage(id = "a1", text = "你好，请问需要什么帮助？", streaming = false),
        )
        assertTrue(ChatTimelinePrepCache.shouldComputeSync(tiny))

        // 超过条目数阈值
        val manySmall = (1..18).map { TimelineItem.UserMessage(id = "u$it", text = "hi") }
        assertFalse(ChatTimelinePrepCache.shouldComputeSync(manySmall))

        // 仅 2 条但包含超长回复（此前 <=320 阈值会被绕过并阻塞首帧）
        val singleHugeReply = listOf(
            TimelineItem.UserMessage(id = "u1", text = "总结重构方案"),
            TimelineItem.AgentMessage(id = "a1", text = "长文段内容。".repeat(600), streaming = false),
        )
        assertFalse(ChatTimelinePrepCache.shouldComputeSync(singleHugeReply))

        // 仅 2 条但包含大 Diff
        val singleBigDiff = listOf(
            TimelineItem.UserMessage(id = "u1", text = "应用补丁"),
            TimelineItem.FileEdit(
                id = "e1",
                changes = listOf(FileDiff("App.kt", "update", "+val line = 1\n".repeat(250))),
                status = ItemStatus.COMPLETED,
            ),
        )
        assertFalse(ChatTimelinePrepCache.shouldComputeSync(singleBigDiff))
    }

    @Test
    fun prepCacheReusesImmutableBlocksAndPrewarmsOnlyTailTurns() = runBlocking {
        val key = ConversationKey(EngineKind.of("antigravity"), "perf-test-session")
        val oldMd = "很早之前的第一轮历史回复，带唯一标识 OLD_TURN_UNIQUE_TOKEN_9911"
        val tailCode = "fun fastChatEntry(): Int = 120"
        val nestedCode = "val nested = listOf(1, 2, 3)"
        val diffCode = "@@ -1 +1 @@\n-old\n+new"
        val tailMd = listOf(
            "最新一轮尾屏回复 TAIL_TURN_UNIQUE_TOKEN_8822",
            "",
            "```kotlin",
            tailCode,
            "```",
            "",
            "- 列表内嵌代码块：",
            "  ```kotlin",
            "  $nestedCode",
            "  ```",
            "",
            "```diff",
            diffCode,
            "```",
        ).joinToString("\n")

        val items = listOf(
            TimelineItem.UserMessage(id = "u1", text = "第一轮问题"),
            TimelineItem.AgentMessage(id = "a1", text = oldMd, streaming = false),
            TimelineItem.UserMessage(id = "u2", text = "第二轮问题"),
            TimelineItem.AgentMessage(id = "a2", text = "第二轮回复", streaming = false),
            TimelineItem.UserMessage(id = "u3", text = "第三轮问题"),
            TimelineItem.AgentMessage(id = "a3", text = tailMd, streaming = false),
        )
        val palette = CodePalettes.githubDark

        val prepared = ChatTimelinePrepCache.prepare(
            key = key,
            slice = items,
            turnDurations = emptyMap(),
            running = false,
            renderMath = true,
            codePalette = palette,
        )
        assertEquals(3, prepared.size)

        // 热重进 O(1) 直接命中同一不可变列表引用
        val hotHit = ChatTimelinePrepCache.peek(key, items, emptyMap(), running = false)
        assertSame(prepared, hotHit)

        // 尾屏回复 AST 与顶层/嵌套围栏代码高亮均已预热进进程级缓存；diff 块走 DiffView 不浪费高亮预算；屏外首轮不浪费预热预算
        assertNotNull(peekParsedMarkdownCache(tailMd, renderMath = true))
        assertNotNull(SyntaxHighlight.peekCached(tailCode, "kotlin", palette))
        assertNotNull(SyntaxHighlight.peekCached(nestedCode, "kotlin", palette))
        assertNull(SyntaxHighlight.peekCached(diffCode, "diff", palette))
        assertNull(peekParsedMarkdownCache(oldMd, renderMath = true))
    }

    @Test
    fun countChatTimelineRowsMatchesAllTurnBlockStructures() {
        // 空会话仅包含 empty-welcome，conversation-end 位于索引 1
        assertEquals(
            1,
            countChatTimelineRows(
                turnBlocks = emptyList(),
                showAllLoadedCap = false,
                isEmptyConversation = true,
                showLivePlan = false,
                expandByDefault = false,
            ),
        )

        val longText = buildString {
            repeat(60) { idx ->
                append("第 $idx 段详细说明：用于测试超长回答的虚拟化切片在尾行索引计算中的精确一致性。\n\n")
            }
        }
        val items = listOf(
            TimelineItem.UserMessage(
                id = "u1",
                text = "第一轮任务",
                executionPlan = ExecutionPlanOutput(
                    steps = listOf(PlanStep("步骤 1", "completed")),
                    explanation = "计划说明",
                ),
            ),
            TimelineItem.Reasoning(id = "r1", text = "思考过程", streaming = false),
            TimelineItem.CommandRun(id = "c1", command = "echo ok", cwd = null, output = "ok", exitCode = 0, status = ItemStatus.COMPLETED),
            TimelineItem.FileEdit(
                id = "f1",
                changes = listOf(FileDiff("Main.kt", "update", "+val x = 1")),
                status = ItemStatus.COMPLETED,
            ),
            TimelineItem.Plan(id = "p1", text = "详细方案", status = ItemStatus.COMPLETED, streaming = false),
            TimelineItem.InteractionReceipt(id = "rc1", kind = "question", title = "已提交", entries = listOf("项" to "值")),
            TimelineItem.AgentMessage(id = "a1", text = longText, streaming = false),
            TimelineItem.Notice(id = "n1", text = "注意错误", error = true),
        )
        val blocks = groupIntoTurnBlocks(items, emptyMap(), running = false)
        assertEquals(1, blocks.size)
        val chunksCount = blocks[0].finalMessageChunks.size
        assertTrue("Long reply should split into multiple chunks", chunksCount >= 2)

        // 折叠 trace：history_cap(1) + user(1) + traceHeader(1) + execPlan(1) + receipt(1) + plan(1) + chunks + notice(1) + editedFiles(1) + footer(1)
        val collapsedIdx = countChatTimelineRows(
            turnBlocks = blocks,
            showAllLoadedCap = true,
            isEmptyConversation = false,
            showLivePlan = false,
            expandByDefault = false,
        )
        assertEquals(1 + 1 + 1 + 1 + 1 + 1 + chunksCount + 1 + 1 + 1, collapsedIdx)

        // 展开 trace 时多出 traceItems.size 行；showLivePlan=true 时末轮隐藏归档 execPlan (-1)
        val expandedWithLivePlanIdx = countChatTimelineRows(
            turnBlocks = blocks,
            showAllLoadedCap = false,
            isEmptyConversation = false,
            showLivePlan = true,
            expandByDefault = true,
        )
        assertEquals(
            1 + 1 + blocks[0].traceItems.size + 1 + 1 + chunksCount + 1 + 1 + 1,
            expandedWithLivePlanIdx,
        )
    }

    @Test
    fun draftAttachmentStorePeekCachedHitsInMemoryWithoutDiskIo() {
        val dir = Files.createTempDirectory("solbraid-draft-peek-").toFile()
        try {
            val store = DraftAttachmentStore(dir)
            val route = "antigravity/peek-test-route"
            assertNull(store.peekCached(route, persistenceEnabled = true))

            val saved = store.setPersistenceEnabled(route, enabled = true)
            val hit = store.peekCached(route, persistenceEnabled = true)
            assertNotNull(hit)
            assertEquals(saved.revision, hit?.revision)
            assertEquals(saved.attachments, hit?.attachments)

            // 持久化开关状态不一致时不得误命中
            assertNull(store.peekCached(route, persistenceEnabled = false))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun shouldMountChatTimelineDefersColdEntryDuringTransitionAndMountsWarmOrMigratedImmediately() {
        // 冷进入（重启后首次点进会话）在 260ms 推入转场进行中必须暂缓挂载 LazyColumn，避免转场期主线程卡顿
        assertFalse(
            shouldMountChatTimeline(
                alreadyMounted = false,
                hasReadyTimeline = true,
                wasWarmLoadedOnEntry = false,
                isMigratedRoute = false,
                navTransitionSettled = false,
                transitionFallbackElapsed = false,
            ),
        )
        // 转场落稳或安全兜底超时后立即挂载
        assertTrue(
            shouldMountChatTimeline(
                alreadyMounted = false,
                hasReadyTimeline = true,
                wasWarmLoadedOnEntry = false,
                isMigratedRoute = false,
                navTransitionSettled = true,
                transitionFallbackElapsed = false,
            ),
        )
        assertTrue(
            shouldMountChatTimeline(
                alreadyMounted = false,
                hasReadyTimeline = true,
                wasWarmLoadedOnEntry = false,
                isMigratedRoute = false,
                navTransitionSettled = false,
                transitionFallbackElapsed = true,
            ),
        )
        // 热重进（loaded && O(1) 缓存命中）与 Claude 分支迁移路由必须在首帧立刻挂载，零白屏延迟
        assertTrue(
            shouldMountChatTimeline(
                alreadyMounted = false,
                hasReadyTimeline = true,
                wasWarmLoadedOnEntry = true,
                isMigratedRoute = false,
                navTransitionSettled = false,
                transitionFallbackElapsed = false,
            ),
        )
        assertTrue(
            shouldMountChatTimeline(
                alreadyMounted = false,
                hasReadyTimeline = true,
                wasWarmLoadedOnEntry = false,
                isMigratedRoute = true,
                navTransitionSettled = false,
                transitionFallbackElapsed = false,
            ),
        )
        // 已挂载后绝不反向卸载
        assertTrue(
            shouldMountChatTimeline(
                alreadyMounted = true,
                hasReadyTimeline = false,
                wasWarmLoadedOnEntry = false,
                isMigratedRoute = false,
                navTransitionSettled = false,
                transitionFallbackElapsed = false,
            ),
        )
    }

    @Test
    fun buildBaselineDexMetadataExtractsStoredPrimaryProfFromApk() {
        val dir = Files.createTempDirectory("solbraid-dm-test-").toFile()
        try {
            val fakeApk = File(dir, "candidate.apk")
            val profData = byteArrayOf(0x70, 0x72, 0x6f, 0x00, 1, 2, 3, 4)
            val profmData = byteArrayOf(0x70, 0x72, 0x6d, 0x00, 5, 6)
            ZipOutputStream(FileOutputStream(fakeApk)).use { zos ->
                zos.putNextEntry(ZipEntry("assets/dexopt/baseline.prof"))
                zos.write(profData)
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("assets/dexopt/baseline.profm"))
                zos.write(profmData)
                zos.closeEntry()
            }
            val dmFile = File(dir, "candidate.dm")
            assertTrue(buildBaselineDexMetadata(fakeApk, dmFile))
            assertTrue(dmFile.isFile)
            ZipFile(dmFile).use { zip ->
                val p = zip.getEntry("primary.prof")
                val pm = zip.getEntry("primary.profm")
                assertNotNull(p)
                assertNotNull(pm)
                assertEquals(ZipEntry.STORED, p!!.method)
                assertEquals(ZipEntry.STORED, pm!!.method)
                assertTrue(zip.getInputStream(p).readBytes().contentEquals(profData))
                assertTrue(zip.getInputStream(pm).readBytes().contentEquals(profmData))
            }

            // 缺少 baseline.prof 的旧包安全返回 false，不写入空 .dm
            val plainApk = File(dir, "plain.apk")
            ZipOutputStream(FileOutputStream(plainApk)).use { zos ->
                zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zos.write(byteArrayOf(1, 2, 3))
                zos.closeEntry()
            }
            val missingDm = File(dir, "plain.dm")
            assertFalse(buildBaselineDexMetadata(plainApk, missingDm))
            assertFalse(missingDm.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
