package com.galiais.agent

import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.galiais.agent.engine.CHAT_DRAFT_MAX_CHARS
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.ui.*
import java.io.ByteArrayOutputStream
import java.io.ObjectOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class AuditBatch2M3ChatTest {
    private val scope = SaverScope { true }
    private val route = "codex/session"

    @Test fun oversizedDraftUsesOnlyMetadataAndRotatesLosslesslyWithDiskDisabled() {
        val body = "超长草稿".repeat(100_000)
        val session = ChatDraftSession(route).apply {
            value = TextFieldValue(body, TextRange(body.length, 3))
            expanded = true
        }
        val saver = ChatDraftMemory().saver(route, { _, _, _, _ -> }, { error("disk read") }, { _, _ -> error("disk read") })
        val saved = with(saver) { requireNotNull(scope.save(session)) }
        val bytes = ByteArrayOutputStream()
        ObjectOutputStream(bytes).use { it.writeObject(saved) }
        assertTrue(bytes.size() < 4096)
        val restored = requireNotNull(saver.restore(saved))
        assertTrue(restored.expanded)
        assertEquals(session.value, restored.value)
    }

    @Test fun legacyPayloadAndCrossRouteMetadataAreIgnored() {
        val saver = ChatDraftMemory().saver(route, { _, _, _, _ -> }, { error("unexpected read") }, { _, _ -> null })
        assertNull(saver.restore("legacy input"))
        assertNull(saver.restore(ChatDraftSession("other").metadata()))
    }

    @Test fun processRecreationRebindsEditAndRestoresOrdinarySelectionWhenTargetDisappears() {
        val target = TimelineItem.UserMessage("old", "original")
        val session = ChatDraftSession(route).apply {
            editingMessageId = target.id
            value = TextFieldValue("修".repeat(100_000), TextRange(99_999, 4))
            stash = TextFieldValue("ordinary", TextRange(6, 2))
        }
        var ordinary = ""
        var edited: String? = null
        fun saver() = ChatDraftMemory().saver(route, { _, _, text, edit ->
            ordinary = text.take(CHAT_DRAFT_MAX_CHARS)
            edited = edit?.take(CHAT_DRAFT_MAX_CHARS)
        }, { ordinary }, { _, _ -> edited })
        val saved = with(saver()) { requireNotNull(scope.save(session)) }
        val restored = requireNotNull(saver().restore(saved))
        assertEquals(target.id, restored.editingMessageId)
        assertEquals("修".repeat(65_536), restored.value.text)
        assertEquals(TextRange(65_536, 4), restored.value.selection)
        assertFalse(restored.shouldExitEdit(false, null))
        assertFalse(restored.shouldExitEdit(true, target))
        assertTrue(restored.shouldExitEdit(true, null))
        restored.exitEdit()
        assertNull(restored.editingMessageId)
        assertEquals(session.stash, restored.value)
        edited = null
        val missingBody = requireNotNull(saver().restore(saved))
        assertTrue(missingBody.editBodyMissing)
        assertFalse(missingBody.shouldExitEdit(true, target))
    }

    @Test fun delayedFirstLayoutStillAlignsBeforeReveal() = runBlocking {
        val layouts = MutableStateFlow(ChatTailLayout(0, null, false))
        val positioned = CompletableDeferred<Int>()
        val gate = async(start = CoroutineStart.UNDISPATCHED) {
            awaitChatTail(layouts, { positioned.complete(it) }, { error("premature fallback") })
        }
        delay(1500)
        assertFalse(gate.isCompleted)
        layouts.value = ChatTailLayout(20, null, false)
        assertEquals(19, withTimeout(2000) { positioned.await() })
        layouts.value = ChatTailLayout(20, 30, false)
        assertFalse(layouts.value.aligned)
        assertFalse(ChatTailLayout(20, -30, false).aligned)
        assertFalse(gate.isCompleted)
        layouts.value = ChatTailLayout(20, 1, false)
        withTimeout(2000) { gate.await() }
        assertTrue(ChatTailLayout(2, -400, true).aligned)
    }

    @Test fun stalledNonemptyGeometryInvokesRecovery() = runBlocking {
        var recovered = false
        awaitChatTail(MutableStateFlow(ChatTailLayout(8, null, false)), {}, { recovered = true })
        assertTrue(recovered)
    }

    @Test fun anchorTokenSurvivesIndexWaitAndAnimationAndIgnoresStaleCompletion() = runBlocking {
        val requests = ChatAnchorRequests()
        val first = requests.arm(setOf("old"))
        val finish = CompletableDeferred<Unit>()
        val worker = async(start = CoroutineStart.UNDISPATCHED) {
            assertFalse(first.accepts("old"))
            assertTrue(first.accepts("new"))
            requests.position(first, { fail("superseded request touched the new spacer") }) {
                finish.await()
                true
            }
        }
        assertEquals(first, requests.pending)
        val next = requests.arm(emptySet(), target = "second")
        assertFalse(next.accepts("unrelated"))
        assertTrue(next.id > first.id)
        finish.complete(Unit)
        worker.await()
        assertEquals(next, requests.pending)
        var interrupted = false
        val animation = async(start = CoroutineStart.UNDISPATCHED) {
            requests.position(next, { interrupted = true }) { kotlinx.coroutines.awaitCancellation() }
        }
        assertEquals(next, requests.pending)
        animation.cancel()
        animation.join()
        assertTrue(interrupted)
        assertNull(requests.pending)
    }
}
