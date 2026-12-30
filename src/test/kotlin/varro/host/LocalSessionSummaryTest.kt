package varro.host

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.bool
import varro.protocol.long
import varro.protocol.num
import varro.protocol.obj
import varro.protocol.Json
import varro.protocol.arr
import varro.protocol.str
import java.sql.DriverManager

class LocalSessionSummaryTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun `SQLite history restores file changes tokens and nested subagents`() {
        val path = temporary.newFile("opencode.db").toPath()
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite:$path").use { database ->
            database.createStatement().use { sql ->
                sql.execute("CREATE TABLE session (id TEXT PRIMARY KEY, parent_id TEXT, tokens_input INTEGER, tokens_output INTEGER, tokens_reasoning INTEGER, tokens_cache_read INTEGER, tokens_cache_write INTEGER)")
                sql.execute("CREATE TABLE message (id TEXT PRIMARY KEY, session_id TEXT, time_created INTEGER, data TEXT)")
                sql.execute("CREATE TABLE part (id TEXT PRIMARY KEY, message_id TEXT, session_id TEXT, data TEXT)")
                sql.execute("INSERT INTO session VALUES ('root', NULL, 9999, 0, 0, 0, 0), ('child', 'root', 30, 5, 0, 100, 0), ('grandchild', 'child', 0, 0, 0, 0, 0), ('unrelated', NULL, 9999, 0, 0, 0, 0)")
            }
            database.prepareStatement("INSERT INTO message VALUES (?, ?, ?, ?)").use { statement ->
                val rows = listOf(
                    Triple("user", "root", """{"role":"user","time":{"created":1000}}"""),
                    Triple("assistant", "root", """{"role":"assistant","cost":0.25,"time":{"created":1100,"completed":3000},"tokens":{"input":100,"output":20,"cache":{"read":1000}}}"""),
                    Triple("child-message", "child", """{"role":"assistant","cost":0.125,"tokens":{"input":9000}}"""),
                    Triple("grandchild-message", "grandchild", """{"role":"assistant","cost":0.0625,"tokens":{"input":7}}"""),
                )
                rows.forEachIndexed { index, (id, session, data) ->
                    statement.setString(1, id); statement.setString(2, session)
                    statement.setLong(3, index.toLong()); statement.setString(4, data); statement.executeUpdate()
                }
            }
            database.prepareStatement("INSERT INTO part VALUES (?, ?, ?, ?)").use { statement ->
                listOf(
                    """{"type":"tool","tool":"edit","state":{"input":{"filePath":"src/a.kt"},"metadata":{"linesAdded":12,"linesRemoved":3},"output":"ignored output"}}""",
                    """{"type":"patch","files":["/workspace/src/a.kt","src/b.kt"]}""",
                ).forEachIndexed { index, data ->
                    statement.setString(1, "part-$index"); statement.setString(2, "assistant")
                    statement.setString(3, "root"); statement.setString(4, data); statement.executeUpdate()
                }
            }
        }
        val history = LocalSessionSummary(path).read("root")!!
        val result = SessionSummary.summarize(history)
        assertEquals(2L, result.long("files"))
        assertEquals(12L, result.long("additions"))
        assertEquals(3L, result.long("deletions"))
        assertEquals(162L, result.long("tokens"))
        assertEquals(2000L, result.long("durationMs"))
        assertEquals(2L, result.obj("tokenBreakdown").long("subagentCount"))
        assertEquals(0.25, result.obj("tokenBreakdown").obj("session").num("cost")!!, 0.0)
        assertEquals(0.1875, result.obj("tokenBreakdown").obj("subagents").num("cost")!!, 0.0)
        assertFalse(history.messages.toString().contains("ignored output"))
        assertNull(LocalSessionSummary(path).read("missing"))
    }

    @Test
    fun `missing and incompatible databases allow remote fallback`() {
        assertNull(LocalSessionSummary(temporary.root.toPath().resolve("missing.db")).read("root"))
        assertNull(LocalSessionSummary(temporary.newFile("empty.db").toPath()).read("root"))
    }

    private fun v2Database(): java.nio.file.Path {
        val path = temporary.newFile().toPath()
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite:$path").use { database ->
            database.createStatement().use { sql ->
                sql.execute("CREATE TABLE session_v2(id TEXT PRIMARY KEY,parent_id TEXT,fork_session_id TEXT,revert TEXT,tokens_input INTEGER,tokens_output INTEGER,tokens_reasoning INTEGER,tokens_cache_read INTEGER,tokens_cache_write INTEGER)")
                sql.execute("CREATE TABLE session_message(id TEXT PRIMARY KEY,session_id TEXT,type TEXT,seq INTEGER,data TEXT)")
                sql.execute("CREATE TABLE session_part(message_id TEXT,session_id TEXT,ordinal INTEGER,type TEXT,data TEXT)")
                sql.execute("INSERT INTO session_v2 VALUES('root',NULL,NULL,NULL,100,20,5,10,2),('child','root',NULL,NULL,30,4,0,0,0)")
            }
        }
        return path
    }

    @Test fun `native V2 inline stored and mixed summaries retain order and stats without retaining tool output`() {
        for (storage in listOf("inline", "stored", "mixed")) {
            val path = v2Database()
            val output = "private output".repeat(1000)
            val tools = listOf(
                Json.obj("type" to "tool", "name" to "edit", "state" to Json.obj("status" to "completed",
                    "input" to Json.obj("filePath" to "src/one.kt"), "metadata" to Json.obj("additions" to 3, "deletions" to 1,
                        "files" to listOf(Json.obj("file" to "src/one.kt", "additions" to 3, "deletions" to 1,
                            "before" to output, "after" to output, "diff" to output))),
                    "content" to listOf(Json.obj("type" to "text", "text" to output)))),
                Json.obj("type" to "tool", "name" to "write", "state" to Json.obj("status" to "completed",
                    "input" to Json.obj("filePath" to "src/two.kt"), "content" to listOf(Json.obj("type" to "text", "text" to output)))),
            )
            DriverManager.getConnection("jdbc:sqlite:$path").use { database ->
                val storedCount = when (storage) { "inline" -> 0; "mixed" -> 1; else -> 2 }
                val messages = listOf(
                    listOf("prompt", "root", "user", 1, Json.obj("text" to "Review", "time" to Json.obj("created" to 1000))),
                    listOf("answer", "root", "assistant", 2, Json.obj("time" to Json.obj("created" to 1100, "completed" to 3000),
                        "model" to Json.obj("providerID" to "fixture", "id" to "model"), "cost" to 0.5,
                        "tokens" to Json.obj("input" to 100, "output" to 20, "reasoning" to 5, "cache" to Json.obj("read" to 10, "write" to 2)),
                        "content" to tools.drop(storedCount))),
                    listOf("child-answer", "child", "assistant", 1, Json.obj("tokens" to Json.obj("input" to 30, "output" to 4))),
                )
                database.prepareStatement("INSERT INTO session_message VALUES(?,?,?,?,?)").use { statement ->
                    messages.forEach { row ->
                        row.forEachIndexed { index, value -> statement.setObject(index + 1, if (value is com.google.gson.JsonElement) value.toString() else value) }
                        statement.executeUpdate()
                    }
                }
                database.prepareStatement("INSERT INTO session_part VALUES(?,?,?,?,?)").use { statement ->
                    // Reverse insertion order must not change hydration order.
                    tools.take(storedCount).withIndex().reversed().forEach { (index, value) ->
                        statement.setString(1, "answer"); statement.setString(2, "root"); statement.setInt(3, index * 2)
                        statement.setString(4, "tool"); statement.setString(5, value.toString()); statement.executeUpdate()
                    }
                }
            }
            val before = java.nio.file.Files.readAllBytes(path)
            val history = LocalSessionSummary(path).read("root", 2)!!
            val result = SessionSummary.summarize(history)
            assertEquals(storage, 2L, result.long("files"))
            assertEquals(3L, result.long("additions"))
            assertEquals(1L, result.long("deletions"))
            assertEquals(161L, result.long("tokens"))
            assertEquals(2000L, result.long("durationMs"))
            assertEquals("model", result.obj("model").str("modelID"))
            assertEquals(0.5, result.obj("tokenBreakdown").obj("session").num("cost")!!, 0.0)
            assertEquals(listOf("edit", "write"), history.messages.last().arr("parts")!!.map { it.asJsonObject.str("tool") })
            assertEquals(6L, history.contextCharacters.long("user"))
            assertEquals(32L + output.length * 2L, history.contextCharacters.long("tool"))
            assertEquals(100.0, history.contextInputTokens!!, 0.0)
            val breakdown = result.arr("nestedContextBreakdown")!!
            assertEquals(130L, breakdown.sumOf { it.asJsonObject.long("tokens")!! })
            assertTrue(breakdown.any { it.asJsonObject.str("key") == "tool" })
            assertFalse(history.toString().contains("private output"))
            assertArrayEquals(before, java.nio.file.Files.readAllBytes(path))
            if (storage == "mixed") assertNull(LocalSessionSummary(path).read("root", 2, mixedV2Content = false))
            assertNull(LocalSessionSummary(path).read("root", 1))
        }
    }

    @Test fun `ambiguous or malformed V2 data falls back without choosing a V1 namesake`() {
        for (scenario in listOf("fork", "revert", "orphan", "owner", "ordinal", "fractional", "duplicate", "type", "text", "tool", "json", "schema", "bytes", "parts")) {
            val path = v2Database()
            DriverManager.getConnection("jdbc:sqlite:$path").use { database ->
                database.createStatement().use { sql ->
                    sql.execute("INSERT INTO session_message VALUES('answer','root','assistant',1,'{\"content\":[]}')")
                    when (scenario) {
                        "fork" -> sql.execute("UPDATE session_v2 SET fork_session_id='source' WHERE id='child'")
                        "revert" -> sql.execute("UPDATE session_v2 SET revert='{}' WHERE id='root'")
                        "schema" -> sql.execute("ALTER TABLE session_part RENAME COLUMN ordinal TO unsupported")
                        "bytes" -> sql.execute("UPDATE session_message SET data=json_object('model',hex(zeroblob(33554433)))")
                        "parts" -> sql.execute("WITH RECURSIVE n(x) AS (VALUES(0) UNION ALL SELECT x+1 FROM n WHERE x<250000) INSERT INTO session_part SELECT 'answer','root',x,'text','{\"type\":\"text\",\"text\":\"x\"}' FROM n")
                        else -> {
                            val message = if (scenario == "orphan") "missing" else "answer"
                            val session = if (scenario == "owner") "child" else "root"
                            val ordinal = when (scenario) { "ordinal" -> "-1"; "fractional" -> "0.5"; else -> "0" }
                            val type = if (scenario == "type") "unknown" else if (scenario == "tool") "tool" else "text"
                            val data = if (scenario == "text") "{\"type\":\"text\",\"text\":5}" else if (scenario == "tool") "{\"type\":\"tool\",\"name\":\"edit\",\"state\":[]}" else if (scenario == "json") "[]" else "{\"type\":\"$type\",\"text\":\"x\"}"
                            sql.execute("INSERT INTO session_part VALUES('$message','$session',$ordinal,'$type','$data')")
                            if (scenario == "duplicate") sql.execute("INSERT INTO session_part VALUES('$message','$session',$ordinal,'$type','$data')")
                        }
                    }
                }
            }
            assertNull(scenario, LocalSessionSummary(path).read("root", 2))
        }
        val path = v2Database()
        assertNull(LocalSessionSummary(path).read("missing", 2))
    }

    private fun <T> edit(path: java.nio.file.Path, use: (java.sql.Connection) -> T): T = DriverManager.getConnection("jdbc:sqlite:$path").use(use)
    private fun message(database: java.sql.Connection, id: String, session: String, data: String, seq: Int = 1) =
        HistoryDatabase.execute(database, "INSERT INTO session_message VALUES(?,?,'assistant',?,?)", id, session, seq, data)

    private fun v1Database(sql: String): java.nio.file.Path = temporary.newFile().toPath().also { path ->
        Class.forName("org.sqlite.JDBC")
        edit(path) { database -> database.createStatement().use { statement ->
            statement.executeUpdate("""CREATE TABLE session (id TEXT PRIMARY KEY, parent_id TEXT, tokens_input INTEGER, tokens_output INTEGER, tokens_reasoning INTEGER, tokens_cache_read INTEGER, tokens_cache_write INTEGER);
                CREATE TABLE message (id TEXT PRIMARY KEY, session_id TEXT, time_created INTEGER, data TEXT);
                CREATE TABLE part (id TEXT PRIMARY KEY, message_id TEXT, session_id TEXT, data TEXT);
                $sql""")
        } }
    }

    @Test fun `over 128 MiB of stored tool results is measured without using the budget`() {
        val path = v2Database()
        edit(path) { database ->
            // Reuse a single attachment to exercise the real byte budget without a large test database.
            database.createStatement().use { it.executeUpdate("""
                UPDATE session_v2 SET tokens_input=0,tokens_output=0,tokens_reasoning=0,tokens_cache_read=0,tokens_cache_write=0;
                ALTER TABLE session_part RENAME TO part_index;
                CREATE TABLE payload(body TEXT);
                CREATE VIEW session_part AS SELECT message_id,session_id,ordinal,type,body AS data FROM part_index CROSS JOIN payload;
                WITH RECURSIVE ordinals(n) AS (VALUES(0) UNION ALL SELECT n+1 FROM ordinals WHERE n<64)
                    INSERT INTO part_index SELECT id,id,n,'tool','' FROM session_v2 CROSS JOIN ordinals;
                INSERT INTO session_message SELECT id,id,'assistant',1,'{"tokens":{"input":10}}' FROM session_v2;""") }
            HistoryDatabase.execute(database, "INSERT INTO payload VALUES(?)", Json.obj("type" to "tool", "name" to "edit", "state" to Json.obj(
                "status" to "completed", "input" to Json.obj("filePath" to "one.ts"), "metadata" to Json.obj("additions" to 2, "deletions" to 1),
                "content" to listOf(Json.obj("type" to "text", "text" to "saved"), Json.obj("type" to "file", "uri" to "x".repeat(1024 * 1024)),
                    Json.obj("type" to "text", "text" to "ok")))).toString())
        }
        val history = LocalSessionSummary(path).read("root", 2)!!
        assertEquals(65L * (16 + 7), history.contextCharacters.long("tool"))
        assertEquals(65L * (16 + 7), history.descendants[0].contextCharacters.long("tool"))
        val result = SessionSummary.summarize(history)
        assertEquals(listOf(1L, 260L, 130L, 20L), listOf("files", "additions", "deletions", "tokens").map { result.long(it) })
        assertEquals(1L, result.obj("tokenBreakdown").long("subagentCount"))
    }

    @Test fun `stored subagent edits count alongside parent writes and nested inline patches`() {
        val path = v2Database()
        fun patch(files: List<com.google.gson.JsonObject>) = Json.obj("type" to "tool", "name" to "patch", "state" to Json.obj("status" to "completed",
            "metadata" to Json.obj("files" to files, "output" to "omitted log"), "input" to Json.obj("patchText" to "omitted patch body")))
        fun file(name: String, additions: Int, deletions: Int) = Json.obj("file" to name, "additions" to additions, "deletions" to deletions, "patch" to "omitted patch body")
        edit(path) { database ->
            HistoryDatabase.execute(database, "INSERT INTO session_v2 VALUES('nested','child',NULL,NULL,0,0,0,0,0)")
            message(database, "parent", "root", Json.obj("content" to listOf("a", "b", "c").map {
                Json.obj("type" to "tool", "name" to "write", "state" to Json.obj("status" to "completed", "input" to Json.obj("path" to "/repo/$it.ts")))
            }).toString())
            message(database, "reply", "child", "{}")
            HistoryDatabase.execute(database, "INSERT INTO session_part VALUES('reply','child',0,'tool',?)",
                patch((0 until 220).map { file("src/$it.ts", 3, 1) }).toString())
            message(database, "more", "nested", Json.obj("content" to listOf(
                patch(listOf(file("/repo/src/0.ts", 5, 2), file("./a.ts", 1, 0), file("extra.ts", 2, 1), file("node_modules/excluded.ts", 500, 500))),
                Json.obj("type" to "tool", "name" to "write", "state" to Json.obj("status" to "error", "input" to Json.obj("path" to "failed.ts"))),
            )).toString())
        }
        val history = LocalSessionSummary(path).read("root", 2)!!
        assertFalse(history.toString().contains("omitted"))
        val result = SessionSummary.summarize(history)
        assertEquals(listOf(224L, 668L, 223L), listOf("files", "additions", "deletions").map { result.long(it) })
    }

    @Test fun `V1 subagent edits count when usage comes from the session snapshot`() {
        val path = v1Database("""
            INSERT INTO session VALUES ('root',NULL,0,0,0,0,0), ('child','root',40,0,0,0,0);
            INSERT INTO message VALUES ('request','root',1,'{"role":"user"}'), ('reply','child',2,'{"role":"assistant","tokens":{"input":12},
                "summary":{"diffsTruncated":true,"diffs":[{"file":"src/b.ts","additions":1,"deletions":1,"before":"omitted"}]}}');
            INSERT INTO part VALUES ('edit','reply','child',
                '{"type":"tool","tool":"edit","state":{"status":"completed","input":{"filePath":"src/a.ts"},"metadata":{"additions":5,"deletions":2}}}');""")
        val history = LocalSessionSummary(path).read("root")!!
        assertFalse(history.toString().contains("omitted"))
        assertEquals(true, history.descendants[0].messages[0].obj("info").obj("summary").bool("diffsTruncated"))
        val result = SessionSummary.summarize(history)
        assertEquals(listOf(2L, 6L, 3L, 40L), listOf("files", "additions", "deletions", "tokens").map { result.long(it) })
    }

    @Test fun `V1 text and tool output are measured by role while only edits are kept`() {
        val path = v1Database("""
            INSERT INTO session VALUES ('root',NULL,0,0,0,0,0);
            INSERT INTO message VALUES ('ask','root',1,'{"role":"user","system":"  rules\n"}'), ('reply','root',2,'{"role":"assistant","tokens":{"input":500}}');""")
        edit(path) { database ->
            fun part(id: String, message: String, data: String) = HistoryDatabase.execute(database, "INSERT INTO part VALUES(?,?,'root',?)", id, message, data)
            part("text", "ask", """{"type":"text","text":"private question"}""")
            part("file", "ask", """{"type":"file","url":"data:private","source":{"text":{"value":"1234"}}}""")
            part("agent", "ask", """{"type":"agent","source":{"value":"@me"}}""")
            part("answer", "reply", """{"type":"text","text":"private answer"}""")
            part("completed", "reply", """{"type":"tool","tool":"edit","state":{"status":"completed","output":"private","input":{"filePath":"edit.ts"}}}""")
            part("pending", "reply", """{"type":"tool","tool":"edit","state":{"status":"pending","raw":"abc"}}""")
            part("error", "reply", """{"type":"tool","tool":"edit","state":{"status":"error","error":"bad"}}""")
            part("read", "reply", """{"type":"tool","tool":"read","state":{"status":"completed","output":"private"}}""")
        }
        val history = LocalSessionSummary(path).read("root")!!
        assertEquals(Json.obj("system" to 5L, "user" to 16L + 4 + 3, "assistant" to 14L, "tool" to 16L + 7 + 3 + 3 + 7), history.contextCharacters)
        assertEquals(500.0, history.contextInputTokens!!, 0.0)
        assertFalse(history.toString().contains("private"))
        assertEquals(1L, SessionSummary.summarize(history).long("files"))
    }

    @Test fun `a subagent above the part budget keeps the root smaller siblings and its snapshot`() {
        val path = v2Database()
        edit(path) { database ->
            HistoryDatabase.execute(database, "UPDATE session_v2 SET tokens_input=50,tokens_output=3,tokens_cache_read=90 WHERE id='child'")
            HistoryDatabase.execute(database, "INSERT INTO session_v2 VALUES('small','root',NULL,NULL,0,0,0,0,0)")
            message(database, "main", "root", """{"tokens":{"input":20},"time":{"created":10,"completed":110},
                "content":[{"type":"tool","name":"edit","state":{"input":{"filePath":"root.ts"}}}]}""")
            message(database, "large", "child", Json.obj("content" to List(250_000) { Json.obj("type" to "text", "text" to "") }).toString())
            message(database, "sibling", "small", """{"tokens":{"input":7},
                "content":[{"type":"tool","name":"write","state":{"status":"completed","input":{"path":"small.ts"}}}]}""")
        }
        val history = LocalSessionSummary(path).read("root", 2)!!
        assertTrue(history.subagentHistoryLimited)
        val result = SessionSummary.summarize(history)
        assertEquals("subagent", result.str("historyLimit"))
        assertEquals(listOf(2L, 100L, 80L), listOf("files", "durationMs", "tokens").map { result.long(it) })
        assertFalse(result.has("tokenBreakdown") || result.has("nestedContextBreakdown"))
    }

    @Test fun `only size failures skip local reads for five minutes`() {
        val path = v2Database()
        var clock = 1_000L
        val limits = SessionSummaryCooldowns { clock }
        fun read() = LocalSessionSummary(path, limits).read("root", 2)
        fun set(data: String) = edit(path) { HistoryDatabase.execute(it, "UPDATE session_message SET data=?", data) }
        edit(path) { message(it, "answer", "root", "{invalid") }
        assertNull(read())
        set("""{"content":[]}""")
        assertNotNull(read())
        set(Json.obj("content" to List(250_001) { 0 }).toString())
        assertNull(read())
        set("""{"content":[]}""")
        assertNull(read())
        clock += SessionSummaryCooldowns.LIMIT_COOLDOWN_MS
        assertEquals(1, read()!!.messages.size)
    }
}
