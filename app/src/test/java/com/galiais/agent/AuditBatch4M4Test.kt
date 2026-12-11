package com.galiais.agent

import com.galiais.agent.engine.*
import com.galiais.agent.ui.SduiFormAction
import com.galiais.agent.ui.resolveSduiFormAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditBatch4M4Test {
    @Test fun sharedFormActionsResolveTypedValuesTemplatesAndUnsupportedActions() {
        val form = mapOf<String, Any>("name" to "Alice")
        fun resolve(type: String, vararg fields: Pair<String, Any>) =
            resolveSduiFormAction(JSONObject().apply {
                put("type", type)
                fields.forEach { (key, value) -> put(key, value) }
            }, form)
        assertEquals(SduiFormAction.Set("enabled", false), resolve("set", "key" to "enabled", "value" to false))
        assertEquals(SduiFormAction.Reset, resolve("reset"))
        assertEquals(SduiFormAction.Notify("Hi Alice"), resolve("notify", "message" to "Hi {{name}}"))
        assertEquals(SduiFormAction.Notify("Alice"), resolve("notify", "text" to "{{name}}"))
        assertEquals(SduiFormAction.Copy("Alice!"), resolve("copy", "text" to "{{name}}!"))
        for (type in listOf("unknown", "prompt", "submit")) {
            assertTrue((resolve(type) as SduiFormAction.Notify).message.contains(type))
        }
    }

    private class ReviewHost(val failDiff: Boolean) : SuperAgentHost {
        val ticket = WorkTicket("restored", "Review", "Check edits", repoCwd = "/repo",
            filesChanged = listOf("file.txt"), diffText = "old diff", stage = TicketStage.AWAITING_REVIEW)
        var diffReads = 0
        var reviewPrompt = ""
        override val settingsState = MutableStateFlow(SettingsState(trustedProjects = setOf("/repo")))
        override val snapshot = MutableStateFlow(RuntimeSnapshot("ready", "ready"))
        override val requests = MutableStateFlow<List<PendingRequest>>(emptyList())
        override val conversations = MutableStateFlow<Map<ConversationKey, ConversationState>>(emptyMap())
        override val hubAvailable = true
        override suspend fun hubRequest(method: String, params: JSONObject, timeoutMs: Long): JSONObject = when (method) {
            "tickets/list" -> jsonOf("tickets" to JSONArray().put(ticket.toJson()))
            "tickets/save" -> jsonOf("ok" to true)
            "workspace/diff" -> {
                diffReads++
                if (failDiff) error("missing worktree")
                jsonOf("files" to JSONArray().put("file.txt"), "diff" to "+fresh text")
            }
            else -> error("Unexpected RPC $method")
        }
        override suspend fun create(engine: EngineKind, cwd: String, options: CreateOptions) = ConversationKey(engine, "review")
        override suspend fun runTask(key: ConversationKey, prompt: String): String {
            reviewPrompt = prompt
            return "VERDICT: COMMENT"
        }
        override suspend fun interrupt(key: ConversationKey) {}
        override suspend fun setEffort(key: ConversationKey, effort: String) {}
        override fun title(key: ConversationKey, title: String) {}
        override fun trust(cwd: String) {}
        override fun untrust(cwd: String) {}
        override fun notify(message: String) {}
        override fun warn(message: String, error: Exception) { throw error }
    }

    @Test fun restoredReviewsIncludeCurrentDiffOrItsReadFailure() = runBlocking {
        for (failDiff in listOf(false, true)) {
            val host = ReviewHost(failDiff)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val coordinator = SuperAgentCoordinator(host, scope)
                coordinator.loadPersisted()
                val restored = coordinator.tickets.value.single()
                assertEquals(listOf("file.txt"), restored.filesChanged)
                assertTrue(restored.diffText.isEmpty())
                assertTrue(coordinator.reviewTicket(restored.id).first)
                assertEquals(1, host.diffReads)
                assertTrue(host.reviewPrompt.contains("file.txt"))
                assertTrue(host.reviewPrompt.contains(if (failDiff) "missing worktree" else "+fresh text"))
            } finally {
                scope.cancel()
            }
        }
    }
}
