package varro.host

import com.google.gson.JsonObject
import varro.protocol.*
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection

/** Read a consistent snapshot without loading transcript text, attachments or tool output. */
internal object LocalStepFiles {
    fun read(path: Path, root: String, version: Int, hidden: (String) -> Boolean, check: () -> Unit): List<SessionStepFiles.Record>? {
        if (!Files.isRegularFile(path)) return null
        return try {
            HistoryDatabase.open(path, checkCancelled = check, seconds = 2).use { db ->
                HistoryDatabase.execute(db, "BEGIN")
                val v2 = version == 2
                val table = if (v2) "session_v2" else "session"
                val columns = HistoryDatabase.query(db, "PRAGMA table_info($table)") { it.getString("name") }
                val runs = if ("time_busy" in columns && "time_idle" in columns) "s.time_busy,s.time_idle" else "NULL,NULL"
                val location = if (v2) ",s.project_id,s.directory,s.path,s.fork_session_id" else ""
                val sessions = HistoryDatabase.query(db, "WITH RECURSIVE tree(id) AS (SELECT id FROM $table WHERE id=? UNION " +
                    "SELECT s.id FROM $table s JOIN tree ON s.parent_id=tree.id) SELECT s.id,s.parent_id,s.time_created,s.revert,$runs$location " +
                    "FROM tree JOIN $table s ON s.id=tree.id LIMIT 10001", root) { r ->
                    check()
                    Json.obj("id" to r.getString(1), "parentID" to r.getString(2), "time" to Json.obj("created" to r.getLong(3),
                        "busy" to r.getObject(5), "idle" to r.getObject(6)), "revert" to r.getString(4)?.let(Json::parseOrNull)).apply {
                        if (v2) {
                            require(r.getString(10) == null) { "Fork origin needs the server" }
                            addProperty("projectID", r.getString(7)); add("location", Json.obj("directory" to r.getString(8)))
                            addProperty("subpath", r.getString(9))
                        }
                    }
                }
                require(sessions.size in 1..10_000)
                val children = sessions.groupBy { it.str("parentID") }
                val queue = ArrayDeque<JsonObject>().apply { add(sessions.first { it.str("id") == root }) }
                val seen = mutableSetOf<String>()
                val hasParts = v2 && "session_part" in HistoryDatabase.tables(db)
                val budget = Budget()
                buildList {
                    while (queue.isNotEmpty()) {
                        val session = queue.removeFirst()
                        val id = session.text("id")!!
                        if (!seen.add(id) || hidden(id)) continue
                        val rows = readRows(db, id, v2, hasParts, budget, check)
                        add(SessionStepFiles.parse(session, rows, v2, true))
                        queue.addAll(children[id].orEmpty())
                    }
                }
            }
        } catch (failure: Exception) { check(); null }
    }

    private class Budget(var messages: Int = 100_000, var files: Int = 50_000, var bytes: Int = 16 * 1024 * 1024) {
        fun parse(text: String): JsonObject {
            bytes -= text.toByteArray().size
            require(bytes >= 0)
            return Json.parse(text).asJsonObject
        }
    }

    private fun readRows(db: Connection, id: String, v2: Boolean, hasParts: Boolean, budget: Budget, check: () -> Unit): List<JsonObject> {
        val table = if (v2) "session_message" else "message"
        val type = if (v2) "type" else "json_extract(data,'$.role')"
        val order = if (v2) "seq DESC" else "time_created DESC,id DESC"
        val snapshot = if (v2) "json_extract(data,'$.snapshot')" else "NULL"
        val message = "json_object('time',json_extract(data,'$.time'),'type',$type,'snapshot',$snapshot," +
            "'location',json_extract(data,'$.location'),'previous',json_extract(data,'$.previous'),'subpath',json_extract(data,'$.subpath')," +
            "'projectID',json_extract(data,'$.projectID'),'text',CASE WHEN $type='synthetic' THEN substr(json_extract(data,'$.text'),1,500) END)"
        val rows = linkedMapOf<String, JsonObject>()
        HistoryDatabase.query(db, "SELECT id, CASE WHEN coalesce(json_array_length(data,'$.snapshot.files'),0)<=50000 " +
            "AND length(data)<16777216 THEN $message END FROM $table WHERE session_id=? ORDER BY $order LIMIT ?", id, budget.messages + 1) { r ->
            check(); require(--budget.messages >= 0)
            val row = budget.parse(requireNotNull(r.getString(2)))
            budget.files -= row.obj("snapshot").arr("files")?.size() ?: 0
            require(budget.files >= 0)
            row.addProperty("id", r.getString(1))
            rows[r.getString(1)] = row
        }
        fun parts(sql: String) {
            HistoryDatabase.query(db, sql, id) { r ->
                check()
                val row = rows[r.getString(1)] ?: return@query
                val part = budget.parse(requireNotNull(r.getString(2)))
                if (part.str("type") == "patch") {
                    val files = part.arr("files") ?: return@query
                    budget.files -= files.size()
                    require(budget.files >= 0)
                    val snapshot = row.obj("snapshot") ?: Json.obj().also { row.add("snapshot", it) }
                    (snapshot.arr("files") ?: com.google.gson.JsonArray().also { snapshot.add("files", it) }).addAll(files)
                } else (row.arr("content") ?: com.google.gson.JsonArray().also { row.add("content", it) }).add(part)
            }
        }
        fun tool(data: String, name: String) = "json_object('type','tool','name',json_extract($data,'$.$name')," +
            "'state',json_object('metadata',json_object('sessionID',coalesce(json_extract($data,'$.state.metadata.sessionID')," +
            "json_extract($data,'$.state.metadata.sessionId')),'toolCalls',CASE WHEN json_extract($data,'$.$name')='execute' " +
            "THEN (SELECT json_group_array(json_object('tool',json_extract(t.value,'$.tool'))) FROM json_each($data,'$.state.metadata.toolCalls') t) END)))"
        if (v2) {
            parts("SELECT m.id,${tool("c.value", "name")} FROM session_message m,json_each(m.data,'$.content') c " +
                "WHERE m.session_id=? AND m.type='assistant' AND json_extract(c.value,'$.type')='tool'")
            if (hasParts) parts("SELECT message_id,${tool("data", "name")} FROM session_part WHERE session_id=? AND type='tool'")
        } else parts("SELECT message_id,CASE json_extract(data,'$.type') WHEN 'tool' THEN ${tool("data", "tool")} " +
            "ELSE CASE WHEN json_array_length(data,'$.files')<=50000 AND length(data)<16777216 THEN data END END FROM part " +
            "WHERE session_id=? AND json_extract(data,'$.type') IN ('tool','patch')")
        return rows.values.toList()
    }
}
