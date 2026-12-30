package varro.host

import com.google.gson.JsonObject
import varro.host.LocalSessionSummary.Companion.each
import varro.host.LocalSessionSummary.Companion.inputCharacters
import varro.host.LocalSessionSummary.Companion.part
import varro.host.LocalSessionSummary.Companion.summary
import varro.protocol.*
import java.sql.Connection
import java.sql.ResultSet

/** Split parts precede inline content. Ambiguous fork/revert histories stay API-owned. */
internal object LocalV2SessionSummary {
    private class Stored(var ordinal: Long = -1, val parts: MutableList<JsonObject> = mutableListOf())

    /** Only tools carry a projection. Other content is measured. */
    private val partColumns = "CASE WHEN data->>'$.type' = 'tool' THEN ${part("data", "$.name")} END AS data, data->>'$.type' AS kind, " +
        "CASE data->>'$.type' WHEN 'tool' THEN ${inputCharacters("data")} + " +
        "CASE data->>'$.state.status' WHEN 'streaming' THEN CASE json_type(data, '$.state.input') WHEN 'text' THEN length(data->>'$.state.input') ELSE 0 END " +
        "WHEN 'error' THEN coalesce(length(data->>'$.state.error.message'), 0) ELSE 0 END + " +
        "coalesce((SELECT sum(CASE WHEN item.type = 'object' AND item.value->>'$.type' = 'text' AND json_type(item.value, '$.text') = 'text' " +
        "THEN length(item.value->>'$.text') END) FROM json_each(data, '$.state.content') item), 0) " +
        "WHEN 'text' THEN length(data->>'$.text') WHEN 'reasoning' THEN length(data->>'$.text') END AS characters"
    private const val VALID_PART = "CASE type WHEN 'tool' THEN json_type(data, '$.name') = 'text' AND trim(data->>'$.name') <> '' " +
        "AND json_type(data, '$.state') = 'object' ELSE json_type(data, '$.text') = 'text' END"

    fun read(database: Connection, sessionID: String, budget: LocalSessionSummary.Budget, mixedContent: Boolean): SessionSummary.History? {
        fun columns(table: String) = HistoryDatabase.query(database, "PRAGMA table_info($table)") { it.getString("name") }.toSet()
        if (!columns("session_v2").containsAll(listOf("id", "parent_id", "fork_session_id", "revert", "tokens_input",
                "tokens_output", "tokens_reasoning", "tokens_cache_read", "tokens_cache_write")) ||
            !columns("session_message").containsAll(listOf("id", "session_id", "type", "seq", "data"))) return null
        val sessions = LocalSessionSummary.readSessions(database, sessionID, budget, "SELECT s.id,s.tokens_input,s.tokens_output,s.tokens_reasoning," +
            "s.tokens_cache_read,s.tokens_cache_write,s.fork_session_id,s.revert FROM session_v2 s", "session_v2") { row ->
            require(row.getString("fork_session_id") == null && row.getString("revert").let { it == null || it == "null" }) {
                "Fork or revert history requires the API"
            }
        }
        if (sessions.isEmpty()) return null
        val storedColumns = columns("session_part")
        require(storedColumns.isEmpty() || storedColumns.containsAll(listOf("message_id", "session_id", "ordinal", "type", "data"))) {
            "Unsupported stored-part schema"
        }
        // The session/message/ordinal index supplies stored parts in order without a temp sort.
        val storedRows = if (storedColumns.isEmpty()) null else database.prepareStatement("SELECT message_id,ordinal,type,$VALID_PART AS valid,$partColumns " +
            "FROM session_part WHERE session_id=? ORDER BY message_id,ordinal LIMIT ?")
        val fields = listOf("model", "time", "tokens", "cost", "outcome").joinToString(",") { "'$it',data->'$.$it'" }
        val messageRows = database.prepareStatement("SELECT id,type,json_object($fields,'summary',${summary("data")}) AS data," +
            "CASE type WHEN 'assistant' THEN json_array_length(data,'$.content') END AS inline_count," +
            "CASE WHEN type IN ('user','synthetic','compaction') THEN length(data->>'$.text') WHEN type='skill' THEN 16+coalesce(length(data->>'$.text'),0) " +
            "WHEN type='shell' THEN 16+coalesce(length(data->>'$.output.output'),0) END AS characters " +
            "FROM session_message WHERE session_id=? ORDER BY seq LIMIT ?")
        // Materialized, because json_each renders a part again for every reference to its value.
        val inlineRows = database.prepareStatement("WITH content(data) AS MATERIALIZED (SELECT part.value FROM session_message m " +
            "CROSS JOIN json_each(m.data,'$.content') part WHERE m.id=? AND m.session_id=?) SELECT $partColumns FROM content")
        return LocalSessionSummary.readTree(sessions, sessionID, budget) { owner ->
            val context = LocalSessionSummary.Context()
            fun content(row: ResultSet, value: JsonObject): JsonObject? {
                val tool = row.getString("kind") == "tool"
                if (row.getString("kind") in setOf("text", "reasoning", "tool")) context.add(if (tool) "tool" else "assistant", row.getLong("characters"))
                return value.takeIf { tool && SessionSummary.canEdit(it) }
            }
            val stored = linkedMapOf<String, Stored>()
            storedRows?.each(owner, budget.parts + 1) { row ->
                val value = budget.read(row.getString("data"), parts = 1)
                val type = row.getString("type")
                require(row.getString("kind") == type && type in setOf("text", "reasoning", "tool")) { "Unsupported stored part" }
                require(row.getInt("valid") == 1) { "Malformed stored part" }
                val entry = stored.getOrPut(row.getString("message_id")) { Stored() }
                val ordinal = row.getLong("ordinal")
                require(!row.wasNull() && row.getObject("ordinal") is Number && row.getDouble("ordinal") == ordinal.toDouble() &&
                    ordinal >= 0 && ordinal > entry.ordinal) { "Malformed stored part ownership or ordinal" }
                entry.ordinal = ordinal
                content(row, value)?.let(entry.parts::add)
            }
            val messages = mutableListOf<JsonObject>()
            var parent: String? = null
            messageRows.each(owner, budget.messages + 1) { row ->
                val inline = row.getInt("inline_count")
                val value = budget.read(row.getString("data"), parts = inline, messages = 1)
                val id = row.getString("id")
                val type = row.getString("type")
                val split = stored.remove(id)
                require(split == null || type == "assistant") { "Stored part has no owning assistant" }
                require(mixedContent || split == null || inline == 0) { "Mixed history on an older server requires the API" }
                val user = type in setOf("user", "synthetic", "compaction")
                val assistant = type in setOf("assistant", "shell", "skill") || type == "idle" && value.str("outcome") in setOf("failed", "interrupted")
                if (!user && !assistant) return@each
                if (type == "user") parent = id
                if (type != "assistant") context.add(if (user) "user" else "tool", row.getLong("characters"))
                else context.input(value)
                val info = Json.obj("id" to id, "sessionID" to owner, "role" to if (user) "user" else "assistant",
                    "parentID" to if (assistant) parent else null,
                    "providerID" to value.obj("model").str("providerID"), "modelID" to value.obj("model").str("id"),
                    "variant" to value.obj("model")?.get("variant"))
                for (key in listOf("time", "tokens", "cost", "summary")) value.get(key)?.let { info.add(key, it) }
                if (type == "skill" || type == "idle") info.add("time", Json.obj("created" to value.obj("time")?.get("created"),
                    "completed" to value.obj("time")?.get("created")))
                val parts = split?.parts ?: mutableListOf()
                if (inline > 0) inlineRows.each(id, owner) { part -> content(part, budget.read(part.getString("data")))?.let(parts::add) }
                messages.add(Json.obj("info" to info, "parts" to parts))
            }
            require(stored.isEmpty()) { "Stored part has no assistant message" }
            context.history(messages)
        }
    }
}
