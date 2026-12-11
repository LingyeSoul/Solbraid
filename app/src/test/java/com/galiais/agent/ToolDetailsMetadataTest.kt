package com.galiais.agent

import com.galiais.agent.engine.toolOutputText
import com.galiais.agent.engine.toolValueText
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ToolDetailsMetadataTest {
    private fun text(value: String): JSONObject = JSONObject().put("type", "content")
        .put("content", JSONObject().put("type", "text").put("text", value))

    private fun blocks(vararg values: String): JSONArray = JSONArray().apply { values.forEach { put(text(it)) } }

    @Test fun openCodeTransportMetadataNeverReachesTheTimeline() {
        val metadata = JSONObject().put("metadata", JSONObject()
            .put("status", "completed").put("truncated", false).put("exit", 0))
        assertEquals("", toolValueText(metadata))
        assertEquals("TOOL_STDOUT_OK\n", toolOutputText(metadata, blocks("TOOL_STDOUT_OK\n")))
        assertEquals("Found 2 matches", toolOutputText(
            JSONObject().put("metadata", JSONObject().put("matches", 2).put("truncated", false)),
            blocks("Found 2 matches"),
        ))
    }

    @Test fun metadataWrapperKeepsUsefulOutputFields() {
        val wrapper = JSONObject().put("metadata", JSONObject().put("status", "completed"))
            .put("output", "real output")
        assertEquals("real output", toolValueText(wrapper))

        val streams = JSONObject().put("metadata", JSONObject().put("status", "completed"))
            .put("stdout", "OUT").put("stderr", "ERR").put("exitCode", 0)
        assertEquals("OUT\nstderr:\nERR", toolValueText(streams))
    }

    @Test fun stringifiedMetadataWrapperIsAlsoStripped() {
        val raw = """{"metadata":{"status":"completed","truncated":false}}"""
        assertEquals("", toolValueText(raw))
        assertEquals("TOOL_STDOUT_OK\n", toolOutputText(raw, blocks("TOOL_STDOUT_OK\n")))
    }

    @Test fun realJsonContentWithMetadataFieldSurvives() {
        val raw = """{"metadata":{"owner":"app"},"value":42}"""
        assertEquals(raw, toolValueText(raw))
        assertEquals(raw, toolOutputText(raw))
    }

    @Test fun ompToolResultEnvelopeKeepsContentOnly() {
        val envelope = JSONObject()
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "authheader.go\nbundled.go")))
            .put("details", JSONObject().put("wallTimeNoticeEmitted", false)
                .put("timeoutSeconds", 300).put("cwd", "/home/agent/workspace"))
        assertEquals("authheader.go\nbundled.go", toolValueText(envelope))
        assertEquals("authheader.go\nbundled.go", toolOutputText(envelope, JSONArray()))
        assertEquals("authheader.go\nbundled.go", toolValueText(envelope.toString()))
        assertEquals("authheader.go\nbundled.go", toolValueText(JSONObject(envelope.toString()).put("isError", true)))

        // Real JSON that merely shares these keys is output, not an envelope.
        val literal = """{"content":"literal","details":{},"extra":1}"""
        assertEquals(literal, toolValueText(literal))
        assertEquals(literal, toolOutputText(literal))
    }

    @Test fun piStructuredContentEnvelopeNeverReachesTheTimeline() {
        val envelope = JSONObject()
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "---BRANCH---\n* main")))
            .put("details", JSONObject().put("truncated", false))
            .put("structuredContent", JSONObject().put("output", "---BRANCH---\n* main")
                .put("truncated", false).put("exit_code", 0).put("wall_time_seconds", 1.9))
        assertEquals("---BRANCH---\n* main", toolValueText(envelope))
        assertEquals("---BRANCH---\n* main", toolOutputText(envelope, JSONArray()))
        assertEquals("---BRANCH---\n* main", toolValueText(envelope.toString()))
        // structuredContent is the fallback when content carries no text.
        assertEquals("FALLBACK_OUTPUT", toolOutputText(
            JSONObject().put("content", JSONArray())
                .put("structuredContent", JSONObject().put("output", "FALLBACK_OUTPUT").put("exit_code", 0)),
            JSONArray(),
        ))
        assertEquals("READ_TEXT", toolValueText(JSONObject().put("content", JSONArray())
            .put("details", JSONObject()).put("structuredContent", "READ_TEXT")))
    }
}
