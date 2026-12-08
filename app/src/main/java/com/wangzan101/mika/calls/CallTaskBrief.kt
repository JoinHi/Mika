package com.wangzan101.mika.calls

import kotlinx.serialization.Serializable
import java.util.Collections

/** The owner's objective for a single outgoing call. It does not record a business outcome. */
@Serializable
data class CallTaskBrief(
    val goal: String,
    val questions: List<String> = emptyList(),
    val context: String = "",
    val constraints: String = "",
) {
    /** Validate before dialing and detach the pending call from any mutable form inputs. */
    fun validatedSnapshot(): CallTaskBrief {
        val normalizedGoal = goal.trim()
        val normalizedContext = context.trim()
        val normalizedConstraints = constraints.trim()
        requireCall(normalizedGoal.length in 1..MAX_GOAL_CHARS) { CallMsg.TASK_GOAL_LENGTH() }
        requireCall(questions.size <= MAX_QUESTIONS) { CallMsg.TASK_QUESTIONS_MAX() }
        val normalizedQuestions = questions.map(String::trim)
        requireCall(normalizedQuestions.all { it.length in 1..MAX_QUESTION_CHARS }) { CallMsg.TASK_QUESTION_LENGTH() }
        requireCall(normalizedContext.length <= MAX_CONTEXT_CHARS) { CallMsg.TASK_CONTEXT_MAX() }
        requireCall(normalizedConstraints.length <= MAX_CONSTRAINT_CHARS) { CallMsg.TASK_CONSTRAINTS_MAX() }
        return CallTaskBrief(normalizedGoal, Collections.unmodifiableList(normalizedQuestions),
            normalizedContext, normalizedConstraints)
    }

    override fun toString(): String = "CallTaskBrief(questions=${questions.size})"

    companion object {
        const val MAX_GOAL_CHARS = 400
        const val MAX_QUESTIONS = 8
        const val MAX_QUESTION_CHARS = 200
        const val MAX_CONTEXT_CHARS = 1_000
        const val MAX_CONSTRAINT_CHARS = 600
    }
}
