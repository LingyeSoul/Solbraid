package com.galiais.agent.acceptance

import android.graphics.Bitmap
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ChatScreen
import com.galiais.agent.ui.GaliaisTheme
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
class ToolDetailsAcceptanceTest {
    @get:Rule(order = 0) val compose = createAndroidComposeRule<ChatAcceptanceActivity>()
    @get:Rule(order = 1) val evidence = object : TestWatcher() {
        override fun failed(error: Throwable, description: Description) {
            runCatching { screenshot("${description.methodName}-failure") }
            DeviceEvidence.write("${description.methodName}-failure.txt", error.stackTraceToString().toByteArray(), "text/plain")
        }
    }
    private lateinit var app: GaliaisApplication
    private lateinit var fixture: ProtocolFixture
    private lateinit var key: ConversationKey
    private val toolId = "read-details"

    @After fun close() { if (::fixture.isInitialized) fixture.close() }

    @Test fun codexCompletedEventsKeepArgumentsAndStructuredResults() {
        show(EngineKind.CODEX)
        codex("item/started", JSONObject().put("type", "dynamicToolCall").put("tool", "read_file").put("status", "inProgress")
            .put("arguments", JSONObject().put("path", "/workspace/sample.txt")))
        codex("item/completed", JSONObject().put("type", "dynamicToolCall").put("tool", "read_file").put("status", "completed")
            .put("contentItems", JSONArray().put(JSONObject().put("type", "inputText").put("text", "CODEX_TOOL_RESULT"))))
        codex("item/completed", JSONObject().put("type", "dynamicToolCall").put("status", "completed"))
        verifyDetails("CODEX_TOOL_RESULT")
    }

    @Test fun claudeRepeatedAnnouncementsKeepFinishedToolResults() {
        show(EngineKind.CLAUDE)
        fun announce(input: JSONObject) = claude(JSONObject().put("type", "assistant").put("message", JSONObject().put("id", "assistant")
            .put("content", JSONArray().put(JSONObject().put("type", "tool_use").put("id", toolId).put("name", "Read").put("input", input)))))
        announce(JSONObject().put("file_path", "/workspace/sample.txt"))
        claude(JSONObject().put("type", "user").put("message", JSONObject().put("content", JSONArray().put(JSONObject()
            .put("type", "tool_result").put("tool_use_id", toolId).put("content", JSONArray().put(JSONObject()
                .put("type", "resource").put("resource", JSONObject().put("uri", "file:///workspace/sample.txt").put("text", "CLAUDE_TOOL_RESULT"))))))))
        announce(JSONObject())
        verifyDetails("CLAUDE_TOOL_RESULT")
    }

    @Test fun antigravityPartialUpdatesKeepNameArgumentsAndBothOutputStreams() {
        show(EngineKind.of("antigravity"))
        acp(JSONObject().put("sessionUpdate", "tool_call").put("title", "read_file").put("status", "in_progress"))
        acp(JSONObject().put("sessionUpdate", "tool_call_update").put("rawInput", "{\"Path\":\"/workspace/sample.txt\"}")
            .put("rawOutput", JSONObject().put("stdout", "ANTIGRAVITY_TOOL_RESULT").put("stderr", "ANTIGRAVITY_STDERR")).put("status", "completed"))
        acp(JSONObject().put("sessionUpdate", "tool_call_update").put("status", "completed"))
        verifyDetails("ANTIGRAVITY_TOOL_RESULT")
        compose.onNodeWithText("ANTIGRAVITY_STDERR", substring = true, useUnmergedTree = true).assertExists()
    }

    @Test fun antigravityLateCommandParametersReplaceTheInitialPlaceholder() {
        show(EngineKind.of("antigravity"))
        acp(JSONObject().put("sessionUpdate", "tool_call").put("title", "run_command").put("status", "in_progress"))
        acp(JSONObject().put("sessionUpdate", "tool_call_update").put("rawInput", JSONObject().put("CommandLine", "printf TOOL_STDOUT"))
            .put("rawOutput", "TOOL_STDOUT").put("status", "completed"))
        acp(JSONObject().put("sessionUpdate", "tool_call_update").put("status", "completed"))
        val command = app.conversations.state(key)!!.items.filterIsInstance<TimelineItem.CommandRun>().single()
        assertEquals("printf TOOL_STDOUT", command.command)
        assertEquals("TOOL_STDOUT", command.output)
        assertEquals(ItemStatus.COMPLETED, command.status)
    }

    @Test fun piBashTerminalMetadataRendersCommandOutputAndExitCode() {
        show(EngineKind.of("pi"))
        acp(JSONObject().put("sessionUpdate", "tool_call").put("title", "bash").put("kind", "execute")
            .put("status", "in_progress")
            .put("content", JSONArray().put(JSONObject().put("type", "terminal").put("terminalId", toolId)))
            .put("_meta", JSONObject().put("terminal_info", JSONObject()
                .put("terminal_id", toolId).put("cwd", "/workspace"))))
        acp(JSONObject().put("sessionUpdate", "tool_call_update").put("title", "printf TOOL_STDOUT")
            .put("kind", "execute").put("status", "in_progress"))
        acp(JSONObject().put("sessionUpdate", "tool_call_update").put("status", "in_progress")
            .put("_meta", JSONObject()
                .put("terminal_output", JSONObject().put("terminal_id", toolId).put("data", "TOOL_STDOUT\n"))))
        acp(JSONObject().put("sessionUpdate", "tool_call_update").put("status", "completed")
            .put("_meta", JSONObject()
                .put("terminal_exit", JSONObject().put("terminal_id", toolId).put("exit_code", 0))))
        val command = app.conversations.state(key)!!.items.filterIsInstance<TimelineItem.CommandRun>().single()
        assertEquals("printf TOOL_STDOUT", command.command)
        assertEquals("TOOL_STDOUT\n", command.output)
        assertEquals("/workspace", command.cwd)
        assertEquals(0, command.exitCode)
        assertEquals(ItemStatus.COMPLETED, command.status)
    }

    @Test fun recordsWithoutSourceDetailsExplainTheMissingContent() {
        show(EngineKind.of("antigravity"))
        acp(JSONObject().put("sessionUpdate", "tool_call").put("title", "read_file").put("status", "completed"))
        compose.onNodeWithText("读取了文件 · read_file").performScrollTo().performClick()
        compose.onNodeWithText("read_file").performScrollTo().performClick()
        compose.onNodeWithText("该记录未包含工具参数或结果。").performScrollTo().assertIsDisplayed()
    }

    private fun verifyDetails(output: String) {
        val tool = app.conversations.state(key)!!.items.filterIsInstance<TimelineItem.ToolCall>().single()
        val args = JSONObject(tool.input)
        assertEquals("/workspace/sample.txt", args.optString("path").ifBlank { args.optString("file_path").ifBlank { args.optString("Path") } })
        assertTrue(tool.result!!.contains(output))
        assertEquals(ItemStatus.COMPLETED, tool.status)
        compose.onNodeWithTag("tool-details-$toolId").assertDoesNotExist()
        compose.onNodeWithText("读取了文件 · sample.txt").performScrollTo().performClick()
        compose.onNodeWithText("sample.txt").performScrollTo().performClick()
        compose.onNodeWithTag("tool-input-$toolId").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("tool-input-$toolId").assert(hasAnyDescendant(hasText("sample.txt", substring = true)))
        compose.onNodeWithTag("tool-output-$toolId").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(output, substring = true, useUnmergedTree = true).assertExists()
        screenshot("${key.engine.id}-tool-details")
    }

    private fun show(engine: EngineKind) {
        app = compose.activity.application as GaliaisApplication
        key = ConversationKey(engine, "tool-details-${System.nanoTime()}")
        compose.runOnUiThread {
            app.conversations.conversations.value.keys.toList().forEach(app.conversations::remove)
            fixture = ProtocolFixture(app)
            app.settings.trust(app.filesDir.path)
            app.conversations.update(key) { it.copy(
                summary = it.summary.copy(title = "Tool details", cwd = "/workspace"),
                loaded = true, approvalPolicy = "never", approvalsReviewer = "user",
                items = listOf(TimelineItem.UserMessage("user", "Inspect tool input and output.")),
            ) }
        }
        compose.setContent { GaliaisTheme(dark = false) { ChatScreen(app, key, SnackbarHostState(), onBack = {}, onOpenConversation = {}) } }
    }

    private fun event(method: String, params: JSONObject) {
        compose.runOnUiThread { fixture.emit(key.engine, JSONObject().put("method", method).put("params", params)) }
        compose.waitForIdle()
    }
    private fun codex(method: String, item: JSONObject) = event(method, JSONObject().put("threadId", key.id).put("item", item.put("id", toolId)))
    private fun claude(message: JSONObject) = event("claude/message", JSONObject().put("sessionId", key.id).put("message", message))
    private fun acp(update: JSONObject) = event("agent/event", JSONObject().put("agentId", key.engine.id).put("sessionId", key.id)
        .put("kind", "acp-update").put("update", update.put("toolCallId", toolId)))
    private fun screenshot(name: String) {
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: error("Device screenshot unavailable")
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        DeviceEvidence.write("$name.png", bytes, "image/png")
    }
}
