package varro.server

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import varro.protocol.*

/** Bounds mirror shared/side-question.ts. Side questions never enter the session inbox. */
internal object OpenCodeV2SideQuestions {
    const val MAX_QUESTION_LENGTH = 8_000
    const val MAX_ANSWER_LENGTH = 64_000
    const val MAX_TURNS = 12
    const val MAX_CONTEXT_LENGTH = 128_000
    const val TIMEOUT_MS = 185_000L

    fun prompt(input: JsonObject): String {
        val question = input.text("question")
        require(input.keySet().all { it in setOf("question", "context", "history") } && question != null && validContext(input)) {
            "Invalid side question"
        }
        require(question.length <= MAX_QUESTION_LENGTH) {
            "The question is ${count(question.length)} characters; the limit is 8,000. Shorten it."
        }
        val history = if (input.has("history")) input.arr("history") else com.google.gson.JsonArray()
        require(history != null && history.size() < MAX_TURNS) { "Invalid side-question history" }
        val prompt = formatted(question, input.str("context"))
        var contextLength = prompt.length.toLong()
        val turns = history.map { value ->
            val turn = value.asObjectOrNull()
            val previousQuestion = turn.text("question")
            val answer = turn.text("answer")
            require(turn != null && turn.keySet().all { it in setOf("question", "context", "answer") } &&
                validContext(turn) && previousQuestion != null && previousQuestion.length <= MAX_QUESTION_LENGTH &&
                answer != null && answer.length <= MAX_ANSWER_LENGTH) { "Invalid side-question history" }
            contextLength += formatted(previousQuestion, turn.str("context")).length.toLong() + answer.length
            turn
        }
        require(contextLength <= MAX_CONTEXT_LENGTH) {
            if (turns.isEmpty()) "The question and its context are ${count(contextLength)} characters; the limit is 128,000. Remove large attachments or turn off the current file in the composer."
            else "This side conversation is full at 128,000 characters. Close it and start another."
        }
        return buildList {
            add("The user is asking a quick side question about the conversation so far.")
            add("Answer directly and concisely in Markdown from what you already know.")
            add("Do not call any tools and do not take any actions.")
            add("File and line references do not imply file contents. Use only included text or existing conversation context, and do not claim to read files.")
            if (turns.isNotEmpty()) {
                add("This is a follow-up in a side conversation. Its earlier questions and answers, oldest first:")
                add(Json.stringify(turns))
                add("These earlier side questions and answers take priority over the main conversation. When the follow-up refers to something said earlier, look for it here first, and use the main conversation only if it is not here.")
                add("Answer the following follow-up:")
            }
            add("")
            add(prompt.trim())
        }.joinToString("\n")
    }

    private fun validContext(input: JsonObject) = !input.has("context") || input.str("context") != null
    private fun formatted(question: String, context: String?) = if (context.isNullOrEmpty()) question else "$question\n\n$context"
    private fun count(value: Number) = java.text.NumberFormat.getIntegerInstance(java.util.Locale.US).format(value)

    fun answer(value: JsonElement): JsonObject {
        val text = value.asObjectOrNull().text("text")
        check(text != null) { "OpenCode returned no answer. Side questions cannot run tools." }
        check(text.length <= MAX_ANSWER_LENGTH) { "The side-question answer was too long. Try a narrower question." }
        return Json.obj("text" to text.trim())
    }
}
