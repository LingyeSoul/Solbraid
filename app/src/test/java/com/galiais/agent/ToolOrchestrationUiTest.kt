package com.galiais.agent

import com.galiais.agent.ui.ToolCallKind
import com.galiais.agent.ui.describeToolCall
import com.galiais.agent.ui.orchestrationChildCalls
import com.galiais.agent.ui.orchestrationScript
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ToolOrchestrationUiTest {
    @Test fun openCodeExecuteWithCodeIsOrchestration() {
        val meta = describeToolCall("execute", """{"code":"const a = await tools.demo.ping({});\nreturn a"}""", "other")
        assertEquals(ToolCallKind.ORCHESTRATION, meta.kind)
        assertEquals("工具编排", meta.badge)
        assertEquals("const a = await tools.demo.ping({});", meta.summary)
    }

    @Test fun shellExecuteWithCommandStaysTerminal() {
        val meta = describeToolCall("execute", """{"command":"ls -la"}""", "execute")
        assertEquals(ToolCallKind.TERMINAL, meta.kind)
        assertNull(orchestrationScript("execute", """{"command":"ls -la"}""", "execute"))
    }

    @Test fun ompEvalKeepsPythonLanguage() {
        val script = orchestrationScript("eval", """{"language":"py","code":"print('hi')"}""", "execute")
        assertNotNull(script)
        assertEquals("python", script!!.language)
        assertEquals("print('hi')", script.code)
        val meta = describeToolCall("eval js", """{"language":"js","code":"return 1"}""", "execute")
        assertEquals(ToolCallKind.ORCHESTRATION, meta.kind)
    }

    @Test fun piCodemodeScriptIsDetectedByName() {
        val script = orchestrationScript("codemode", """{"code":"return 1 + 1"}""", "other")
        assertNotNull(script)
        assertEquals("javascript", script!!.language)
    }

    @Test fun openCodeMetadataChildCallsAreListed() {
        val calls = orchestrationChildCalls(
            """{"metadata":{"toolCalls":[{"tool":"math.add","status":"completed"},{"tool":"github.list","status":"error"}]}}"""
        )
        assertEquals(listOf("math.add", "github.list"), calls.map { it.name })
        assertEquals(listOf("completed", "error"), calls.map { it.status })
        val details = orchestrationChildCalls("""{"details":{"calls":[{"name":"bash","status":"completed"}]}}""")
        assertEquals(listOf("bash"), details.map { it.name })
    }
}
