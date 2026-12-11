package com.galiais.agent

import com.galiais.agent.engine.ArtifactKind
import com.galiais.agent.engine.ChatArtifact
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.island.DynamicIslandStateProjector
import com.galiais.agent.island.IslandPhase
import com.galiais.agent.ui.ArtifactDocument
import com.galiais.agent.ui.StudioArtifactEntry
import com.galiais.agent.ui.validArtifactAction
import org.junit.Assert.*
import org.junit.Test

class AuditBatch1M3Test {
    private val panel = ChatArtifact("hostpanel:p:a", "a", "Preview", ArtifactKind.HTML, "html", "<p>Hello</p>")

    @Test fun widgetActionsAreTypedAndBounded() {
        assertTrue(validArtifactAction("prompt", "x".repeat(8000)))
        assertFalse(validArtifactAction("prompt", "x".repeat(8001)))
        assertFalse(validArtifactAction("send", "x"))
        assertFalse(validArtifactAction(null, "x"))
        assertFalse(validArtifactAction("prompt", null))
        assertFalse(validArtifactAction("prompt", "  "))
    }

    @Test fun pluginAuthorityBelongsToTheHostArtifactInstance() {
        val source = StudioArtifactEntry(panel, "p")
        assertEquals("p", source.pluginFor(panel))
        assertNull(source.pluginFor(panel.copy()))
        assertNull(StudioArtifactEntry(panel).pluginFor(panel))
    }

    @Test fun switchingDocumentsRevokesBothQueuedActionsAndRpcReplies() {
        val document = ArtifactDocument()
        val old = document.open(panel, "p")
        assertEquals("p", document.pluginFor(old, panel, "p"))
        assertNull(document.pluginFor(old, panel, "other"))
        document.revoke()
        assertFalse(document.matches(old, panel))
        val chat = panel.copy(content = "ordinary")
        val next = document.open(chat, null)
        assertFalse(document.matches(old, chat))
        assertTrue(document.matches(next, chat))
        assertNull(document.pluginFor(next, chat, "p"))
        document.open(panel, "p")
        assertNull(document.pluginFor(old, panel, "p"))
    }

    @Test fun decisionsRequireUnlockedDeviceAndExactLiveRequest() {
        val key = ConversationKey(EngineKind.CODEX, "chat")
        val request = PendingRequest.CommandApproval(key.engine, 42, key, "command", null, null)
        val pending = listOf(request)
        assertSame(request, pendingNotificationDecision(false, key.engine.id, "chat", "42", pending))
        assertNull(pendingNotificationDecision(true, key.engine.id, "chat", "42", pending))
        assertNull(pendingNotificationDecision(false, "other", "chat", "42", pending))
        assertNull(pendingNotificationDecision(false, key.engine.id, "other", "42", pending))
        assertNull(pendingNotificationDecision(false, key.engine.id, null, "42", pending))
        assertNull(pendingNotificationDecision(false, key.engine.id, "chat", "41", pending))
        assertNull(pendingNotificationDecision(false, key.engine.id, "chat", "42", emptyList()))
    }

    @Test fun publicNotificationsUseOnlyGenericPhaseCopy() {
        val expected = mapOf(
            IslandPhase.APPROVAL to "有待处理审批，请解锁查看",
            IslandPhase.QUESTION to "有待回答问题，请解锁查看",
            IslandPhase.COMPLETED to "任务已完成",
            IslandPhase.FAILED to "任务已结束，请解锁查看",
        )
        for (phase in IslandPhase.entries) {
            assertEquals(expected[phase] ?: "Solbraid 正在运行任务", DynamicIslandStateProjector.publicStatus(phase))
        }
    }
}
