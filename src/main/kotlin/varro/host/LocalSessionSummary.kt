package varro.host

import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.logger
import org.sqlite.SQLiteConfig
import org.sqlite.ProgressHandler
import varro.protocol.Json
import varro.protocol.arr
import varro.protocol.long
import varro.protocol.num
import varro.protocol.obj
import varro.protocol.str
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.concurrent.TimeUnit

/** Reads the session tree through indexed session_id queries, like Varro's local summary worker. */
internal class LocalSessionSummary(private val path: Path, private val limits: SessionSummaryCooldowns = sharedLimits) {
    class LimitException(message: String) : RuntimeException(message)

    fun read(sessionId: String, apiVersion: Int = 1, mixedV2Content: Boolean = true): SessionSummary.History? {
        // The API can succeed after a local size failure. Skip only the failed database read.
        val key = Json.array(listOf(path.toAbsolutePath().toString(), apiVersion, sessionId)).toString()
        if (limits.get(key) != null || !Files.exists(path)) return null
        return try {
            readDatabase(sessionId, apiVersion, mixedV2Content)
        } catch (failure: Throwable) {
            if (failure is LimitException) limits.remember(key)
            logger<LocalSessionSummary>().info("Local session summary unavailable for $sessionId; using API: ${failure.message}")
            null
        }
    }

    private fun readDatabase(sessionId: String, apiVersion: Int, mixedV2Content: Boolean): SessionSummary.History? {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        fun checkDeadline() = check(System.nanoTime() < deadline) { "Local session summary timed out" }
        val config = SQLiteConfig().apply { setReadOnly(true); setBusyTimeout(1_000) }
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}", config.toProperties()).use { database ->
            ProgressHandler.setHandler(database, 1_000, object : ProgressHandler() {
                override fun progress(): Int = if (System.nanoTime() < deadline) 0 else 1
            })
            database.autoCommit = false
            val budget = Budget(::checkDeadline)
            if (apiVersion == 2) return LocalV2SessionSummary.read(database, sessionId, budget, mixedV2Content)
            // Never substitute a dormant V1 namesake for native V2 history.
            if ("session_v2" in HistoryDatabase.tables(database) &&
                HistoryDatabase.scalar(database, "SELECT count(*) FROM session_v2 WHERE id=?", sessionId) != 0L) return null
            return readV1(database, sessionId, budget)
        }
    }

    private fun readV1(database: Connection, sessionId: String, budget: Budget): SessionSummary.History? {
        val sessions = readSessions(database, sessionId, budget, "SELECT s.id, s.tokens_input, s.tokens_output, s.tokens_reasoning, " +
            "s.tokens_cache_read, s.tokens_cache_write FROM session s", "session")
        if (sessions.isEmpty()) return null
        val fields = listOf("role", "parentID", "mode", "providerID", "modelID", "variant", "time", "tokens", "cost")
            .joinToString(", ") { "'$it', data->'$.$it'" }
        // Joining the recursive tree directly can scan the machine-wide message and part tables.
        val messageRows = database.prepareStatement("SELECT id, json_object($fields, 'summary', ${summary("data")}) AS data, " +
            "length(trim(data->>'$.system', ' ' || char(9, 10, 13))) AS system FROM message WHERE session_id = ? ORDER BY time_created, id LIMIT ?")
        val partRows = database.prepareStatement("SELECT message_id, data->>'$.type' AS type, " +
            "CASE WHEN data->>'$.type' IN ('patch', 'tool') THEN ${part("data", "$.tool")} END AS data, " +
            "CASE data->>'$.type' WHEN 'text' THEN length(data->>'$.text') WHEN 'reasoning' THEN length(data->>'$.text') " +
            "WHEN 'file' THEN length(data->>'$.source.text.value') WHEN 'agent' THEN length(data->>'$.source.value') " +
            "WHEN 'tool' THEN ${inputCharacters("data")} + coalesce(CASE data->>'$.state.status' WHEN 'completed' THEN length(data->>'$.state.output') " +
            "WHEN 'pending' THEN length(data->>'$.state.raw') WHEN 'error' THEN length(data->>'$.state.error') END, 0) END AS characters " +
            "FROM part WHERE session_id = ? ORDER BY message_id, id LIMIT ?")
        return readTree(sessions, sessionId, budget) { id ->
            val messages = linkedMapOf<String, JsonObject>()
            val context = Context()
            messageRows.each(id, budget.messages + 1) { row ->
                val info = budget.read(row.getString("data"), messages = 1)
                if (info.str("role") == "assistant") context.input(info)
                if (info.str("role") == "user") row.getLong("system").takeIf { it > 0 }?.let { context.characters.addProperty("system", it) }
                messages[row.getString("id")] = Json.obj("info" to info.apply { addProperty("id", row.getString("id")) },
                    "parts" to Json.array(emptyList<Any>()))
            }
            partRows.each(id, budget.parts + 1) { row ->
                val part = budget.read(row.getString("data"), parts = 1)
                val message = messages[row.getString("message_id")] ?: return@each
                val type = row.getString("type")
                when (message.obj("info").str("role")) {
                    "user" -> if (type in setOf("text", "file", "agent")) context.add("user", row.getLong("characters"))
                    "assistant" -> when (type) {
                        "text", "reasoning" -> context.add("assistant", row.getLong("characters"))
                        "tool" -> context.add("tool", row.getLong("characters"))
                    }
                }
                if (SessionSummary.canEdit(part)) message.arr("parts")!!.add(part)
            }
            context.history(messages.values.toList())
        }
    }

    class Context {
        val characters: JsonObject = Json.obj("system" to 0L, "user" to 0L, "assistant" to 0L, "tool" to 0L)
        private var inputTokens: Double? = null

        fun add(key: String, count: Long) = characters.addProperty(key, characters.long(key)!! + count)
        fun input(info: JsonObject) { info.obj("tokens").num("input")?.takeIf { it.isFinite() && it > 0 }?.let { inputTokens = it } }
        fun history(messages: List<JsonObject>) = SessionSummary.History(messages, contextCharacters = characters, contextInputTokens = inputTokens)
    }

    /** One budget for the whole tree. The root reads first. */
    class Budget(val checkDeadline: () -> Unit) {
        private var bytes = 128L * 1024 * 1024
        var messages = 100_000
            private set
        var parts = 250_000
            private set
        val exhausted get() = bytes < 0 || messages < 0

        fun read(data: String?, parts: Int = 0, messages: Int = 0): JsonObject {
            checkDeadline()
            val size = data?.toByteArray(Charsets.UTF_8)?.size ?: 0
            this.messages -= messages
            bytes -= size
            if (this.messages < 0) throw LimitException("Local session exceeds the message limit")
            if (bytes < 0) throw LimitException("Local session exceeds the data limit")
            // An inline array that cannot fit is never expanded. Leave room for smaller siblings.
            if (parts > this.parts) throw LimitException("Local session exceeds the part limit")
            this.parts -= parts
            if (size > 64 * 1024 * 1024) throw LimitException("Local session row exceeds the size limit")
            return if (data == null) JsonObject() else Json.parse(data).asJsonObject
        }
    }

    companion object {
        private val sharedLimits = SessionSummaryCooldowns()

        /** Token snapshots of the session and everything below it. [select] starts with the id and the five token columns. */
        fun readSessions(database: Connection, sessionId: String, budget: Budget, select: String, table: String,
            row: (ResultSet) -> Unit = {}): Map<String, JsonObject> {
            val sessions = linkedMapOf<String, JsonObject>()
            HistoryDatabase.query(database, "WITH RECURSIVE tree(id) AS (SELECT id FROM $table WHERE id = ? " +
                "UNION SELECT s.id FROM $table s JOIN tree ON s.parent_id = tree.id) $select JOIN tree ON s.id = tree.id LIMIT 10001", sessionId) { rows ->
                budget.checkDeadline()
                if (sessions.size >= 10_000) throw LimitException("Local session exceeds the session limit")
                row(rows)
                sessions[rows.getString(1)] = Json.obj("input" to rows.getLong(2), "output" to rows.getLong(3), "reasoning" to rows.getLong(4),
                    "cache" to Json.obj("read" to rows.getLong(5), "write" to rows.getLong(6)))
            }
            return sessions
        }

        /** Discards a half-read subagent but keeps its session-level token snapshot and flags the missing history. */
        fun readTree(sessions: Map<String, JsonObject>, root: String, budget: Budget, read: (String) -> SessionSummary.History): SessionSummary.History {
            val history = read(root)
            var limited = false
            val descendants = sessions.filterKeys { it != root }.map { (id, tokens) ->
                val child = try { if (budget.exhausted) null else read(id) } catch (_: LimitException) { null }
                if (child == null) limited = true
                SessionSummary.Descendant(tokens, child?.messages.orEmpty(), child?.contextCharacters, child?.contextInputTokens)
            }
            return history.copy(descendants = descendants, subagentHistoryLimited = limited)
        }

        fun PreparedStatement.each(vararg args: Any, row: (ResultSet) -> Unit) {
            args.forEachIndexed { index, value -> setObject(index + 1, value) }
            executeQuery().use { rows -> while (rows.next()) row(rows) }
        }

        // Text, tool output, attachments and progress logs are measured or dropped inside SQLite, so they
        // neither enter the JVM nor use the budget for edit metadata and usage records.
        private val lineKeys = listOf("additions", "deletions", "linesAdded", "linesRemoved", "added", "removed")

        private fun fields(keys: List<String>, data: String, path: String) = keys.joinToString(", ") { "'$it', $data->'$path.$it'" }

        /** Projects the objects of a JSON array. json() restores the subtype that a subquery loses. */
        private fun files(data: String, path: String) = "json(CASE json_type($data, '$path') WHEN 'array' THEN (SELECT json_group_array(" +
            "json_object(${fields(SessionSummary.fileKeys + lineKeys, "item.value", "$")})) FROM json_each($data, '$path') item WHERE item.type = 'object') END)"

        fun summary(data: String) = "json_object('diffs', ${files(data, "$.summary.diffs")}, " +
            "'diffsOmitted', $data->'$.summary.diffsOmitted', 'diffsTruncated', $data->'$.summary.diffsTruncated')"

        fun part(data: String, tool: String): String {
            val keys = SessionSummary.fileKeys + lineKeys.take(4)
            return "json_object('type', $data->'$.type', 'tool', $data->'$tool', 'files', $data->'$.files', 'state', json_object(" +
                "'status', $data->'$.state.status', 'input', json_object(${fields(keys, data, "$.state.input")}), " +
                "'metadata', json_object(${fields(keys, data, "$.state.metadata")}, 'files', ${files(data, "$.state.metadata.files")})))"
        }

        fun inputCharacters(data: String) = "CASE json_type($data, '$.state.input') WHEN 'object' THEN " +
            "(SELECT count(*) * 16 FROM json_each($data, '$.state.input')) ELSE 0 END"
    }
}
