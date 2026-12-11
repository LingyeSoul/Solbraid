package com.galiais.agent

import com.galiais.agent.engine.materializeSessionBridge
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AuditBatch2M2RuntimeTest {
    @Test fun bridgeReturnsOnlyVerifiedNativeKey() = runBlocking {
        val calls = mutableListOf<String>()
        val result = materializeSessionBridge("context", { "native-id" },
            { key, prompt -> calls += "$key/$prompt" }, { key -> calls += key })
        assertEquals(listOf("native-id/context", "native-id"), calls)
        assertEquals("native-id", result)
    }

    @Test fun emptyBridgeFailsBeforeCreation() {
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { materializeSessionBridge(" ", { error("unexpected create") }, { _, _ -> }, { }) }
        }
    }

    @Test fun unreadableTargetPropagatesFailure() {
        assertThrows(IllegalStateException::class.java) {
            runBlocking { materializeSessionBridge("context", { "native-id" }, { _, _ -> }, { error("unreadable") }) }
        }
    }
}
