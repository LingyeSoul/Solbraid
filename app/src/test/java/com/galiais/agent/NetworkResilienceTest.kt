package com.galiais.agent

import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.NETWORK_CONTINUATION_PROMPT
import com.galiais.agent.engine.NetworkRecoveryGate
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.collectClaudeRetractedMessageUuids
import com.galiais.agent.engine.computeAgentRetryDelayMs
import com.galiais.agent.engine.deduplicateTurnReasoningAndReplies
import com.galiais.agent.engine.discardUncommittedTurnStepItems
import com.galiais.agent.engine.evictClaudeAbandonedStreamBlocks
import com.galiais.agent.engine.formatAgentNetworkReason
import com.galiais.agent.engine.formatClaudeApiRetryFocus
import com.galiais.agent.engine.formatCodexStreamRetryFocus
import com.galiais.agent.engine.isClaudeApiErrorMessage
import com.galiais.agent.engine.isRetryableAgentNetworkError
import com.galiais.agent.engine.isSyntheticNetworkContinuationPrompt
import com.galiais.agent.engine.isTransientNetworkStatusFocus
import com.galiais.agent.engine.needsNetworkRecoveryWait
import com.galiais.agent.engine.stripDuplicateErrorAgentMessages
import com.galiais.agent.ui.hasBackgroundableClaudeForegroundTask
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class NetworkResilienceTest {

    @Test
    fun classifiesRetryableNetworkAndStreamErrors() {
        val retryableSamples = listOf(
            "stream reading error: unexpected EOF",
            "http2: client connection lost",
            "received GOAWAY frame ENHANCE_YOUR_CALM",
            "RST_STREAM: INTERNAL_ERROR",
            "UND_ERR_SOCKET: other side closed",
            "ERR_STREAM_PREMATURE_CLOSE",
            "read ECONNRESET",
            "connect ETIMEDOUT 104.18.1.1:443",
            "write udp 198.18.0.1->1.1.1.1:53: operation not permitted (EPERM)",
            "connect: network is unreachable",
            "TLS handshake timeout",
            "HTTP 429 Too Many Requests",
            "502 Bad Gateway",
            "503 Service Unavailable",
            "504 Gateway Timeout",
            "529 overloaded_error",
            "stream disconnected before completion",
            "网络连接已断开，请重试",
        )
        for (sample in retryableSamples) {
            assertTrue("Expected retryable: $sample", isRetryableAgentNetworkError(sample))
        }
    }

    @Test
    fun rejectsNonRetryableAuthQuotaContextAndUserCancelErrors() {
        val nonRetryableSamples = listOf(
            null,
            "",
            "   ",
            "HTTP 401 Unauthorized: invalid_api_key",
            "403 Forbidden: permission_denied",
            "400 Bad Request: invalid_request_error",
            "404 model_not_found",
            "insufficient_quota: please check billing",
            "credit balance is too low",
            "context_length_exceeded: maximum context length",
            "prompt is too long",
            "turn interrupted by user",
            "aborted by user",
            "cancelled by user",
            "SyntaxError: unexpected token",
        )
        for (sample in nonRetryableSamples) {
            assertFalse("Expected non-retryable: $sample", isRetryableAgentNetworkError(sample))
        }
    }

    @Test
    fun identifiesErrorsRequiringNetworkRecoveryWait() {
        assertTrue(needsNetworkRecoveryWait("write: operation not permitted (EPERM)"))
        assertTrue(needsNetworkRecoveryWait("connect: network is unreachable"))
        assertTrue(needsNetworkRecoveryWait("no route to host"))
        assertTrue(needsNetworkRecoveryWait("getaddrinfo ENOTFOUND api.openai.com"))
        assertTrue(needsNetworkRecoveryWait("Temporary failure in name resolution"))
        assertFalse(needsNetworkRecoveryWait("stream reading error: unexpected EOF"))
        assertFalse(needsNetworkRecoveryWait("503 Service Unavailable"))
        assertFalse(needsNetworkRecoveryWait("HTTP 429 Too Many Requests"))
    }

    @Test
    fun formatsReadableNetworkReasonsAndProgressiveBackoff() {
        assertEquals("HTTP/2 流式连接中断", formatAgentNetworkReason("http2: received GOAWAY"))
        assertEquals("流式连接意外断开", formatAgentNetworkReason("stream reading error: unexpected EOF"))
        assertEquals("上游模型服务暂时过载", formatAgentNetworkReason("HTTP 529 overloaded"))
        assertEquals("上游服务触发限流", formatAgentNetworkReason("429 Too Many Requests"))
        assertEquals("网络请求超时", formatAgentNetworkReason("ETIMEDOUT"))

        assertEquals(2_500L, computeAgentRetryDelayMs(0))
        assertEquals(5_000L, computeAgentRetryDelayMs(1))
        assertEquals(10_000L, computeAgentRetryDelayMs(2))
        assertEquals(10_000L, computeAgentRetryDelayMs(5))
    }

    @Test
    fun identifiesTransientNetworkFocusStringsWithoutClearingNormalTaskFocus() {
        val transientSamples = listOf(
            "网络波动（流式连接意外断开），Antigravity 正在重试（第 4 次）…",
            "流式连接意外断开，切换至 HTTP/1.1 兼容模式重建连接（第 1/5 次）…",
            "网络连接被对端重置，Codex 正在自动重试…",
            "后台网络受限，等待锁屏解除或网络恢复后自动重连（第 2/5 次）…",
            "正在重连 Claude Code 并继续任务（第 1/3 次）…",
        )
        for (sample in transientSamples) {
            assertTrue("Expected transient network focus: $sample", isTransientNetworkStatusFocus(sample))
        }
        val normalSamples = listOf(
            null,
            "",
            "   ",
            "正在编译调试包",
            "运行全量编译与单元测试验证",
            "Analyzing codebase",
        )
        for (sample in normalSamples) {
            assertFalse("Expected normal focus preserved: $sample", isTransientNetworkStatusFocus(sample))
        }
    }

    @Test
    fun recoveryGateWakesImmediatelyWhenNetworkReturns() = runBlocking {
        val online = AtomicBoolean(false)
        val started = System.currentTimeMillis()
        val waiter = async {
            NetworkRecoveryGate.awaitRecovery(
                context = null,
                minDelayMs = 2_000L,
                maxWaitMs = 15_000L,
                pollIntervalMs = 5_000L,
                settleDelayMs = 20L,
                isCancelled = { false },
                hasNetwork = { online.get() },
            )
        }
        delay(80L)
        online.set(true)
        NetworkRecoveryGate.notifyRecovered()
        val ok = waiter.await()
        val elapsed = System.currentTimeMillis() - started
        assertTrue("Gate should return true once network recovers", ok)
        assertTrue("Gate should wake quickly on notifyRecovered() instead of waiting full poll interval (elapsed=${elapsed}ms)", elapsed < 2_500L)
    }

    @Test
    fun recoveryGateWakesEarlyDuringOnlineBackoffAndRespectsCancel() = runBlocking {
        // 1. 取消时立刻返回 false
        val cancelledResult = NetworkRecoveryGate.awaitRecovery(
            context = null,
            minDelayMs = 5_000L,
            maxWaitMs = 10_000L,
            settleDelayMs = 0L,
            isCancelled = { true },
            hasNetwork = { false },
        )
        assertFalse(cancelledResult)

        // 2. 在线退避期间收到网络恢复事件应提前唤醒
        val started = System.currentTimeMillis()
        val waiter = async {
            NetworkRecoveryGate.awaitRecovery(
                context = null,
                minDelayMs = 8_000L,
                maxWaitMs = 15_000L,
                settleDelayMs = 10L,
                isCancelled = { false },
                hasNetwork = { true },
            )
        }
        delay(80L)
        NetworkRecoveryGate.notifyRecovered()
        val ok = waiter.await()
        val elapsed = System.currentTimeMillis() - started
        assertTrue(ok)
        assertTrue("Online backoff should wake early on notifyRecovered() (elapsed=${elapsed}ms)", elapsed < 3_000L)
    }

    @Test
    fun discardsUncommittedStepThoughtsAndMessagesAfterLastToolWhilePreservingCommittedSteps() {
        val prevTurnUser = TimelineItem.UserMessage("u-0", "上一轮问题")
        val prevTurnReply = TimelineItem.AgentMessage("a-0", "上一轮回答", streaming = false)
        val curUser = TimelineItem.UserMessage("u-1", "对主题与外观重审查，更合理完美的设计")
        val committedThought = TimelineItem.Reasoning("t-1", "Auditing theme files first", streaming = false, completedAtMs = 100L)
        val committedMsg = TimelineItem.AgentMessage("a-1", "已完成色彩引擎升级，接下来优化基础组件。", streaming = false)
        val committedEdit = TimelineItem.FileEdit("edit-1", emptyList(), ItemStatus.COMPLETED)
        // Step 2: thought already closed by agent_thought_complete/agent_message_chunk before stream EOF
        val abortedStepThought = TimelineItem.Reasoning("t-2-attempt1", "Targeting Step 2 component styling", streaming = false, completedAtMs = 200L)
        val abortedStepMsg = TimelineItem.AgentMessage("a-2-attempt1", "正在修改 Components.kt…", streaming = false)

        val timeline = listOf(
            prevTurnUser,
            prevTurnReply,
            curUser,
            committedThought,
            committedMsg,
            committedEdit,
            abortedStepThought,
            abortedStepMsg,
        )
        val rolledBack = discardUncommittedTurnStepItems(timeline, discardThought = true, discardMessage = true)
        assertEquals(
            listOf(prevTurnUser, prevTurnReply, curUser, committedThought, committedMsg, committedEdit),
            rolledBack,
        )

        // When no tools have run yet in the current turn, rolls back to the current user message
        val noToolTimeline = listOf(prevTurnUser, prevTurnReply, curUser, abortedStepThought, abortedStepMsg)
        val rolledBackNoTool = discardUncommittedTurnStepItems(noToolTimeline, discardThought = true, discardMessage = true)
        assertEquals(listOf(prevTurnUser, prevTurnReply, curUser), rolledBackNoTool)
    }

    @Test
    fun deduplicatesReasoningAndPreservesDistinctRepliesAcrossReconnects() {
        val curUser = TimelineItem.UserMessage("u-1", "继续")
        val r1 = TimelineItem.Reasoning("r-1", "Inspecting CrispCard border tokens", streaming = false)
        val m1 = TimelineItem.AgentMessage("m-1", "已完成色彩引擎、画布纹理与原型级随机混搭升级，接下来优化全站基础 UI 组件。", streaming = false)
        val tool1 = TimelineItem.ToolCall("tool-1", "Read", "{}", "ok", ItemStatus.COMPLETED)
        val r1Dup = TimelineItem.Reasoning("r-2", "Inspecting   CrispCard\nborder tokens", streaming = false)
        val m1ExactDup = TimelineItem.AgentMessage("m-2", "已完成色彩引擎、画布纹理与原型级随机混搭升级，接下来优化全站基础 UI 组件。", streaming = false)
        val m2WithRepeatedPrefix = TimelineItem.AgentMessage(
            "m-3",
            "已完成色彩引擎、画布纹理与原型级随机混搭升级，接下来优化全站基础 UI 组件。\n\n全部基础组件与底栏磨砂改造均已验证通过。",
            streaming = false,
        )

        val deduped = deduplicateTurnReasoningAndReplies(
            listOf(curUser, r1, m1, tool1, r1Dup, m1ExactDup, m2WithRepeatedPrefix),
        )
        assertEquals(6, deduped.size)
        assertEquals("r-1", deduped[1].id)
        assertEquals("m-1", deduped[2].id)
        assertEquals("tool-1", deduped[3].id)
        assertEquals(m1ExactDup, deduped[4])
        assertEquals(m2WithRepeatedPrefix, deduped[5])
    }

    @Test
    fun detectsSyntheticNetworkContinuationPrompts() {
        assertTrue(isSyntheticNetworkContinuationPrompt(NETWORK_CONTINUATION_PROMPT))
        assertTrue(isSyntheticNetworkContinuationPrompt("上一轮请求在流式传输或生成大工具调用时连接中断（unexpected EOF）。请直接从中断处继续完成上一条用户请求"))
        assertFalse(isSyntheticNetworkContinuationPrompt("继续完成上一条请求"))
        assertFalse(isSyntheticNetworkContinuationPrompt(null))
    }

    @Test
    fun discardsUncommittedStreamingToolCardWithoutBlockingPrecedingThoughtRollback() {
        val u1 = TimelineItem.UserMessage("u-1", "修复接口")
        val committedThought = TimelineItem.Reasoning("msg0:0", "Step 1 reading files", streaming = false)
        val committedTool = TimelineItem.ToolCall("toolu_done", "Read", "{}", "ok", ItemStatus.COMPLETED)
        val abortedThought = TimelineItem.Reasoning("msg1:0", "Step 2 planning edit", streaming = false)
        val abortedMsg = TimelineItem.AgentMessage("msg1:1", "接下来修改代码…", streaming = false)
        val streamingUncommittedTool = TimelineItem.ToolCall("toolu_streaming", "Edit", "", null, ItemStatus.RUNNING)

        val rolledBack = discardUncommittedTurnStepItems(
            items = listOf(u1, committedThought, committedTool, abortedThought, abortedMsg, streamingUncommittedTool),
            discardThought = true,
            discardMessage = true,
            uncommittedItemIds = setOf("toolu_streaming"),
        )
        assertEquals(listOf(u1, committedThought, committedTool), rolledBack)
    }

    @Test
    fun deduplicatesAllTurnsInHistoryAndSupersedesTruncatedReasoningPrefixWithinSameStep() {
        val u1 = TimelineItem.UserMessage("u-1", "第一轮")
        val truncatedThought = TimelineItem.Reasoning(
            "t-1a",
            "Inspecting theme contrast tokens and surface container hierarchy before editing",
            streaming = false,
        )
        val fullRetryThought = TimelineItem.Reasoning(
            "t-1b",
            "Inspecting theme contrast tokens and surface container hierarchy before editing components and bottom dock styling cleanly.",
            streaming = false,
        )
        val a1 = TimelineItem.AgentMessage("a-1", "第一轮已完成色彩引擎与对比度修复。", streaming = false)
        val a1Dup = TimelineItem.AgentMessage("a-1-dup", "第一轮已完成色彩引擎与对比度修复。", streaming = false)
        val u2 = TimelineItem.UserMessage("u-2", "第二轮")
        val t2a = TimelineItem.Reasoning("t-2a", "Verifying step 2 tool execution flow carefully", streaming = false)
        val tool2 = TimelineItem.ToolCall("tool-2", "Bash", "{}", "ok", ItemStatus.COMPLETED)
        val t2bAcrossTool = TimelineItem.Reasoning(
            "t-2b",
            "Verifying step 2 tool execution flow carefully and continuing to step 3 verification.",
            streaming = false,
        )

        val allDeduped = deduplicateTurnReasoningAndReplies(
            listOf(u1, truncatedThought, fullRetryThought, a1, a1Dup, u2, t2a, tool2, t2bAcrossTool),
            allTurns = true,
        )
        // 不同消息 ID 的回复即使文本相同也必须保留，工具边界后的思考仍是独立步骤。
        assertEquals(listOf(u1, fullRetryThought, a1, a1Dup, u2, t2a, tool2, t2bAcrossTool), allDeduped)
    }

    @Test
    fun claudeNativeAbandonedBlocksApiRetryAndRetractionWorkAccurately() {
        val u1 = TimelineItem.UserMessage("u-1", "重构")
        val b0 = TimelineItem.Reasoning("msg_abc:0", "Thinking about refactor", streaming = false)
        val b1 = TimelineItem.AgentMessage("msg_abc:1", "准备重构", streaming = false)
        val b2Tool = TimelineItem.ToolCall("toolu_99", "Edit", "", null, ItemStatus.RUNNING)
        val toolMap = mapOf(2 to "toolu_99")

        // Partial eviction from block index 1 keeps thinking block 0 and drops block 1 + streaming tool block 2
        val partial = evictClaudeAbandonedStreamBlocks(listOf(u1, b0, b1, b2Tool), "msg_abc", 1, toolMap)
        assertEquals(listOf(u1, b0), partial)

        // Full eviction from block index 0 drops entire response
        val full = evictClaudeAbandonedStreamBlocks(listOf(u1, b0, b1, b2Tool), "msg_abc", 0, toolMap)
        assertEquals(listOf(u1), full)

        // api_retry formatting
        val retryJson = JSONObject()
            .put("type", "system")
            .put("subtype", "api_retry")
            .put("attempt", 2)
            .put("max_retries", 5)
            .put("retry_delay_ms", 4000L)
            .put("error_status", 429)
            .put("error", "rate_limit")
        val focus = formatClaudeApiRetryFocus(retryJson)
        assertTrue(focus.contains("限流"))
        assertTrue(focus.contains("第 2/5 次"))
        assertTrue(focus.contains("4秒后"))

        val noRespFocus = formatClaudeApiRetryFocus(
            JSONObject()
                .put("attempt", 1)
                .put("max_retries", 1)
                .put("no_response", JSONObject().put("waited_ms", 30000)),
        )
        assertTrue(noRespFocus.contains("首字节超时"))

        // Retracted UUID collection across supersedes / model_refusal_fallback / tombstone
        val retracted = collectClaudeRetractedMessageUuids(
            listOf(
                JSONObject().put("type", "assistant").put("supersedes", JSONArray().put("uuid-old-1")),
                JSONObject()
                    .put("type", "system")
                    .put("subtype", "model_refusal_fallback")
                    .put("retracted_message_uuids", JSONArray().put("uuid-old-2").put("uuid-tool-res-3")),
                JSONObject().put("type", "tombstone").put("message", JSONObject().put("uuid", "uuid-tomb-4")),
            ),
        )
        assertEquals(setOf("uuid-old-1", "uuid-old-2", "uuid-tool-res-3", "uuid-tomb-4"), retracted)
    }

    @Test
    fun codexNativeStreamRetryFocusPreservesReconnectProgressAndTransportFallback() {
        val progress = formatCodexStreamRetryFocus("Reconnecting... 2/5 (unexpected EOF)")
        assertTrue(progress.contains("第 2/5 次"))
        assertTrue(progress.contains("流式连接意外断开"))

        val fallback = formatCodexStreamRetryFocus("Falling back from WebSockets to HTTPS transport. Reconnecting... 1/3")
        assertTrue(fallback.contains("HTTPS"))
        assertTrue(fallback.contains("第 1/3 次"))

        val netWait = formatCodexStreamRetryFocus("Reconnecting... waiting for network")
        assertTrue(netWait.contains("等待网络恢复"))
    }

    @Test
    fun claudeApiErrorDetectionAndDuplicateAgentMessageCleanupPreventDoubleOutput() {
        val fullError = "API Error: 502 (request id: 202612091308308561007348268d9d6SkNNKaAF). " +
            "This is a server-side issue, usually temporary — try again in a moment. " +
            "If it persists, check your inference gateway (127.0.0.1:44465)."
        assertTrue("Sample error must exceed old 200-char truncation cap", fullError.length > 200)

        // isApiErrorMessage=true 或合成 API Error 均识别为错误消息，避免再生成普通助手文本气泡
        assertTrue(
            isClaudeApiErrorMessage(
                JSONObject()
                    .put("type", "assistant")
                    .put("isApiErrorMessage", true)
                    .put("message", JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", fullError)))),
            ),
        )
        assertTrue(
            isClaudeApiErrorMessage(
                JSONObject()
                    .put("type", "assistant")
                    .put("message", JSONObject()
                        .put("model", "<synthetic>")
                        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", fullError)))),
            ),
        )
        assertFalse(
            isClaudeApiErrorMessage(
                JSONObject()
                    .put("type", "assistant")
                    .put("isApiErrorMessage", false)
                    .put("message", JSONObject()
                        .put("model", "claude-sonnet-4-6")
                        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "正常回复内容")))),
            ),
        )

        // 当前轮次中与失败 detail 重复的普通助手文本会被清理，仅保留后续红色 Notice；真实中途文本和历史轮次不受影响
        val prevUser = TimelineItem.UserMessage("u0", "上一轮")
        val prevReply = TimelineItem.AgentMessage("a0", fullError, streaming = false)
        val curUser = TimelineItem.UserMessage("u1", "继续细节打磨")
        val realPartial = TimelineItem.AgentMessage("a1", "先分析已有代码结构…", streaming = false)
        val dupErrorReply = TimelineItem.AgentMessage("a2", fullError, streaming = false)

        val cleaned = stripDuplicateErrorAgentMessages(listOf(prevUser, prevReply, curUser, realPartial, dupErrorReply), fullError)
        assertEquals(listOf(prevUser, prevReply, curUser, realPartial), cleaned)
    }

    @Test
    fun claudeBackgroundTaskShortcutOnlyAppearsWhenBlockingForegroundToolRuns() {
        val u1 = TimelineItem.UserMessage("u1", "帮我看一下代码")
        val thinking = TimelineItem.Reasoning("r1", "思考中", streaming = true)
        val readTool = TimelineItem.ToolCall("t1", "Read", "{}", null, ItemStatus.RUNNING)
        val runningBash = TimelineItem.CommandRun("c1", "npm test", null, "", null, ItemStatus.RUNNING)
        val doneBash = TimelineItem.CommandRun("c1", "npm test", null, "ok", 0, ItemStatus.COMPLETED)
        val runningAgent = TimelineItem.ToolCall("t2", "Agent", "{}", null, ItemStatus.RUNNING)

        // 纯思考 / 读文件 / 未运行 / 已结束的 Bash 都不应常驻「转入后台 (Ctrl+B)」
        assertFalse(hasBackgroundableClaudeForegroundTask(listOf(u1, thinking), running = true))
        assertFalse(hasBackgroundableClaudeForegroundTask(listOf(u1, readTool), running = true))
        assertFalse(hasBackgroundableClaudeForegroundTask(listOf(u1, doneBash), running = true))
        assertFalse(hasBackgroundableClaudeForegroundTask(listOf(u1, runningBash), running = false))
        // 历史轮次的遗留状态也不影响当前轮次
        assertFalse(hasBackgroundableClaudeForegroundTask(listOf(u1, runningBash, TimelineItem.UserMessage("u2", "下一轮")), running = true))

        // 只有当前轮次存在真正运行中的 Bash 或子代理任务时才显示
        assertTrue(hasBackgroundableClaudeForegroundTask(listOf(u1, runningBash), running = true))
        assertTrue(hasBackgroundableClaudeForegroundTask(listOf(u1, runningAgent), running = true))
    }
}
