package com.galiais.agent

import com.galiais.agent.engine.ActiveDelegationInfo
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationParentKind
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.ui.NativeSubagentSource
import com.galiais.agent.ui.buildSessionAgentsDrawerSnapshot
import com.galiais.agent.ui.extractNativeSubagent
import com.galiais.agent.ui.isHorizontalDrawerDrag
import com.galiais.agent.ui.isNativeSubagentToolCall
import com.galiais.agent.ui.shouldOpenDrawerOnRelease
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatAgentsDrawerModelTest {

    private fun convState(
        key: ConversationKey,
        title: String = "会话",
        parent: ConversationKey? = null,
        running: Boolean = false,
        updatedAt: Long = 100L,
        items: List<TimelineItem> = emptyList(),
    ) = ConversationState(
        summary = ConversationSummary(
            key = key,
            title = title,
            preview = "",
            cwd = "/home/agent/workspace",
            updatedAt = updatedAt,
            running = running,
            parent = parent,
        ),
        loaded = true,
        running = running,
        items = items,
    )

    @Test
    fun extractsNativeSubagentsAcrossClaudeCodexAndAntigravityAndExcludesSolbraidDelegates() {
        val claudeTool = TimelineItem.ToolCall(
            id = "t1",
            name = "Agent",
            input = """{"description":"审查并发逻辑","subagent_type":"code-reviewer","prompt":"检查锁竞争"}""",
            result = """{"agentId":"agent_abc123"}""",
            status = ItemStatus.RUNNING,
        )
        val codexTool = TimelineItem.ToolCall(
            id = "t2",
            name = "子代理 spawn_agent",
            input = "分析数据库索引瓶颈",
            result = null,
            status = ItemStatus.RUNNING,
        )
        val agyTool = TimelineItem.ToolCall(
            id = "t3",
            name = "Run invoke_subagent",
            input = """{"Role":"Codebase Researcher","TypeName":"research","Prompt":"梳理网络重试链路"}""",
            result = """{"conversationId":"conv_999"}""",
            status = ItemStatus.COMPLETED,
        )
        val solbraidDelegate = TimelineItem.ToolCall(
            id = "t4",
            name = "mcp_galiais_delegate_to_agent",
            input = """{"task":"已由 Delegation 卡片展示"}""",
            result = null,
            status = ItemStatus.RUNNING,
        )
        val manageSubagent = TimelineItem.ToolCall(
            id = "t5",
            name = "manage_subagents",
            input = """{"Action":"list"}""",
            result = null,
            status = ItemStatus.COMPLETED,
        )

        val c = extractNativeSubagent(claudeTool)
        assertNotNull(c)
        assertEquals(NativeSubagentSource.CLAUDE, c!!.source)
        assertEquals("审查并发逻辑", c.title)
        assertEquals("code-reviewer", c.role)
        assertEquals("agent_abc123", c.agentHintId)

        val x = extractNativeSubagent(codexTool)
        assertNotNull(x)
        assertEquals(NativeSubagentSource.CODEX, x!!.source)
        assertEquals("spawn_agent", x.title)
        assertEquals("分析数据库索引瓶颈", x.summary)

        val a = extractNativeSubagent(agyTool)
        assertNotNull(a)
        assertEquals(NativeSubagentSource.ANTIGRAVITY, a!!.source)
        assertEquals("Codebase Researcher", a.title)
        assertEquals("conv_999", a.agentHintId)

        val ompTask = TimelineItem.ToolCall(
            id = "t6",
            name = "task",
            input = "{}",
            result = "Spawned agent `AuditJob` (job `AuditJob`).",
            status = ItemStatus.RUNNING,
        )
        val omp = extractNativeSubagent(ompTask, EngineKind.of("omp"))
        assertEquals(NativeSubagentSource.OMP, omp!!.source)
        assertEquals("AuditJob", omp.agentHintId)

        val openCodeSubagent = TimelineItem.ToolCall(
            id = "t7",
            name = "subagent",
            input = """{"agent":"general","description":"Audit OpenCode child","prompt":"Review the OpenCode transcript reader."}""",
            result = "The subagent is working in the background (sessionID: ses_testchild00000000000000).",
            status = ItemStatus.RUNNING,
        )
        val openCode = extractNativeSubagent(openCodeSubagent, EngineKind.of("opencode2"))
        assertEquals(NativeSubagentSource.OPENCODE, openCode!!.source)
        assertEquals("ses_testchild00000000000000", openCode.agentHintId)
        assertEquals("Audit OpenCode child", openCode.title)

        assertFalse(isNativeSubagentToolCall(solbraidDelegate))
        assertNull(extractNativeSubagent(solbraidDelegate))
        assertFalse(isNativeSubagentToolCall(manageSubagent))
    }

    @Test
    fun aggregatesParentDelegationsChildSessionsNativeSubagentsAndOtherSessions() {
        val parentKey = ConversationKey(EngineKind.CLAUDE, "parent-1")
        val childRunningKey = ConversationKey(EngineKind.CODEX, "child-run")
        val childOrphanRunningKey = ConversationKey(EngineKind.of("antigravity"), "child-orphan")
        val childDoneKey = ConversationKey(EngineKind.CODEX, "child-done")
        val otherParentKey = ConversationKey(EngineKind.CODEX, "other-parent")
        val otherChildKey = ConversationKey(EngineKind.CLAUDE, "other-child")

        val nativeRun = TimelineItem.ToolCall("nat-1", "Agent", """{"description":"检索源码"}""", null, ItemStatus.RUNNING)
        val nativeDone = TimelineItem.ToolCall("nat-2", "Task", """{"description":"历史子代理"}""", "done", ItemStatus.COMPLETED)

        val all = mapOf(
            parentKey to convState(parentKey, "主会话", running = true, items = listOf(nativeRun, nativeDone)),
            childRunningKey to convState(childRunningKey, "委派子会话", parent = parentKey, running = true, updatedAt = 300L),
            childOrphanRunningKey to convState(childOrphanRunningKey, "独立运行子会话", parent = parentKey, running = true, updatedAt = 250L),
            childDoneKey to convState(childDoneKey, "已完成子会话", parent = parentKey, running = false, updatedAt = 200L),
            otherParentKey to convState(otherParentKey, "其他主会话", running = true),
            otherChildKey to convState(otherChildKey, "其他子会话", parent = otherParentKey, running = true),
        )

        val active = listOf(
            ActiveDelegationInfo(
                itemId = "del-normal",
                parent = parentKey,
                child = childRunningKey,
                target = EngineKind.CODEX,
                description = "实现接口",
                task = "实现接口",
                model = "gpt-5",
                effort = "high",
                inheritsParent = false,
                resumed = false,
                startedAtMs = 1_000L,
                awaitingApproval = false,
            ),
            ActiveDelegationInfo(
                itemId = "del-waiting",
                parent = parentKey,
                child = null,
                target = EngineKind.CLAUDE,
                description = "等待审批任务",
                task = "等待审批任务",
                model = null,
                effort = null,
                inheritsParent = true,
                resumed = false,
                startedAtMs = 500L,
                awaitingApproval = true,
            ),
            ActiveDelegationInfo(
                itemId = "del-other",
                parent = otherParentKey,
                child = otherChildKey,
                target = EngineKind.CLAUDE,
                description = "其他会话委派",
                task = "其他会话委派",
                model = null,
                effort = null,
                inheritsParent = false,
                resumed = false,
                startedAtMs = 2_000L,
            ),
        )

        val pending = listOf(
            PendingRequest.Delegation(
                engine = EngineKind.CLAUDE,
                requestId = "req-1",
                conversation = parentKey,
                target = EngineKind.CODEX,
                task = "待批准委派",
                cwd = "/home/agent/workspace",
            ),
        )

        // 从子会话视角打开侧边栏时，也应自动定位到父会话并看到全部兄弟委派与返回父会话入口
        val snap = buildSessionAgentsDrawerSnapshot(childRunningKey, all, active, pending)
        assertEquals(parentKey, snap.parentKey)
        assertEquals(parentKey, snap.rootKey)
        assertEquals(1, snap.pendingDelegations.size)
        assertEquals(listOf("del-waiting", "del-normal"), snap.runningDelegations.map { it.itemId })
        assertEquals(listOf(childOrphanRunningKey), snap.runningOrphanChildren.map { it.summary.key })
        assertEquals(listOf("nat-1"), snap.runningNativeSubagents.map { it.id })
        assertEquals(listOf("del-other"), snap.otherRunningDelegations.map { it.itemId })
        assertEquals(listOf(childDoneKey), snap.finishedChildren.map { it.summary.key })
        assertEquals(listOf("nat-2"), snap.finishedNativeSubagents.map { it.id })
        assertEquals(5, snap.activeCurrentCount)
        assertEquals(6, snap.totalActiveCount)
        assertEquals(2, snap.awaitingApprovalCount)
    }

    @Test
    fun gestureHelpersAvoidVerticalScrollAndRespectFlingAndDistanceThresholds() {
        val slop = 24f
        assertTrue(isHorizontalDrawerDrag(dx = -40f, dy = 10f, touchSlopPx = slop))
        assertTrue(isHorizontalDrawerDrag(dx = 45f, dy = -12f, touchSlopPx = slop))
        assertFalse(isHorizontalDrawerDrag(dx = -18f, dy = 2f, touchSlopPx = slop))
        assertFalse(isHorizontalDrawerDrag(dx = -40f, dy = 38f, touchSlopPx = slop))
        assertFalse(isHorizontalDrawerDrag(dx = -10f, dy = 80f, touchSlopPx = slop))

        // 快速左甩打开，快速右甩关闭
        assertTrue(shouldOpenDrawerOnRelease(openFraction = 0.08f, velocityPxPerSec = -650f))
        assertFalse(shouldOpenDrawerOnRelease(openFraction = 0.90f, velocityPxPerSec = 650f))
        // 低速松手按 28% 阈值吸附
        assertTrue(shouldOpenDrawerOnRelease(openFraction = 0.30f, velocityPxPerSec = 0f))
        assertFalse(shouldOpenDrawerOnRelease(openFraction = 0.25f, velocityPxPerSec = 0f))
    }

    @Test
    fun agentsDrawerExcludesForkedBranchesWhileKeepingDelegatedChildren() {
        val parentKey = ConversationKey(EngineKind.CODEX, "parent-root")
        val subagentKey = ConversationKey(EngineKind.CODEX, "subagent-1")
        val forkKey = ConversationKey(EngineKind.CODEX, "fork-1")
        val all = mapOf(
            parentKey to convState(parentKey, "主会话"),
            subagentKey to convState(subagentKey, "子代理：复审", parent = parentKey).let {
                it.copy(summary = it.summary.copy(parentKind = ConversationParentKind.DELEGATION))
            },
            forkKey to convState(forkKey, "主会话（分支）", parent = parentKey).let {
                it.copy(summary = it.summary.copy(parentKind = ConversationParentKind.FORK))
            },
        )
        val snap = buildSessionAgentsDrawerSnapshot(parentKey, all, emptyList(), emptyList())
        assertEquals(listOf(subagentKey), snap.finishedChildren.map { it.summary.key })
    }
}
