package com.galiais.agent

import com.galiais.agent.engine.DraftAttachmentStore
import com.galiais.agent.engine.DraftAttachments
import com.galiais.agent.engine.ImageAttachment
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.PendingClaudeDocument
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.ui.ChatTopBarStatus
import com.galiais.agent.ui.ChatSearchMatch
import com.galiais.agent.ui.ComposerPrimaryAction
import com.galiais.agent.ui.FileChangeSummary
import com.galiais.agent.ui.SendBlockReason
import com.galiais.agent.ui.TurnBlock
import com.galiais.agent.ui.computeApprovalDockBudget
import com.galiais.agent.ui.computeChatTopBarStatus
import com.galiais.agent.ui.computeComposerState
import com.galiais.agent.ui.findTurnSearchMatches
import com.galiais.agent.ui.formatMultiImageImportNotice
import com.galiais.agent.ui.mergeDraftAttachmentImages
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ChatComposerAndDraftTest {
    @Test fun approvalDockWithoutRequestsLeavesPlanAndComposerUncapped() {
        for (height in listOf(140f, 180f, 240f, 300f, 700f)) {
            for (hasLivePlan in listOf(false, true)) {
                val budget = computeApprovalDockBudget(height, hasRequests = false, hasLivePlan = hasLivePlan)
                assertNull(budget.maxPlanHeightDp)
                assertNull(budget.maxComposerHeightDp)
                assertEquals(0f, budget.guaranteedApprovalHeightDp, 0f)
            }
        }
    }

    @Test fun approvalDockIgnoresNonPositiveOrNonFiniteHeight() {
        for (height in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            for (hasLivePlan in listOf(false, true)) {
                val budget = computeApprovalDockBudget(height, hasRequests = true, hasLivePlan = hasLivePlan)
                assertNull(budget.maxPlanHeightDp)
                assertNull(budget.maxComposerHeightDp)
                assertEquals(0f, budget.guaranteedApprovalHeightDp, 0f)
            }
        }
    }

    @Test fun approvalDockReservesUsableHeightFromTinyThroughSpaciousScreens() {
        for (height in listOf(0.001f, 1f, 140f, 180f, 240f, 300f, 700f, 10_000f, Float.MAX_VALUE)) {
            for (hasLivePlan in listOf(false, true)) {
                val budget = computeApprovalDockBudget(height, hasRequests = true, hasLivePlan = hasLivePlan)
                val planMax = requireNotNull(budget.maxPlanHeightDp)
                val composerMax = requireNotNull(budget.maxComposerHeightDp)
                val context = "height=$height, hasLivePlan=$hasLivePlan"
                assertTrue(context, planMax in 0f..88f)
                assertTrue(context, composerMax > 0f && composerMax <= 180f)
                if (!hasLivePlan) assertEquals(0f, planMax, 0f)
                assertTrue(context, planMax + composerMax <= height * 0.56f)
                assertTrue(context, budget.guaranteedApprovalHeightDp > 0f)
                val minimumApprovalShare = if (hasLivePlan) 0.44f else 0.56f
                assertTrue(context, budget.guaranteedApprovalHeightDp >= height * minimumApprovalShare)
                assertEquals(height - planMax - composerMax, budget.guaranteedApprovalHeightDp, 0f)
            }
        }
    }

    @Test fun spaciousApprovalDockCapsPlanAndComposerAtTheirAbsoluteLimits() {
        for (hasLivePlan in listOf(false, true)) {
            val budget = computeApprovalDockBudget(700f, hasRequests = true, hasLivePlan = hasLivePlan)
            assertEquals(if (hasLivePlan) 88f else 0f, requireNotNull(budget.maxPlanHeightDp), 0f)
            assertEquals(180f, requireNotNull(budget.maxComposerHeightDp), 0f)
            assertEquals(if (hasLivePlan) 432f else 520f, budget.guaranteedApprovalHeightDp, 0f)
        }
    }

    @Test fun draftsRemainEditableWhilePrerequisitesArePending() {
        val cases = listOf(
            computeComposerState(runtimeReady = false, hasText = true) to SendBlockReason.RUNTIME_NOT_READY,
            computeComposerState(sessionLoaded = false, hasText = true) to SendBlockReason.SESSION_LOADING,
            computeComposerState(needsTrust = true, hasText = true) to SendBlockReason.NEEDS_TRUST,
            computeComposerState(awaitingApproval = true, hasText = true) to SendBlockReason.APPROVAL_PENDING,
            computeComposerState(reverting = true, hasText = true) to SendBlockReason.REVERTING,
        )
        cases.forEach { (state, reason) ->
            assertTrue(state.canEditDraft)
            assertFalse(state.canSendPrimary)
            assertFalse(state.canQueue)
            assertEquals(reason, state.blockReason)
            assertFalse(state.blockBannerText.isNullOrBlank())
        }
        val missing = computeComposerState(pluginDriverMissing = true, hasText = true)
        assertFalse(missing.canEditDraft)
        assertFalse(missing.canSendPrimary)
        assertEquals(SendBlockReason.PLUGIN_DRIVER_MISSING, missing.blockReason)
    }

    @Test fun unavailableProvidersBlockBothNormalAndSteeredSubmissions() {
        for (running in listOf(false, true)) {
            val deleted = computeComposerState(providerDeleted = true, running = running, canSteerMode = running, hasText = true)
            val disabled = computeComposerState(providerDisabled = true, running = running, canSteerMode = running, hasImages = true)
            assertEquals(SendBlockReason.PROVIDER_DELETED, deleted.blockReason)
            assertEquals(SendBlockReason.PROVIDER_DISABLED, disabled.blockReason)
            for (state in listOf(deleted, disabled)) {
                assertTrue(state.canEditDraft)
                assertFalse(state.canSendPrimary)
                assertFalse(state.canQueue)
                assertTrue(state.blockBannerText!!.contains("切换"))
            }
        }
    }

    @Test fun primaryActionAndLabelFollowTheDraftIntent() {
        val send = computeComposerState(hasText = true)
        assertEquals(ComposerPrimaryAction.SEND, send.primaryAction)
        assertEquals("发送", send.primaryLabel)
        assertTrue(send.canSendPrimary)
        val steer = computeComposerState(running = true, canSteerMode = true, hasText = true)
        assertEquals(ComposerPrimaryAction.STEER, steer.primaryAction)
        assertEquals("引导", steer.primaryLabel)
        assertTrue(steer.canSendPrimary)
        val resend = computeComposerState(editingPreviousMessage = true, hasText = true)
        assertEquals(ComposerPrimaryAction.RESEND, resend.primaryAction)
        assertEquals("重发", resend.primaryLabel)
        assertTrue(resend.canSendPrimary)
        assertEquals("重发", computeComposerState(editingPreviousMessage = true, canSteerMode = true, running = true).primaryLabel)
        val interrupt = computeComposerState(running = true, hasText = true)
        assertEquals(ComposerPrimaryAction.INTERRUPT, interrupt.primaryAction)
        assertEquals(SendBlockReason.RUNNING_NO_STEER, interrupt.blockReason)
        assertFalse(interrupt.canSendPrimary)
    }

    @Test fun queueSupportsAnyRunningTextDraftAndRejectsBlockedStates() {
        assertTrue(computeComposerState(running = true, canSteerMode = true, hasText = true).canQueue)
        assertTrue(computeComposerState(running = true, canSteerMode = false, hasText = true).canQueue)
        val blocked = listOf(
            computeComposerState(hasText = true),
            computeComposerState(canSteerMode = true, hasText = true),
            computeComposerState(running = true, canSteerMode = true),
            computeComposerState(running = true, canSteerMode = true, hasImages = true),
            computeComposerState(running = true, canSteerMode = true, hasText = true, hasImages = true),
            computeComposerState(running = true, canSteerMode = true, hasText = true, hasDocument = true),
            computeComposerState(running = true, canSteerMode = true, hasText = true, awaitingApproval = true),
            computeComposerState(running = true, canSteerMode = true, hasText = true, runtimeReady = false),
            computeComposerState(running = true, canSteerMode = true, hasText = true, submitting = true),
            computeComposerState(running = true, editingPreviousMessage = true, hasText = true),
        )
        blocked.forEach { assertFalse(it.canQueue) }
    }

    @Test fun attachmentsAloneCanBeSentButEmptyDraftsCannot() {
        assertTrue(computeComposerState(hasDocument = true).canSendPrimary)
        assertTrue(computeComposerState(hasImages = true).canSendPrimary)
        assertEquals(SendBlockReason.EMPTY_PAYLOAD, computeComposerState().blockReason)
        assertFalse(computeComposerState().canSendPrimary)
        assertFalse(computeComposerState(hasDocument = true, submitting = true).canSendPrimary)
    }

    @Test fun topBarReportsWaitingInsteadOfRunningDuringApproval() {
        assertEquals(ChatTopBarStatus.AWAITING_APPROVAL, computeChatTopBarStatus(true, true, false, false))
        assertEquals(ChatTopBarStatus.RUNNING, computeChatTopBarStatus(true, false, false, false))
        assertEquals(ChatTopBarStatus.IDLE, computeChatTopBarStatus(false, false, false, false))
        assertEquals(ChatTopBarStatus.PROVIDER_DELETED, computeChatTopBarStatus(false, false, true, false))
        assertEquals(ChatTopBarStatus.PROVIDER_DISABLED, computeChatTopBarStatus(false, false, false, true))
        assertEquals(ChatTopBarStatus.AWAITING_APPROVAL, computeChatTopBarStatus(true, true, true, false))
    }

    private inline fun withStore(block: (File, DraftAttachmentStore) -> Unit) {
        val directory = Files.createTempDirectory("composer-draft-test").toFile()
        try { block(directory, DraftAttachmentStore(directory)) }
        finally { directory.deleteRecursively() }
    }

    private fun image(id: String, bytes: ByteArray = ByteArray(256) { it.toByte() }) = ImageAttachment(
        id, "图 $id.png", "image/png", Base64.getEncoder().encodeToString(bytes), bytes.size,
    )

    @Test fun multipleImagesAndPdfSurviveStoreRecreationWithBinaryFidelity() = withStore { directory, store ->
        val route = "claude/../../unsafe?会话"
        val images = listOf(image("one"), image("two", byteArrayOf(0, -1, 1, 127, -128, 42)))
        val pdfBytes = "%PDF-1.7\n".toByteArray() + byteArrayOf(0, -1, 5, 10)
        val pdf = PendingClaudeDocument("设计.pdf", "application/pdf", Base64.getEncoder().encodeToString(pdfBytes), true)
        store.save(route, images, pdf)
        val savedDir = directory.listFiles()!!.single()
        assertTrue(savedDir.name.matches(Regex("[a-f0-9]{64}")))
        val manifestText = File(savedDir, "manifest.json").readText()
        val manifest = JSONObject(manifestText)
        assertFalse(manifestText.contains(images.first().base64))
        images.forEachIndexed { index, original ->
            val entry = manifest.getJSONArray("images").getJSONObject(index)
            assertArrayEquals(Base64.getDecoder().decode(original.base64), File(savedDir, entry.getString("fileName")).readBytes())
        }
        assertArrayEquals(pdfBytes, File(savedDir, manifest.getJSONObject("document").getString("fileName")).readBytes())
        assertEquals(DraftAttachments(images, pdf), DraftAttachmentStore(directory).load(route))
        store.clear(route)
        assertEquals(DraftAttachments(), store.load(route))
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test fun unicodeTextDocumentsRoundTripAndReplacingAStagingSetCleansOldFiles() = withStore { directory, store ->
        val text = PendingClaudeDocument("spec.md", "text/plain", "# 设计\n你好 🌍\n\u0000end\r\n", false)
        store.save("route", listOf(image("old")), text)
        assertEquals(text, store.load("route").document)
        val replacement = text.copy(name = "updated.md", data = "new draft")
        store.save("route", emptyList(), replacement)
        val savedDir = directory.listFiles()!!.single()
        assertEquals(2, savedDir.listFiles()!!.size)
        assertEquals(DraftAttachments(document = replacement), store.load("route"))
        store.save("route", emptyList(), null)
        assertEquals(DraftAttachments(), store.load("route"))
    }

    @Test fun routesAreIsolatedAndMissingOrCorruptManifestsAreHarmless() = withStore { directory, store ->
        assertEquals(DraftAttachments(), store.load("missing"))
        val first = image("a")
        store.save("a", listOf(first), null)
        val firstDir = directory.listFiles()!!.single()
        store.save("b", listOf(image("b")), null)
        File(firstDir, "manifest.json").writeText("{broken")
        assertEquals(DraftAttachments(), store.load("a"))
        assertEquals("b", store.load("b").images.single().id)
        File(firstDir, "manifest.json").delete()
        assertEquals(DraftAttachments(), store.load("a"))
        store.clear("a")
        assertEquals("b", store.load("b").images.single().id)
        store.save("a", listOf(first), null)
        assertEquals(listOf(first), store.load("a").images)
    }

    @Test fun missingAndCorruptPayloadsDoNotDiscardOtherAttachments() = withStore { directory, store ->
        val doc = PendingClaudeDocument("notes.txt", "text/plain", "keep me", false)
        store.save("route", listOf(image("missing"), image("corrupt"), image("intact")), doc)
        val savedDir = directory.listFiles()!!.single()
        val manifest = JSONObject(File(savedDir, "manifest.json").readText())
        val entries = manifest.getJSONArray("images")
        File(savedDir, entries.getJSONObject(0).getString("fileName")).delete()
        File(savedDir, entries.getJSONObject(1).getString("fileName")).writeText("corrupt bytes")
        assertEquals(DraftAttachments(listOf(image("intact")), doc), store.load("route"))
        File(savedDir, manifest.getJSONObject("document").getString("fileName")).delete()
        assertNull(store.load("route").document)
    }

    @Test fun failedSaveLeavesThePreviouslyCommittedDraftReadable() = withStore { directory, store ->
        val original = listOf(image("saved"))
        store.save("route", original, null)
        try {
            store.save("route", listOf(image("written-first"), image("broken").copy(base64 = "a")), null)
            fail("Invalid Base64 must reject the replacement")
        } catch (_: IllegalArgumentException) {
            assertEquals(original, DraftAttachmentStore(directory).load("route").images)
            assertEquals(2, directory.listFiles()!!.single().listFiles()!!.size)
        }
    }

    @Test fun oversizedManifestsAndMoreThanFourDiskImagesAreRejectedBeforeLoadingPayloads() = withStore { directory, store ->
        store.save("route", listOf(image("one")), null)
        val manifestFile = File(directory.listFiles()!!.single(), "manifest.json")
        val manifest = JSONObject(manifestFile.readText())
        RandomAccessFile(manifestFile, "rw").use { it.setLength(256 * 1024L + 1) }
        assertEquals(DraftAttachments(), store.load("route"))
        val images = manifest.getJSONArray("images")
        repeat(DraftAttachmentStore.MAX_IMAGES) { images.put(JSONObject(images.getJSONObject(0).toString()).put("id", "extra-$it")) }
        manifestFile.writeText(manifest.toString())
        assertEquals(DraftAttachments(), store.load("route"))
    }

    @Test fun oversizedDiskDocumentsAndImagesAreSkippedWithoutDiscardingIntactPayloads() {
        for ((pdf, limit) in listOf(true to 7_000_000L, false to 512 * 1024L)) withStore { directory, store ->
            val doc = PendingClaudeDocument("draft", if (pdf) "application/pdf" else "text/plain", if (pdf) "cGRm" else "text", pdf)
            val intact = image("intact")
            store.save("route", listOf(intact), doc)
            val savedDir = directory.listFiles()!!.single()
            val manifest = JSONObject(File(savedDir, "manifest.json").readText())
            // Sparse files exercise the pre-allocation bound without allocating a giant test array.
            val documentFile = File(savedDir, manifest.getJSONObject("document").getString("fileName"))
            RandomAccessFile(documentFile, "rw").use { it.setLength(limit + 1) }
            assertEquals(DraftAttachments(listOf(intact)), store.load("route"))
            val imageFile = File(savedDir, manifest.getJSONArray("images").getJSONObject(0).getString("fileName"))
            RandomAccessFile(imageFile, "rw").use { it.setLength(Int.MAX_VALUE.toLong() + 1) }
            assertEquals(DraftAttachments(), store.load("route"))
        }
    }

    @Test fun saveRejectsImageCountAndPayloadLimitsWithoutReplacingTheCommittedDraft() = withStore { directory, store ->
        val original = store.save("route", listOf(image("saved")), null)
        fun rejected(images: List<ImageAttachment> = emptyList(), document: PendingClaudeDocument? = null) {
            assertThrows(IllegalArgumentException::class.java) { store.save("route", images, document) }
            assertEquals(original, store.snapshot("route"))
            assertEquals(original.attachments, DraftAttachmentStore(directory).load("route"))
        }
        rejected(images = List(DraftAttachmentStore.MAX_IMAGES + 1) { image("$it") })
        rejected(images = listOf(image("large").copy(base64 = "A".repeat(4_500_001))))
        rejected(document = PendingClaudeDocument("large.pdf", "application/pdf", "A".repeat(7_000_001), true))
        rejected(document = PendingClaudeDocument("large.txt", "text/plain", "x".repeat(512 * 1024 + 1), false))
        // UTF-8 bytes, rather than UTF-16 character count, determine the text ceiling.
        rejected(document = PendingClaudeDocument("unicode.txt", "text/plain", "界".repeat(174_763), false))
        val largeImage = image("total").copy(base64 = "AAAA".repeat(1_000_000))
        rejected(
            images = List(4) { largeImage.copy(id = "total-$it") },
            document = PendingClaudeDocument("total.pdf", "application/pdf", "A".repeat(1_000_000), true),
        )
        rejected(images = listOf(image("metadata").copy(name = "x".repeat(256 * 1024))))
        assertEquals(2, directory.listFiles()!!.single().listFiles()!!.size)
    }

    @Test fun multiImageImportAllowsUpToNineImagesAndFormatsOverflowAndErrorNotices() = withStore { _, store ->
        val nine = List(DraftAttachmentStore.MAX_IMAGES) { image("m-$it") }
        val saved = store.save("multi-route", nine, null)
        assertEquals(9, saved.attachments.images.size)

        assertNull(formatMultiImageImportNotice(addedCount = 3, overflowCount = 0, failedCount = 0, sizeSkippedCount = 0))
        val overflowMsg = formatMultiImageImportNotice(addedCount = 4, overflowCount = 2, failedCount = 0, sizeSkippedCount = 0)
        assertNotNull(overflowMsg)
        assertTrue(overflowMsg!!.contains("已添加 4 张图片"))
        assertTrue(overflowMsg.contains("忽略 2 张"))

        val failOnly = formatMultiImageImportNotice(addedCount = 0, overflowCount = 0, failedCount = 2, sizeSkippedCount = 1)
        assertNotNull(failOnly)
        assertTrue(failOnly!!.contains("跳过 1 张"))
        assertTrue(failOnly.contains("2 张读取失败"))
    }

    @Test fun successfulOldSendAndDelayedSaveCannotWipeANewerEditableDraft() = withStore { directory, store ->
        val sent = image("sent")
        val original = store.save("route", listOf(sent), null)
        val revisions = store.revisions("route")
        val sending = store.beginSend("route", "send-old", listOf(sent), null)
        assertTrue(sending.revision > original.revision)
        assertEquals(DraftAttachments(), sending.attachments)
        assertEquals(sending.revision, revisions.value)
        val recreated = DraftAttachmentStore(directory)
        val nextDoc = PendingClaudeDocument("next.txt", "text/plain", "newer draft", false)
        val next = recreated.save("route", listOf(image("next")), nextDoc, expectedRevision = sending.revision)
        assertEquals(next.revision, revisions.value)
        assertEquals(next, store.completeSend("route", "send-old"))
        assertEquals(next, store.save("route", emptyList(), null, expectedRevision = original.revision))
        assertEquals(next, store.completeSend("route", "send-old", listOf(sent)))
        assertEquals(next.attachments, recreated.load("route"))
    }

    @Test fun failedOldSendMergesBackWithoutClobberingNewerImagesOrDocument() = withStore { directory, store ->
        val old = image("old")
        val shared = image("shared")
        val oldDoc = PendingClaudeDocument("old.pdf", "application/pdf", "cGRm", true)
        store.save("route", listOf(old, shared), oldDoc)
        val sending = store.beginSend("route", "send-old", listOf(old, shared), oldDoc)
        val recreated = DraftAttachmentStore(directory)
        val revisedShared = shared.copy(name = "newer name.png")
        val nextDoc = PendingClaudeDocument("new.txt", "text/plain", "keep this", false)
        val next = recreated.save("route", listOf(image("next"), revisedShared), nextDoc, sending.revision)
        val revisions = recreated.revisions("route")
        val recovered = store.completeSend("route", "send-old", listOf(old, shared), oldDoc)
        val expected = DraftAttachments(listOf(image("next"), revisedShared, old), nextDoc)
        assertEquals(expected, recovered.attachments)
        assertTrue(recovered.revision > next.revision)
        assertEquals(recovered.revision, revisions.value)
        assertEquals(recovered, recreated.snapshot("route"))
        assertEquals(expected, recreated.load("route"))
        assertEquals(recovered, store.completeSend("route", "send-old", listOf(old, shared), oldDoc))
    }

    @Test fun outOfOrderCompletionsOnlyResolveTheirOwnPayloads() = withStore { _, store ->
        val first = image("first")
        val doc = PendingClaudeDocument("kept.pdf", "application/pdf", "cGRm", true)
        store.save("route", listOf(first), doc)
        val imageSend = store.beginSend("route", "images", listOf(first), null)
        assertEquals(DraftAttachments(document = doc), imageSend.attachments)
        val documentSend = store.beginSend("route", "document", emptyList(), doc)
        assertEquals(DraftAttachments(), documentSend.attachments)
        val newer = store.save("route", listOf(image("newer")), null, documentSend.revision)
        assertEquals(newer, store.completeSend("route", "unknown", listOf(first), doc))
        val recovered = store.completeSend("route", "document", failedDoc = doc)
        assertEquals(DraftAttachments(listOf(image("newer")), doc), recovered.attachments)
        assertEquals(recovered, store.completeSend("route", "images"))
        assertEquals(recovered, store.completeSend("route", "document", failedDoc = doc))
    }

    @Test fun migrateTransfersBothAttachmentKindsAndRetiresOldRouteAgainstDelayedWrites() = withStore { directory, store ->
        val doc = PendingClaudeDocument("stashed.pdf", "application/pdf", "cGRm", true)
        val from = store.save("old", listOf(image("stashed")), doc)
        val oldDir = directory.listFiles()!!.single()
        val oldRevisions = store.revisions("old")
        val target = store.save("replacement", listOf(image("target")), null)
        val migrated = store.migrateRoute("old", "replacement")
        assertEquals(DraftAttachments(listOf(image("target"), image("stashed")), doc), migrated.attachments)
        assertTrue(migrated.revision > target.revision)
        assertTrue(oldRevisions.value > from.revision)
        assertFalse(oldDir.exists())
        assertEquals(DraftAttachments(), store.snapshot("old").attachments)
        assertEquals(DraftAttachments(), store.load("old"))
        assertEquals(DraftAttachments(), store.save("old", from.attachments.images, doc, from.revision).attachments)
        assertEquals(DraftAttachments(), DraftAttachmentStore(directory).save("old", listOf(image("late")), doc).attachments)
        store.setPersistenceEnabled("old", true)
        assertFalse(oldDir.exists())
        assertEquals(migrated.attachments, DraftAttachmentStore(directory).load("replacement"))
        assertEquals(migrated, store.migrateRoute("replacement", "replacement"))
    }

    @Test fun migratedInFlightOperationCanRecoverOnItsReplacementRoute() = withStore { _, store ->
        val sent = image("sent")
        val stashed = image("stashed")
        val doc = PendingClaudeDocument("stashed.txt", "text/plain", "retained", false)
        store.save("old", listOf(sent, stashed), doc)
        store.beginSend("old", "send", listOf(sent), null)
        store.migrateRoute("old", "new")
        assertEquals(DraftAttachments(), store.completeSend("old", "send", listOf(sent)).attachments)
        val recovered = store.completeSend("new", "send", listOf(sent))
        assertEquals(DraftAttachments(listOf(stashed, sent), doc), recovered.attachments)
        assertEquals(recovered, store.completeSend("new", "send", listOf(sent)))
    }

    @Test fun disabledPersistenceClearsDiskAndNeverHydratesAnOldDraftOnLaunch() = withStore { seededDirectory, seededStore ->
        seededStore.save("route", listOf(image("disk-only")), PendingClaudeDocument("old.txt", "text/plain", "old", false))
        val seededRoute = seededDirectory.listFiles()!!.single()
        withStore { directory, store ->
            seededRoute.copyRecursively(File(directory, seededRoute.name))
            // A new canonical base directory models a fresh process with no hydrated ledger.
            val disabled = store.setPersistenceEnabled("route", false)
            assertEquals(DraftAttachments(), disabled.attachments)
            assertEquals(DraftAttachments(), store.load("route"))
            assertEquals(DraftAttachments(), DraftAttachmentStore(directory).snapshot("route").attachments)
            assertTrue(directory.listFiles()!!.isEmpty())
            val memory = store.save("route", listOf(image("memory")), null, disabled.revision)
            assertEquals(memory.attachments, DraftAttachmentStore(directory).load("route"))
            assertTrue(directory.listFiles()!!.isEmpty())
            store.setPersistenceEnabled("route", true)
            assertEquals(memory.attachments, store.load("route"))
            store.setPersistenceEnabled("route", false)
            assertTrue(directory.listFiles()!!.isEmpty())
            assertEquals(memory.attachments, store.snapshot("route").attachments)
        }
    }

    private fun turn(
        id: String,
        user: String? = null,
        answer: String? = null,
        trace: List<TimelineItem> = emptyList(),
        files: List<FileChangeSummary> = emptyList(),
    ) = TurnBlock(
        id = id,
        userMessage = user?.let { TimelineItem.UserMessage("user-$id", it) },
        traceItems = trace,
        finalMessage = answer?.let { TimelineItem.AgentMessage("answer-$id", it) },
        trailingNotices = emptyList(), editedFiles = files, durationMs = null, inProgress = false,
    )

    @Test fun searchFindsUserAssistantAndToolTextCaseInsensitivelyInTurnOrder() {
        val blocks = listOf(
            turn("first", user = "Inspect the Widget", answer = "widget is present"),
            turn("second", answer = "The WIDGET looks good"),
            turn("third", trace = listOf(TimelineItem.ToolCall("tool", "read", "{}", "Found widget source", ItemStatus.COMPLETED))),
            turn("fourth", answer = "unrelated"),
        )
        val matches = findTurnSearchMatches(blocks, " wIdGeT ")
        assertEquals(listOf(0, 1, 2), matches.map { it.turnIndex })
        assertEquals(listOf("first", "second", "third"), matches.map { it.turnId })
        assertEquals(listOf("user-first", "answer-second", "tool"), matches.map { it.itemId })
        assertEquals("Inspect the Widget", matches.first().snippet)
        matches.forEach { assertTrue(it.snippet.contains("widget", ignoreCase = true)) }
        assertTrue(findTurnSearchMatches(blocks, "").isEmpty())
        assertTrue(findTurnSearchMatches(blocks, " \n\t ").isEmpty())
        assertTrue(findTurnSearchMatches(blocks, "absent").isEmpty())
    }

    @Test fun searchIncludesReasoningCommandSummariesOutputsAndEditedPaths() {
        val blocks = listOf(
            turn("reason", trace = listOf(TimelineItem.Reasoning("r", "raw", summaryParts = mapOf(0 to "Inspect Authentication")))),
            turn("command", trace = listOf(TimelineItem.CommandRun("c", "rg Auth", null, "authentication tests passed", 0, ItemStatus.COMPLETED, actionSummary = "Check Login"))),
            turn("file", files = listOf(FileChangeSummary("src/Authentication.kt", 2, 1, emptyList()))),
        )
        assertEquals(listOf("reason", "command", "file"), findTurnSearchMatches(blocks, "authentication").map { it.turnId })
        assertEquals(listOf("r", "c", null), findTurnSearchMatches(blocks, "authentication").map { it.itemId })
        assertEquals("command", findTurnSearchMatches(blocks, "login").single().turnId)
        assertEquals("command", findTurnSearchMatches(blocks, "rg auth").single().turnId)
        assertEquals("command", findTurnSearchMatches(blocks, "tests passed").single().turnId)
        assertEquals("file", findTurnSearchMatches(blocks, "SRC/").single().turnId)
    }

    @Test fun searchSnippetsStayNearTheMatchAndFlattenLineBreaks() {
        val matches = findTurnSearchMatches(listOf(turn("long", answer = "before ".repeat(60) + "Needle\ncontext " + "after ".repeat(60))), "needle")
        val snippet = matches.single().snippet
        assertTrue(snippet.startsWith("…"))
        assertTrue(snippet.endsWith("…"))
        assertTrue(snippet.contains("Needle context"))
        assertFalse(snippet.contains('\n'))
        assertTrue(snippet.length < 130)
        assertEquals("answer-long", matches.single().itemId)
    }

    @Test fun nineImageDraftSurvivesMergeAutoSaveReloadAndFailedSendRecovery() = withStore { directory, store ->
        val route = "codex/multi-image-9"
        val nineImages = (1..DraftAttachmentStore.MAX_IMAGES).map { i -> image("img-$i") }
        assertEquals(9, nineImages.size)

        // 1. 模拟自动保存回调（applyAttachmentSnapshot -> mergeDraftAttachmentImages），不得截断为 4 张
        val savedSnap = store.save(route, nineImages, null)
        val mergedAfterSave = mergeDraftAttachmentImages(
            localImages = nineImages,
            savedImages = savedSnap.attachments.images,
            baselineImages = emptyList(),
        )
        assertEquals(nineImages.map { it.id }, mergedAfterSave.map { it.id })

        // 2. 重建 Store 从磁盘重载 9 张草稿并再次合并，确认 9 张完整保留
        val reloaded = DraftAttachmentStore(directory).snapshot(route)
        val mergedAfterReload = mergeDraftAttachmentImages(
            localImages = emptyList(),
            savedImages = reloaded.attachments.images,
            baselineImages = emptyList(),
        )
        assertEquals(9, mergedAfterReload.size)
        assertEquals(nineImages.map { it.id }, mergedAfterReload.map { it.id })

        // 3. 本地删掉第 5 张并新增第 10 张，确认精确保留 9 张且不含已删项
        val editedLocal = mergedAfterReload.filterNot { it.id == "img-5" } + image("img-10")
        val mergedAfterEdit = mergeDraftAttachmentImages(
            localImages = editedLocal,
            savedImages = reloaded.attachments.images,
            baselineImages = mergedAfterReload,
        )
        assertEquals(9, mergedAfterEdit.size)
        assertFalse(mergedAfterEdit.any { it.id == "img-5" })
        assertTrue(mergedAfterEdit.any { it.id == "img-10" })
    }

    @Test fun searchSnippetsRemainSingleLineAndBoundedEvenForVeryLongQueries() {
        val longQuery = "needle".repeat(100)
        val match = findTurnSearchMatches(listOf(turn("long-query", user = "before\t  $longQuery\r\n after")), longQuery).single()
        assertEquals("user-long-query", match.itemId)
        assertTrue(match.snippet.length <= 128)
        assertFalse(Regex("\\s{2,}|[\\r\\n\\t]").containsMatchIn(match.snippet))
        assertTrue(match.snippet.endsWith("…"))
        assertNull(ChatSearchMatch(0, "legacy", "compatible").itemId)
    }
}
