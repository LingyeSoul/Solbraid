package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.Decision
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.engine.TimelineItem

val LocalAsyncQuestionAnswer = compositionLocalOf<((String, Map<String, List<String>>) -> Unit)?> { null }

internal fun TimelineItem.AgentMessage.hasPendingAsyncQuestion(): Boolean =
    questions.isNotEmpty() && questionAnswers == null

@Composable
internal fun AsyncQuestionCard(item: TimelineItem.AgentMessage) {
    val pending = item.hasPendingAsyncQuestion()
    val submit = LocalAsyncQuestionAnswer.current
    val request = remember(item.id, item.questions) {
        PendingRequest.UserInput(EngineKind.CODEX, item.id, null, item.questions, protocol = "codex_async")
    }
    Surface(Modifier.fillMaxWidth().testTag("async-question-${item.id}"), shape = D.shape(14.dp),
        color = G.surfaceSubtle, border = BorderStroke(D.borderWidth, G.border)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(when {
                pending -> "需要你的选择"
                item.questionAnswers?.isEmpty() == true -> "已跳过提问"
                else -> "已提交回答"
            }, style = MaterialTheme.typography.titleSmall, color = G.ink)
            if (pending && submit != null) {
                QuestionForm(request, onDecision = { decision ->
                    if (decision is Decision.Answers) submit(item.id, decision.values)
                }, enabled = !item.questionSubmitting)
            } else {
                item.questions.forEach { question ->
                    Text(question.text, style = MaterialTheme.typography.bodyMedium, color = G.ink)
                    val answer = item.questionAnswers?.get(question.id)?.joinToString("；")
                    if (!answer.isNullOrBlank()) Text(answer, style = MaterialTheme.typography.bodyMedium, color = G.accent)
                    else if (pending) question.options.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = G.inkMuted) }
                }
            }
        }
    }
}
