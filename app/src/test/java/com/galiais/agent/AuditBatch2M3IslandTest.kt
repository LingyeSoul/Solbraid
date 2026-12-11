package com.galiais.agent

import android.app.Application
import android.content.Context
import android.view.View
import android.view.WindowManager
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.ElicitationField
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.engine.Question
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.island.AgentBubbleActivity
import com.galiais.agent.island.BubbleDrafts
import com.galiais.agent.island.DynamicIslandConfig
import com.galiais.agent.island.DynamicIslandOverlayController
import com.galiais.agent.island.DynamicIslandState
import com.galiais.agent.island.DynamicIslandStateProjector
import com.galiais.agent.island.IslandActivityVisibility
import com.galiais.agent.island.IslandPhase
import com.galiais.agent.island.supportsBubbleApproval
import java.lang.reflect.Proxy
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AuditBatch2M3IslandTest {
    private val a = ConversationKey(EngineKind.CODEX, "a")
    private val b = ConversationKey(EngineKind.CODEX, "b")

    @Test fun onlyDisplayedOwnerCanSubmitEvenWhenBothSessionsHaveDrafts() {
        val first = BubbleDrafts().edit(a, " draft A ")
        assertEquals(a, first.displayedSession(suggestedKey = b))
        assertNull(first.textToSend(b))
        val second = first.copy(ownerKey = b).edit(b, "draft B")
        assertNull(second.textToSend(a))
        assertEquals("draft B", second.textToSend(b))
        assertEquals("draft A", second.copy(ownerKey = a).textToSend(a))
    }

    @Test fun structuredRequestsRequireTheConversationForm() {
        val question = PendingRequest.UserInput(a.engine, 1, a, emptyList())
        val form = PendingRequest.Elicitation(a.engine, 2, a, "Name?", JSONObject(),
            schemaFields = listOf(ElicitationField("name", "Name")))
        assertFalse(question.supportsBubbleApproval())
        assertFalse(form.supportsBubbleApproval())
        assertTrue(PendingRequest.CommandApproval(a.engine, 3, a, "pwd", null, null).supportsBubbleApproval())
    }

    @Test fun expandedBubbleSurvivesUntilMainOpensOrTaskEnds() {
        val config = DynamicIslandConfig(bubblesEnabled = true)
        val state = DynamicIslandState(phase = IslandPhase.THINKING)
        val bubble = IslandActivityVisibility().changed(AgentBubbleActivity::class.java, started = true)
        assertTrue(bubble.anyVisible)
        assertEquals(1, bubble.bubbleActivityCount)
        assertTrue(bubble.shouldShowBubble(config, state))
        val both = bubble.changed(MainActivity::class.java, started = true)
        assertFalse(both.shouldShowBubble(config, state))
        assertFalse(both.changed(AgentBubbleActivity::class.java, started = false).shouldShowBubble(config, state))
        assertTrue(both.changed(MainActivity::class.java, started = false).shouldShowBubble(config, state))
        assertFalse(bubble.shouldShowBubble(config, DynamicIslandState(phase = IslandPhase.COMPLETED)))
    }

    @Test fun skippedAndAnsweredQuestionsYieldToAnotherRunningSession() {
        val question = TimelineItem.AgentMessage("message", "choose",
            questions = listOf(Question("q", "pick", "Which?", listOf("A"), false, false)))
        val idle = ConversationState(ConversationSummary(a, "A", "", null, 1))
        val running = ConversationState(ConversationSummary(b, "B", "", null, 2), running = true)
        fun project(message: TimelineItem.AgentMessage) = DynamicIslandStateProjector.project(
            conversations = mapOf(a to idle.copy(items = listOf(message)), b to running),
            requests = emptyList(), config = DynamicIslandConfig(), sessionObservedKeys = setOf(a),
        )
        assertEquals(IslandPhase.QUESTION, project(question).phase)
        for (answers in listOf(emptyMap(), mapOf("q" to listOf("A")))) {
            val state = project(question.copy(questionAnswers = answers))
            assertEquals(IslandPhase.THINKING, state.phase)
            assertEquals(b, state.conversationKey)
        }
    }

    @Test fun hidingDropsTheOnlyViewHolderEvenWhenTheWindowIsAlreadyDetached() {
        val app = Application()
        val controller = DynamicIslandOverlayController(app, {}, {}, {}, {}, {})
        val type = controller.javaClass
        val mount = type.getDeclaredField("mounted").apply { isAccessible = true }
        val hide = type.getDeclaredMethod("hideNow").apply { isAccessible = true }
        assertFalse(type.declaredFields.any {
            View::class.java.isAssignableFrom(it.type) || WindowManager::class.java.isAssignableFrom(it.type) ||
                WindowManager.LayoutParams::class.java.isAssignableFrom(it.type)
        })

        // Feed the real cleanup path a mounted tree using the project's mockable Android jar.
        for (alreadyDetached in listOf(false, true)) {
            var removals = 0
            val manager = Proxy.newProxyInstance(type.classLoader, arrayOf(WindowManager::class.java)) { _, method, _ ->
                check(method.name == "removeViewImmediate")
                removals++
                if (alreadyDetached) throw IllegalArgumentException("already detached")
                null
            }
            val constructor = mount.type.declaredConstructors.single().apply { isAccessible = true }
            val handles = constructor.parameterTypes.map { parameter ->
                when (parameter) {
                    type -> controller
                    WindowManager::class.java -> manager
                    WindowManager.LayoutParams::class.java -> WindowManager.LayoutParams()
                    else -> parameter.getConstructor(Context::class.java).newInstance(app)
                }
            }
            mount.set(controller, constructor.newInstance(*handles.toTypedArray()))
            hide.invoke(controller)
            hide.invoke(controller)
            assertEquals(1, removals)
            assertNull(mount.get(controller))
        }
    }
}
