package com.galiais.agent

import com.galiais.agent.engine.*
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AuditBatch2M2AndroidTest {
    private val claude = ConversationKey(EngineKind.of("cc_fixture"), "session")
    private val codex = ConversationKey(EngineKind.of("cx_fixture"), "session")
    private val doc = PendingClaudeDocument("note.txt", "text/plain", "hello 文档", false)
    private val image = ImageAttachment("img", "a.png", "image/png", "YQ==", 1)

    private fun temporary(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("android-m2").toFile()
        try { block(dir) } finally { dir.deleteRecursively() }
    }

    @Test fun processDeathRecoversPendingPayloadWithoutOverwritingNewDraft() = temporary { root ->
        val live = File(root, "live")
        val store = DraftAttachmentStore(live)
        store.save(claude.route, listOf(image), doc)
        store.beginSend(claude.route, "op", listOf(image), doc, "client")
        assertEquals(DraftAttachments(), store.snapshot(claude.route).attachments)
        val newer = image.copy(id = "new")
        store.save(claude.route, listOf(newer), null)
        val cold = File(root, "cold")
        live.copyRecursively(cold)
        val restored = DraftAttachmentStore(cold)
        assertEquals(DraftAttachments(listOf(newer, image), doc), restored.load(claude.route))
        assertEquals(restored.load(claude.route), restored.snapshot(claude.route).attachments)
        store.confirmHistory(claude.route, "client")
        assertEquals(listOf(newer), store.snapshot(claude.route).attachments.images)
        assertFalse(live.walk().any { it.name == "inflight" })
    }

    @Test fun disabledDraftPersistencePreservesRecoveredPayloadUntilHandled() = temporary { root ->
        val live = File(root, "live")
        val store = DraftAttachmentStore(live)
        store.setPersistenceEnabled(claude.route, false)
        store.beginSend(claude.route, "op", listOf(image), null)
        val cold = File(root, "cold")
        live.copyRecursively(cold)
        val second = DraftAttachmentStore(cold)
        assertEquals(listOf(image), second.setPersistenceEnabled(claude.route, false).attachments.images)
        second.save(claude.route, listOf(image, image.copy(id = "ordinary")), null)
        val again = File(root, "again")
        cold.copyRecursively(again)
        val third = DraftAttachmentStore(again)
        assertEquals(listOf(image), third.setPersistenceEnabled(claude.route, false).attachments.images)
        third.beginSend(claude.route, "retry", listOf(image), null)
        third.completeSend(claude.route, "retry")
        assertFalse(again.walk().any { it.isFile })
    }

    @Test fun daemonRecoveryAndClaudeHistoryRespectCloneIdentity() {
        for (native in listOf(claude.engine, codex.engine, EngineKind.CODEX, EngineKind.CLAUDE)) {
            assertTrue(restartAffects(native, native))
            assertFalse(restartAffects(EngineKind.HUB, native))
        }
        assertFalse(restartAffects(codex.engine, EngineKind.CODEX))
        assertTrue(restartAffects(EngineKind.HUB, EngineKind.of("ag_fixture")))
        assertEquals("session/history", historyMethod(claude.engine))
        assertEquals("sessions/load", historyMethod(EngineKind.of("ag_fixture")))
    }

    @Test fun lostReceiptRemainsSeparateFromExplicitRejection() {
        assertTrue(awaitingSubmitReceipt("turn/start", TimeoutException()))
        assertTrue(awaitingSubmitReceipt("turn/start", IllegalStateException("daemon disconnected")))
        assertFalse(awaitingSubmitReceipt("turn/start", CliRpcException(-32000, "rejected", null)))
        assertFalse(awaitingSubmitReceipt("turn/start", IllegalStateException("请求未发送：发送队列已满")))
        assertTrue(TurnFailedAfterDeliveryException::class.java.isAssignableFrom(SubmitResultUnknown::class.java))
    }

    @Test fun interruptBeforeDispatchPreventsSubmissionAndAfterDispatchWaitsForReceipt() = runBlocking {
        val handles = mutableMapOf<ConversationKey, PendingSubmit>()
        val preparing = PendingSubmit()
        assertTrue(preparing.cancelBeforeDispatch())
        assertThrows(IllegalStateException::class.java) { preparing.dispatch() }
        lateinit var cancellation: Deferred<Boolean>
        handles.withSubmission(claude) { submission ->
            submission.dispatch()
            cancellation = async(start = CoroutineStart.UNDISPATCHED) { submission.cancelBeforeDispatch() }
            assertFalse(cancellation.isCompleted)
        }
        assertFalse(cancellation.await())
        assertTrue(handles.isEmpty())
    }

    @Test fun targetedForkChecksEarlierPagesAndRejectsMissingNode() = runBlocking {
        suspend fun lookup(target: String) = requireForkTarget(target) { cursor ->
            val id = if (cursor == null) "recent" else "older"
            id.takeIf { it == target } to "previous"
        }
        assertEquals("older", lookup("older"))
        assertTrue(runCatching { lookup("missing") }.exceptionOrNull()?.message.orEmpty().contains("历史节点未找到"))
    }

    @Test fun claudeHistoryDocumentRequiresReadableVerifiedBytes() = temporary { dir ->
        val store = MessageImageStore(dir)
        val history = JSONObject("""{"uuid":"msg","message":{"content":[{"type":"document","title":"note.txt","mimeType":"text/plain"}]}}""")
        val message = checkNotNull(claudeUserMessage(history))
        assertEquals(doc.name, message.documents.single().name)
        assertTrue(assertThrows(IllegalStateException::class.java) { store.restoreDocuments(claude, message) }.message!!.contains(doc.name))
        val refs = store.saveDocuments(claude, message.id, listOf(doc))
        assertEquals(listOf(doc), MessageImageStore(dir).restoreDocuments(claude, message))
        dir.walk().single { it.name == refs.single().sha256 }.writeText("wrong")
        assertThrows(IllegalStateException::class.java) { store.restoreDocuments(claude, message) }
    }

    @Test fun diskPurgeKeepsSharedBlobUntilLastOwnerIsRemoved() = temporary { root ->
        val images = File(root, "images")
        val plans = File(root, "plans")
        val drafts = File(root, "drafts")
        val store = MessageImageStore(images)
        val message = store.retain(claude, TimelineItem.UserMessage("msg", "", images = listOf(image.messageImage())))
        store.copyConversationImages(claude, codex, listOf(message.id))
        val plan = message.copy(executionPlan = ExecutionPlanOutput(listOf(PlanStep("build", "completed"))))
        ExecutionPlanStore(plans).save(claude, plan)
        DraftAttachmentStore(drafts).beginSend(claude.route, "op", listOf(image), doc)
        MessageImageStore(images).purgeEngine(claude.engine.id)
        ExecutionPlanStore(plans).purgeEngine(claude.engine.id)
        val cold = File(root, "cold")
        drafts.copyRecursively(cold)
        DraftAttachmentStore(cold).purgeEngine(claude.engine.id)
        assertFalse(cold.walk().any { it.isFile })
        assertNull(ExecutionPlanStore(plans).restore(claude, message).executionPlan)
        assertEquals(0, store.loadAttachments(codex, message.copy(images = emptyList())).missingCount)
        MessageImageStore(images).purgeEngine(codex.engine.id)
        assertFalse(store.file(message.images.single())!!.exists())
    }

    @Test fun duplicateAndStaleTerminalsNeverClaimCurrentTurn() {
        val tracker = HubTurnTracker()
        tracker.markAccepted(claude, "one", "t1")
        assertTrue(tracker.claimTerminal(claude, "t1"))
        assertFalse(tracker.claimTerminal(claude, "t1"))
        tracker.markAccepted(claude, "two", "t2")
        assertFalse(tracker.markAccepted(claude, "one", "t1"))
        assertFalse(tracker.claimTerminal(claude, "t1"))
        assertFalse(tracker.claimTerminal(claude, null))
        assertTrue(tracker.claimTerminal(claude, "t2"))
    }

    @Test fun preparingDelegationCancellationRepliesOnceAndFailedInterruptRemainsUnconfirmed() = runBlocking {
        val replies = mutableListOf<String>()
        val preparing = DelegationCoordinator.Preparing(claude, "req") { replies.add(it) }
        preparing.job = Job()
        preparing.cancel()
        preparing.fail("late load failure")
        assertEquals(1, replies.size)
        assertTrue(preparing.job.isCancelled)
        assertEquals("RPC disconnected", interruptDelegatedChild { error("RPC disconnected") })
        assertNull(interruptDelegatedChild {})
    }

    @Test fun structuredDecisionsRequireCorrectPayload() {
        val question = PendingRequest.UserInput(claude.engine, "q", claude, emptyList())
        val form = PendingRequest.Elicitation(claude.engine, "f", claude, "form",
            JSONObject().put("requestedSchema", JSONObject()))
        assertFalse(compatibleDecision(question, Decision.Allow))
        assertFalse(compatibleDecision(form, Decision.Allow))
        assertTrue(compatibleDecision(question, Decision.Answers(mapOf("q" to listOf("yes")))))
        assertTrue(compatibleDecision(form, Decision.FormSubmit(JSONObject())))
        assertTrue(compatibleDecision(form, Decision.Deny("skip")))
    }
}
