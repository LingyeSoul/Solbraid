package com.galiais.agent

import android.content.Intent
import com.galiais.agent.engine.ArtifactKind
import com.galiais.agent.engine.ChatArtifact
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.Question
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.island.DynamicIslandDesign
import com.galiais.agent.island.IslandCapabilityRefresh
import com.galiais.agent.island.IslandObservedQuestions
import com.galiais.agent.ui.ArtifactDocument
import com.galiais.agent.ui.ChatTimelinePrepCache
import com.galiais.agent.ui.NativeSvgSupport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class AuditBatch4M3Test {
    private fun key(id: String) = ConversationKey(EngineKind.CLAUDE, id)

    @Test fun preparedMigrationIsInvisibleUntilPublishedWithItsHandoff() {
        val old = key("before")
        val next = key("after")
        val items = listOf(TimelineItem.UserMessage("next-user", "hello"))
        val durations = emptyMap<String, Long>()
        ChatTimelinePrepCache.clearForTests()
        try {
            ChatTimelinePrepCache.computeSyncAndCache(old, items, durations, false)
            val prepared = ChatTimelinePrepCache.prepareMigration(items, durations, false)!!
            assertNotNull(ChatTimelinePrepCache.peek(old, items, durations, false))
            assertNull(ChatTimelinePrepCache.peek(next, items, durations, false))
            ChatTimelinePrepCache.publishMigration(old, next, prepared, mapOf("old-user" to true), mapOf("old-user" to "next-user"))
            assertNull(ChatTimelinePrepCache.peek(old, items, durations, false))
            assertSame(prepared.snapshot.turnBlocks, ChatTimelinePrepCache.peek(next, items, durations, false))
            assertEquals(mapOf("next-user" to true), ChatTimelinePrepCache.consumeMigratedHandoff(next)?.traceChoices)
            assertNull(ChatTimelinePrepCache.consumeMigratedHandoff(next))
        } finally {
            ChatTimelinePrepCache.clearForTests()
        }
    }

    @Test fun geometryFollowsNarrowDisplayAndCutoutPosition() {
        val folded = DynamicIslandDesign.computeLayoutMetrics(240f, 18f, 20f, 8f, true, 0)
        val rotated = DynamicIslandDesign.computeLayoutMetrics(640f, 18f, 20f, 8f, false, 12)
        assertEquals(216f, folded.expandedWidthDp, 0f)
        assertEquals(24f, folded.cutoutGapDp, 0f)
        assertTrue(folded.splitAroundCutout)
        assertFalse(rotated.splitAroundCutout)
        assertEquals(0f, rotated.cutoutGapDp, 0f)
        assertEquals(316f, rotated.expandedWidthDp, 0f)
        assertEquals(12f, rotated.topOffsetDp, 0f)
    }

    @Test fun observedQuestionsExpireOnDeletionAndAnswerAndHaveAFixedBudget() {
        val observed = IslandObservedQuestions()
        val question = TimelineItem.AgentMessage("m", "choose",
            questions = listOf(Question("q", "pick", "Which?", listOf("A"), false, false)))
        val conversations = (1..80).associate { n ->
            val k = key(n.toString())
            observed.observe(k)
            k to ConversationState(ConversationSummary(k, "title", "", null, 0L), items = listOf(question))
        }.toMutableMap()
        val retained = observed.update(conversations, null)
        assertEquals(64, retained.size)
        assertFalse(key("1") in retained)
        conversations.remove(key("79"))
        val k = key("80")
        assertEquals("Which?", observed.pendingText(conversations.getValue(k)))
        conversations[k] = conversations.getValue(k).copy(items = listOf(question.copy(questionAnswers = emptyMap())))
        assertEquals(retained - key("79") - k, observed.update(conversations, null))
    }

    @Test fun resumeBurstsCoalesceBeforeAndDuringCapabilityProbe() = runBlocking {
        val refresh = IslandCapabilityRefresh()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val refreshed = CompletableDeferred<Unit>()
        var calls = 0
        repeat(8) { refresh.request() }
        val worker = launch {
            refresh.collect {
                if (++calls == 1) {
                    started.complete(Unit)
                    release.await()
                } else refreshed.complete(Unit)
            }
        }
        try {
            withTimeout(5000) {
                started.await()
                repeat(8) { refresh.request() }
                release.complete(Unit)
                refreshed.await()
            }
            assertEquals(2, calls)
        } finally {
            worker.cancelAndJoin()
        }
    }

    @Test fun dynamicAndOversizedSvgFallBack() = runBlocking {
        assertTrue(NativeSvgSupport.canRenderNatively("<svg><path/></svg>"))
        assertNull(NativeSvgSupport.load("<svg><animate/></svg>"))
        assertNull(NativeSvgSupport.load("<svg>" + " ".repeat(256000) + "</svg>"))
    }

    @Test fun consoleTokensExpireAcrossPagesAndRerendersOfTheSameArtifact() {
        val first = ChatArtifact("a", "a", "A", ArtifactKind.HTML, "html", "A")
        val next = first.copy(id = "b")
        val doc = ArtifactDocument()
        val oldToken = doc.open(first, null)
        val nextToken = doc.open(next, null)
        assertFalse(doc.matches(oldToken, next))
        assertFalse(doc.matches(nextToken, first))
        assertTrue(doc.matches(nextToken, next))
        val rerender = doc.open(next, null)
        assertFalse(doc.matches(nextToken, next))
        assertTrue(doc.matches(rerender, next))
        doc.revoke()
        assertFalse(doc.matches(rerender, next))
    }

    @Test fun consumedShareSurvivesRecreationAndNewIntentStartsAnotherDelivery() {
        var deliveries = 0
        val original = SystemShareDelivery()
        original.consume(Intent.ACTION_VIEW) { fail("view intent treated as a share") }
        original.consume(Intent.ACTION_SEND) { deliveries++ }
        SystemShareDelivery(original.handled).consume(Intent.ACTION_SEND) { deliveries++ }
        assertEquals(1, deliveries)
        SystemShareDelivery().consume(Intent.ACTION_SEND_MULTIPLE) { deliveries++ }
        assertEquals(2, deliveries)
    }
}
