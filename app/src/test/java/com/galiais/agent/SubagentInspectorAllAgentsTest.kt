package com.galiais.agent

import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.SubagentDescriptor
import com.galiais.agent.engine.SubagentInspectTarget
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.ui.buildToolCallFallbackTranscript
import com.galiais.agent.ui.extractSubagentHintId
import com.galiais.agent.ui.extractSubagentInspectTarget
import com.galiais.agent.ui.isInspectableSubagentToolCall
import com.galiais.agent.ui.matchSubagentDescriptor
import com.galiais.agent.ui.mergeSubagentDescriptors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SubagentInspectorAllAgentsTest {

    @Test
    fun extractsRealSubagentIdsAcrossAllEnginesWithoutSyntheticCallIdFallback() {
        // Antigravity: empty ACP rawOutput must NOT treat call_94835582943 as remote hintId
        val agyEmptyResult = TimelineItem.ToolCall(
            id = "call_94835582943",
            name = "invoke_subagent",
            input = """{"Role":"Runtime & Shell Auditor","TypeName":"research","Prompt":"Audit runtime changes in detail."}""",
            result = "",
            status = ItemStatus.COMPLETED,
        )
        assertTrue(isInspectableSubagentToolCall(agyEmptyResult))
        assertNull(extractSubagentHintId(agyEmptyResult))
        val agyTarget = extractSubagentInspectTarget(agyEmptyResult)
        assertNull(agyTarget.hintId)
        assertEquals("call_94835582943", agyTarget.toolCallId)
        assertEquals("Runtime & Shell Auditor", agyTarget.title)
        assertEquals("Runtime & Shell Auditor", agyTarget.role)
        assertTrue(agyTarget.fallbackEntries.any { it.role == "user" && it.body.contains("Audit runtime changes") })

        // Antigravity: conversationId in result JSON is extracted accurately
        val agyWithConv = agyEmptyResult.copy(
            result = """Created the following subagent: {"conversationId":"4c3b5f4f-cce0-49f1-b6a6-a4676e6802ac"}""",
        )
        assertEquals("4c3b5f4f-cce0-49f1-b6a6-a4676e6802ac", extractSubagentHintId(agyWithConv))

        // Claude: Agent call without agentId in markdown result preserves toolUseId & role
        val claudeSync = TimelineItem.ToolCall(
            id = "toolu_01XYZ98765",
            name = "Agent",
            input = """{"subagent_type":"Explore","description":"Trace auth flow","prompt":"Inspect auth token refresh flow."}""",
            result = "Finished tracing token refresh.",
            status = ItemStatus.COMPLETED,
        )
        assertTrue(isInspectableSubagentToolCall(claudeSync))
        assertNull(extractSubagentHintId(claudeSync))
        val claudeTarget = extractSubagentInspectTarget(claudeSync)
        assertEquals("toolu_01XYZ98765", claudeTarget.toolCallId)
        assertEquals("Trace auth flow", claudeTarget.title)
        assertEquals("Explore", claudeTarget.role)

        // Codex: collabAgentToolCall stores receiverThreadIds array in input
        val codexCollab = TimelineItem.ToolCall(
            id = "call_codex_1",
            name = "子代理 spawn_agent",
            input = """{"prompt":"Review SQLite index","receiverThreadIds":["0194b1e8-1234-7000-8000-abcdef123456"]}""",
            result = "0194b1e8 [completed]",
            status = ItemStatus.COMPLETED,
        )
        assertTrue(isInspectableSubagentToolCall(codexCollab))
        assertEquals("0194b1e8-1234-7000-8000-abcdef123456", extractSubagentHintId(codexCollab))

        // Codex: subAgentActivity stores bare UUID in result
        val codexActivity = TimelineItem.ToolCall(
            id = "act_1",
            name = "子代理启动",
            input = "reviewer · o4-mini",
            result = "0194b1e8-1234-7000-8000-abcdef123456",
            status = ItemStatus.RUNNING,
        )
        assertEquals("0194b1e8-1234-7000-8000-abcdef123456", extractSubagentHintId(codexActivity))

        // Non-execution management tools must NOT get inspectable button
        for (nonExec in listOf("define_subagent", "list_subagents", "kill_subagent", "manage_subagents")) {
            val mgmt = TimelineItem.ToolCall("call_mgmt", nonExec, """{"action":"list"}""", null, ItemStatus.COMPLETED)
            assertFalse("$nonExec must not be inspectable", isInspectableSubagentToolCall(mgmt))
        }
    }

    @Test
    fun disambiguatesThreeParallelAntigravitySubagentsByPromptAndRole() {
        val backend = listOf(
            SubagentDescriptor(
                id = "aac7be70-9abe-412f-b931-6dc17467b3de",
                title = "Tier & Account-Switch Tracer",
                role = "Tier & Account-Switch Tracer",
                agentType = "research",
                promptPreview = "Trace TWO areas thoroughly in account-pool.mjs for subscription tier display.",
                remoteId = "aac7be70-9abe-412f-b931-6dc17467b3de",
            ),
            SubagentDescriptor(
                id = "4c3b5f4f-cce0-49f1-b6a6-a4676e6802ac",
                title = "Runtime & Shell Auditor",
                role = "Runtime & Shell Auditor",
                agentType = "research",
                promptPreview = "Perform a deep security audit of ALL uncommitted changes in Solbraid/runtime/.",
                remoteId = "4c3b5f4f-cce0-49f1-b6a6-a4676e6802ac",
            ),
            SubagentDescriptor(
                id = "691a0d70-3906-44ed-8850-18f38a7748b9",
                title = "Android Kotlin Auditor",
                role = "Android Kotlin Auditor",
                agentType = "research",
                promptPreview = "Perform a deep correctness and UI audit of ALL uncommitted Kotlin files.",
                remoteId = "691a0d70-3906-44ed-8850-18f38a7748b9",
            ),
        )
        val callRuntime = TimelineItem.ToolCall(
            id = "call_94835582943",
            name = "invoke_subagent",
            input = """{"Role":"Runtime & Shell Auditor","TypeName":"research","Prompt":"Perform a deep security audit of ALL uncommitted changes in Solbraid/runtime/."}""",
            result = "",
            status = ItemStatus.COMPLETED,
        )
        val merged = mergeSubagentDescriptors(backend, listOf(callRuntime))
        assertEquals(3, merged.size)

        val clickedTarget = extractSubagentInspectTarget(callRuntime)
        val matched = matchSubagentDescriptor(merged, clickedTarget)
        assertNotNull(matched)
        assertEquals("4c3b5f4f-cce0-49f1-b6a6-a4676e6802ac", matched!!.remoteId)
        assertEquals("Runtime & Shell Auditor", matched.title)
        assertEquals("call_94835582943", matched.toolCallId)
    }

    @Test
    fun matchesClaudeByToolUseIdAndProvidesFallbackForGenericExternalAgents() {
        val claudeBackend = listOf(
            SubagentDescriptor(
                id = "a9f0c123",
                title = "Audit Claude subagent linking",
                role = "Audit Claude subagent linking",
                agentType = "Explore",
                toolCallId = "toolu_01ClaudeSub",
                remoteId = "a9f0c123",
            ),
        )
        val claudeCall = TimelineItem.ToolCall(
            id = "toolu_01ClaudeSub",
            name = "Agent",
            input = """{"description":"Audit Claude subagent linking","prompt":"Inspect ClaudeEngine."}""",
            result = "Done",
            status = ItemStatus.COMPLETED,
        )
        val mergedClaude = mergeSubagentDescriptors(claudeBackend, listOf(claudeCall))
        assertEquals(1, mergedClaude.size)
        val matchedClaude = matchSubagentDescriptor(mergedClaude, extractSubagentInspectTarget(claudeCall))
        assertEquals("a9f0c123", matchedClaude?.remoteId)

        // External / generic ACP or CLI agent (empty backend list) falls back to structured ToolCall details
        val genericCall = TimelineItem.ToolCall(
            id = "call_opencode_77",
            name = "run_workflow",
            input = """{"Description":"Generate API client","Prompt":"Generate TypeScript SDK from OpenAPI spec"}""",
            result = "Generated 4 files cleanly.",
            status = ItemStatus.COMPLETED,
        )
        val mergedGeneric = mergeSubagentDescriptors(emptyList(), listOf(genericCall))
        assertEquals(1, mergedGeneric.size)
        val matchedGeneric = matchSubagentDescriptor(mergedGeneric, extractSubagentInspectTarget(genericCall))
        assertNotNull(matchedGeneric)
        assertEquals("Generate API client", matchedGeneric!!.title)
        assertNull(matchedGeneric.remoteId)
        val fallback = buildToolCallFallbackTranscript(genericCall)
        assertTrue(fallback.any { it.role == "user" && it.body.contains("Generate TypeScript SDK") })
        assertTrue(fallback.any { it.role == "assistant" && it.body.contains("Generated 4 files cleanly.") })

        // Unmatched target never exposes synthetic call_... as display title when title/role exists
        val unmatched = matchSubagentDescriptor(
            emptyList(),
            SubagentInspectTarget(hintId = null, toolCallId = "call_94835582943", title = "Runtime & Shell Auditor", role = "Runtime & Shell Auditor"),
        )
        assertEquals("Runtime & Shell Auditor", unmatched?.title)
    }

    @Test
    fun extractsOpenCodeAndOmpNativeSubagentHandles() {
        // OpenCode `subagent` tool returns the child session id in its result body
        val openCodeCall = TimelineItem.ToolCall(
            id = "call_oc_1",
            name = "subagent",
            input = """{"agent":"general","description":"Audit OpenCode child","prompt":"Review the OpenCode transcript reader."}""",
            result = "The subagent is working in the background (sessionID: ses_testchild00000000000000).",
            status = ItemStatus.RUNNING,
        )
        assertTrue(isInspectableSubagentToolCall(openCodeCall))
        assertEquals("ses_testchild00000000000000", extractSubagentHintId(openCodeCall))
        val ocTarget = extractSubagentInspectTarget(openCodeCall)
        assertEquals("Audit OpenCode child", ocTarget.title)
        assertEquals("general", ocTarget.role)

        // OMP `task` tool returns the spawned job id instead of a session id
        val ompCall = TimelineItem.ToolCall(
            id = "call_omp_1",
            name = "task",
            input = "{}",
            result = "Spawned agent `AuditJob` (job `AuditJob`).",
            status = ItemStatus.COMPLETED,
        )
        assertTrue(isInspectableSubagentToolCall(ompCall))
        assertEquals("AuditJob", extractSubagentHintId(ompCall))
        assertEquals("AuditJob", extractSubagentInspectTarget(ompCall).hintId)
    }

    @Test
    fun sourceGuardsVerifyAllAgentsSubagentContracts() {
        val repoRoot = listOf(File("."), File("..")).first { File(it, "app/src/main/java/com/galiais/agent/engine/CodexEngine.kt").isFile }
        val codexSrc = File(repoRoot, "app/src/main/java/com/galiais/agent/engine/CodexEngine.kt").readText()
        assertTrue("CodexEngine must pass subAgent sourceKinds to thread/list", codexSrc.contains("\"sourceKinds\" to sourceKinds") && codexSrc.contains("\"subAgentThreadSpawn\""))
        assertTrue("CodexEngine must expose read-only subagentMessages", codexSrc.contains("suspend fun subagentMessages(threadId: String)"))

        val claudeSrc = File(repoRoot, "app/src/main/java/com/galiais/agent/engine/ClaudeEngine.kt").readText()
        assertTrue("ClaudeEngine must extract tool_use_result agentId", claudeSrc.contains("extractClaudeToolUseResultAgentId") && claudeSrc.contains("\"tool_use_result\""))

        val chatSrc = File(repoRoot, "app/src/main/java/com/galiais/agent/ui/ChatScreen.kt").readText()
        assertFalse("ChatScreen must enable onInspectSubagent for all engines", chatSrc.contains("onInspectSubagent = if (key.engine.isClaudeFamily"))

        val delegationSrc = File(repoRoot, "app/src/main/java/com/galiais/agent/ui/DelegationSheets.kt").readText()
        assertFalse("DelegationSheets must not restrict native subagent inspector to Claude only", delegationSrc.contains("if (parentKey.engine == EngineKind.CLAUDE)"))

        val hubSrc = File(repoRoot, "runtime/agent-hub.mjs").readText()
        assertTrue("agent-hub must expose subagents/list and subagents/messages", hubSrc.contains("\"subagents/list\"") && hubSrc.contains("\"subagents/messages\""))
        val subagentHistorySrc = File(repoRoot, "runtime/subagent-history.mjs").readText()
        assertTrue("subagent-history must read OpenCode and OMP native children", subagentHistorySrc.contains("listOpenCodeSubagents") && subagentHistorySrc.contains("listOmpSubagents"))

        val universalSrc = File(repoRoot, "app/src/main/java/com/galiais/agent/engine/UniversalAgentEngine.kt").readText()
        assertTrue("UniversalAgentEngine must expose native subagent list/messages for ACP agents", universalSrc.contains("suspend fun listNativeSubagentDescriptors") && universalSrc.contains("suspend fun nativeSubagentMessages"))

        val paritySrc = File(repoRoot, "app/src/main/java/com/galiais/agent/ui/AgentParitySheets.kt").readText()
        assertTrue("SubagentsInspectorSheet must read OpenCode/OMP transcripts", paritySrc.contains("key.engine.isOmpFamily || key.engine.isOpenCodeFamily"))
    }
}
