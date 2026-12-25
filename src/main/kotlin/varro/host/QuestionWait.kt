package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import varro.protocol.*
import java.sql.Connection
import java.sql.PreparedStatement

/**
 * Time of a step spent only waiting for question answers. Time when another tool ran or the model was
 * still streaming is work, so it is never part of the wait. Port of `question-wait.ts`.
 */
internal object QuestionWait {
    private const val QUESTION_TOOL = "question"
    /**
     * Nobody reads and answers a question faster than this. Steps with less time left after the model
     * stopped streaming are skipped, which spares the local report most of its tool result reads.
     */
    private const val MIN_WAIT_MS = 1_000L

    /** A call without an end was still open when the step ended. */
    data class Tool(val name: String?, val start: Long, val end: Long?)

    /** [info] with its wait as `time.questionWait`. The tools are read only when the step can have one. */
    fun apply(info: JsonObject, streamed: Long?, tools: () -> List<Tool>): JsonObject {
        val created = info.obj("time").long("created") ?: return info
        val completed = info.obj("time").long("completed") ?: return info
        return record(info, milliseconds(created, completed, streamed, tools))
    }

    fun record(info: JsonObject, wait: Long): JsonObject =
        if (wait <= 0) info else info.deepCopy().apply { obj("time")!!.addProperty("questionWait", wait) }

    private fun milliseconds(created: Long, completed: Long, streamed: Long?, tools: () -> List<Tool>): Long {
        if (completed - maxOf(created, streamed ?: created) < MIN_WAIT_MS) return 0
        fun clip(start: Long, end: Long) = (maxOf(start, created) to minOf(end, completed)).takeIf { it.second > it.first }
        val (questions, others) = tools().partition { it.name == QUESTION_TOOL }
        val waits = questions.mapNotNull { clip(it.start, it.end ?: completed) }
        if (waits.isEmpty()) return 0
        val work = others.mapNotNull { clip(it.start, it.end ?: completed) } + listOfNotNull(streamed?.let { clip(created, it) })
        return covered(waits + work) - covered(work)
    }

    private fun covered(intervals: List<Pair<Long, Long>>): Long {
        var total = 0L
        var until = Long.MIN_VALUE
        for ((start, end) in intervals.sortedBy { it.first }) {
            total += maxOf(0, end - maxOf(start, until))
            until = maxOf(until, end)
        }
        return total
    }

    /** The tools of a message that the server returned. */
    fun tools(parts: JsonArray?): List<Tool> = parts?.mapNotNull { value ->
        val part = value.asObjectOrNull()?.takeIf { it.str("type") == "tool" }
        val time = part.obj("state").obj("time")
        Tool(part.str("tool"), time.long("start") ?: return@mapNotNull null, time.long("end"))
    }.orEmpty()

    /** Reads the tools of a message in the local database. Only names and times cross the boundary. */
    class Reader(private val database: Connection, private val tables: Set<String>, private val maxPartBytes: Long) : AutoCloseable {
        private val statements = mutableMapOf<String, PreparedStatement>()
        private fun statement(sql: String) = statements.getOrPut(sql) { database.prepareStatement(sql) }

        fun tools(messageID: String, version: Int, inlineQuestion: Boolean): List<Tool> {
            val table = if (version == 1) "part" else "session_part"
            // Most messages ask nothing. Find the few that do without decoding every tool result.
            val asked = table in tables && statement(ASKED.getValue(table)).run {
                setString(1, messageID)
                setLong(2, maxPartBytes)
                executeQuery().use { it.next() }
            }
            val sql = TOOLS[if (asked) table else if (inlineQuestion) "inline" else return emptyList()]!!
            return statement(sql).run {
                setString(1, messageID)
                executeQuery().use { rows -> buildList {
                    while (rows.next()) {
                        val (name, ran, created, completed) = Json.parse(rows.getString(1) ?: continue).asJsonArray.toList()
                        add(Tool(name.takeIf { it.isJsonPrimitive }?.asString, number(ran) ?: number(created) ?: continue, number(completed)))
                    }
                } }
            }
        }

        override fun close() = statements.values.forEach(PreparedStatement::close)

        private fun number(value: JsonElement) = value.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong

        private companion object {
            // Name, run start, start without a recorded run (migrated V1 calls), end.
            const val V1_FIELDS = "'$.tool','$.state.time.start','$.state.time.start','$.state.time.end'"
            const val V2_FIELDS = "'$.name','$.time.ran','$.time.created','$.time.completed'"
            const val CONTAINS_QUESTION = "octet_length(p.data)<=? AND instr(p.data,'\"question\"')>0 AND json_valid(p.data) LIMIT 1"
            val ASKED = mapOf(
                "part" to "SELECT 1 FROM part p WHERE p.message_id=? AND $CONTAINS_QUESTION",
                "session_part" to "SELECT 1 FROM session_part p WHERE p.message_id=? AND p.type='tool' AND $CONTAINS_QUESTION",
            )
            val TOOLS = mapOf(
                "part" to "SELECT json_extract(p.data,$V1_FIELDS) FROM part p WHERE p.message_id=? AND CASE WHEN json_valid(p.data) THEN json_extract(p.data,'$.type') END='tool'",
                "session_part" to "SELECT CASE WHEN json_valid(p.data) THEN json_extract(p.data,$V2_FIELDS) END FROM session_part p WHERE p.message_id=? AND p.type='tool'",
                // Older V2 messages hold their tool calls inline instead of in session_part.
                "inline" to "SELECT json_extract(c.value,$V2_FIELDS) FROM session_message m,json_each(m.data,'$.content') c WHERE m.id=? AND CASE WHEN c.type='object' THEN json_extract(c.value,'$.type') END='tool'",
            )
        }
    }
}
