package varro.host

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.Json
import varro.server.OpenCodeResponse
import java.nio.file.Path
import java.sql.DriverManager

class UsageReportTest {
    @get:Rule val temporary = TemporaryFolder()
    private val now = 1_800_000_000_000L

    @Test
    fun `local and remote v2 usage cap paused responses and retain resumed work`() {
        val path = temporary.newFile("paused.db").toPath()
        val metadata = Json.obj("varro" to Json.obj("pauses" to listOf(Json.obj("messageId" to "m", "pausedAt" to now - 3_600_000))))
        val state = varro.server.OpenCodeV2SessionState(temporary.newFolder("annotations").toPath())
        state.update("s", Json.obj("metadata" to metadata))
        val paused = message().apply { getAsJsonObject("time").addProperty("created", now - 3_610_000) }
        val resumed = message().apply {
            addProperty("id", "resumed"); addProperty("parentID", "new-prompt")
            getAsJsonObject("time").addProperty("created", now - 5_000)
        }
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite:$path").use { database ->
            database.createStatement().use {
                it.execute("CREATE TABLE session_v2(id TEXT PRIMARY KEY,metadata TEXT,time_updated INTEGER)")
                it.execute("CREATE TABLE session_message(id TEXT PRIMARY KEY,session_id TEXT,type TEXT,seq INTEGER,data TEXT)")
                it.execute("INSERT INTO session_v2 VALUES('s','{}',$now)")
            }
            database.prepareStatement("INSERT INTO session_message VALUES(?,'s','assistant',?,?)").use { statement ->
                listOf(paused, resumed).forEachIndexed { index, info ->
                    statement.setString(1, info.get("id").asString)
                    statement.setInt(2, index)
                    statement.setString(3, info.toString())
                    statement.executeUpdate()
                }
            }
        }
        val local = UsageReport(path, readAnnotations = state::read) { _, _ -> error("No API requests expected") }.build(true, now)
        val remote = UsageReport(path, attachOnly = true, readAnnotations = { error("No local annotations expected") }) { route, _ ->
            OpenCodeResponse(if (route.startsWith("/experimental")) Json.array(listOf(Json.obj("id" to "s", "metadata" to metadata)))
                else Json.array(listOf(Json.obj("info" to paused), Json.obj("info" to resumed))))
        }.build(true, now)
        assertEquals(remote, local)
        assertTrue(local, local.contains("| provider | model | 2 | 336 | 15s |"))
        assertEquals(now, paused.getAsJsonObject("time").get("completed").asLong)
    }

    @Test
    fun `totals use recorded token total and sum durations while deduplicating prompts`() {
        val first = message().apply {
            getAsJsonObject("tokens").addProperty("total", 12_345)
            getAsJsonObject("time").addProperty("created", now - 3_660_000)
        }
        val total = UsageReport.Total().apply {
            add("s", first)
            merge(UsageReport.Total().apply { add("s", message()) })
        }
        assertEquals("| provider | model | 1 | 12.5K | 1h 1m | 200 | 40 | 6 | 80 | 10 | 27.6% |", total.row("provider", "model", showCacheWrite = true))
        // Cache writes fold into Input unless the separate column is enabled.
        assertEquals("| provider | model | 1 | 12.5K | 1h 1m | 210 | 40 | 6 | 80 | 27.6% |", total.row("provider", "model"))
    }

    @Test fun `report header shows the cache write column only when enabled`() {
        val path = fixture()
        val hidden = UsageReport(path) { _, _ -> error("API must not be called") }.build(true, now)
        assertTrue(hidden, hidden.contains("| Provider | Model | Prompts | Total | Duration | Input | Output | Reasoning | Cache read | Cache rate |\n| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"))
        assertTrue(hidden.contains("| provider | model | 1 | 168 | 1s | 105 | 20 | 3 | 40 | 27.6% |"))
        val shown = UsageReport(path, showCacheWrite = true) { _, _ -> error("API must not be called") }.build(true, now)
        assertTrue(shown.contains("| Cache read | Cache write | Cache rate |"))
        assertTrue(shown.contains("| provider | model | 1 | 168 | 1s | 100 | 20 | 3 | 40 | 5 | 27.6% |"))
    }

    @Test fun `a report through the API names the chats it had to leave out`() {
        val missing = temporary.root.toPath().resolve("missing.db")
        val sessions = listOf(Json.obj("id" to "small", "title" to "Small"), Json.obj("id" to "large", "title" to "Large | chat"),
            Json.obj("id" to "partial", "title" to "Partial"),
            // OpenCode's own totals still cover the usage that only the log would explain.
            Json.obj("id" to "covered", "title" to "Covered", "tokens" to message().get("tokens")))
        fun log(route: String) = Json.toElement("data: ${Json.obj("type" to "log.synced", "aggregateID" to route.split('/')[4])}\n\n")
        fun report(apiVersion: Int, healthy: Boolean = false) = UsageReport(missing, apiVersion = { apiVersion }) { route, _ ->
            OpenCodeResponse(when {
                route.startsWith("/experimental/session") -> Json.array(sessions)
                healthy && route.contains("/log") -> log(route)
                healthy -> Json.array(listOf(Json.obj("info" to message())))
                route.startsWith("/session/large/") -> throw varro.server.OpenCodeResponseTooLargeException(16L * 1024 * 1024)
                route.contains("/session/partial/log") || route.contains("/session/covered/log") -> error("503 Unavailable")
                route.contains("/log") -> log(route)
                else -> Json.array(listOf(Json.obj("info" to message())))
            })
        }.build(true, now)

        val v2 = report(2)
        assertTrue(v2, v2.contains("**Totals are incomplete.** 2 of 4 sessions could not be read in full."))
        val warnings = v2.substringAfter("## Warnings")
        assertTrue(v2, warnings.contains("- Large \\| chat: Could not read messages for session large: OpenCode response exceeded the 16777216-byte safety limit"))
        assertTrue(v2, warnings.contains("- Partial: Could not read auxiliary usage for session partial: 503 Unavailable"))
        assertFalse(warnings.contains("small") || warnings.contains("covered"))
        assertTrue("Readable usage still counts", v2.contains("| provider | model | 3 |"))
        assertTrue(report(1).contains("1 of 4 sessions"))
        report(2, healthy = true).let { assertFalse(it.contains("incomplete")); assertFalse(it.contains("Warnings")) }
    }

    /** Sends generated histories over HTTP, so a chat of the largest size is never held in memory. */
    private fun <T> histories(answer: (path: String) -> Triple<String, Long, String>, use: (varro.server.OpenCodeTransport) -> T): T {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val filler = ByteArray(1024 * 1024) { 'x'.code.toByte() }
        server.createContext("/") { exchange ->
            val (before, padding, after) = answer(exchange.requestURI.toString())
            // A client that stops at its limit closes the connection early.
            runCatching {
                if (exchange.requestURI.path.endsWith("/log")) exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, before.length + padding + after.length)
                exchange.responseBody.use { body ->
                    body.write(before.toByteArray())
                    var left = padding
                    while (left > 0) { val count = minOf(left, filler.size.toLong()); body.write(filler, 0, count.toInt()); left -= count }
                    body.write(after.toByteArray())
                }
            }
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}"
        val transport = varro.server.OpenCodeTransport({ url }, { "/fixture" }, { varro.server.ServerStatus.Running(url) }, { false }, {}, {})
        try { return use(transport) } finally { transport.dispose(); server.stop(0) }
    }

    private fun tooLarge(limit: Long) = "OpenCode response exceeded the $limit-byte safety limit"

    @Test fun `v1 usage counts chats of up to 256 MiB and names larger ones`() {
        val limit = UsageReport.HISTORY_MAX_BYTES
        assertEquals(256L * 1024 * 1024, limit)
        val before = "[{\"info\":${message()},\"parts\":[{\"type\":\"text\",\"text\":\""
        val after = "\"}]}]"
        val sizes = mapOf("small" to 1000L, "former" to 16L * 1024 * 1024 + 1, "largest" to limit, "oversized" to limit + 1)
        histories({ path -> Triple(before, sizes.getValue(path.split('/')[2]) - before.length - after.length, after) }) { transport ->
            val report = UsageReport(temporary.root.toPath().resolve("missing.db")) { path, options ->
                if (path.startsWith("/experimental")) OpenCodeResponse(Json.array(sizes.keys.map { Json.obj("id" to it, "title" to it) }))
                else transport.request("GET", path, options = options)
            }.build(true, now)
            assertTrue(report, report.contains("| provider | model | 3 | 504 |"))
            assertTrue(report, report.contains("**Totals are incomplete.** 1 of 4 sessions could not be read in full."))
            assertEquals("- oversized: Could not read messages for session oversized: ${tooLarge(limit)}", report.substringAfter("## Warnings").trim())
        }
    }

    @Test fun `v2 usage counts chats of up to 256 MiB across all pages`() {
        val limit = UsageReport.HISTORY_MAX_BYTES
        val inbox = "{\"data\":[]}"
        fun page(id: String, next: String?) = Json.obj("data" to listOf(Json.obj("type" to "assistant", "id" to id, "model" to Json.obj("providerID" to "provider", "id" to "model"),
            "tokens" to message().get("tokens"), "time" to message().get("time"), "content" to listOf(Json.obj("type" to "text", "text" to "@")))) +
            listOf(Json.obj("type" to "user", "id" to "prompt", "text" to "Hello", "time" to message().get("time"))).filter { next == null },
            "cursor" to Json.obj("next" to next)).toString().split('@').let { it[0] to it[1] }
        for (extra in listOf(0L, 1L)) histories({ path ->
            if (path.contains("/log?")) Triple("data: ${Json.obj("type" to "log.synced", "aggregateID" to "ses_large")}\n\n", 0, "")
            else if (path.contains("/inbox")) Triple(inbox, 0, "") else {
                val older = path.contains("cursor=older")
                val (before, after) = page(if (older) "first" else "second", if (older) null else "older")
                val size = if (older) limit / 2 + extra else limit / 2 - inbox.length
                Triple(before, size - before.length - after.length, after)
            }
        }) { transport ->
            val adapter = varro.server.OpenCodeV2Adapter({ method, path, body, options -> transport.request(method, path, body, options) },
                varro.server.OpenCodeV2SessionState(temporary.newFolder().toPath()))
            val report = UsageReport(attachOnly = true, apiVersion = { 2 }) { path, options -> when {
                // Without the session's own totals, an unreadable usage log would also make the report incomplete.
                path.startsWith("/experimental") -> OpenCodeResponse(Json.array(listOf(Json.obj("id" to "ses_large", "title" to "Large"))))
                else -> adapter.request("GET", path, null, options)
            } }.build(true, now)
            assertEquals(report, extra == 0L, report.contains("| provider | model | 1 | 336 |"))
            assertEquals(report, extra == 1L, report.contains("**Totals are incomplete.** 1 of 1 sessions could not be read in full."))
            // Later pages get what earlier ones left, so the message names a smaller remainder.
            assertEquals(report, extra == 1L, report.contains("- Large: Could not read messages for session ses_large: OpenCode response exceeded the "))
        }
    }

    @Test fun `usage records above 16 MiB and malformed histories are reported as missing`() {
        val report = histories({ path -> when (path.split('/')[2]) {
            "records" -> Triple("[{\"info\":${message().toString().dropLast(1)},\"n\":[" , 0, "1,".repeat(9 * 1024 * 1024) + "1]}}]")
            "broken" -> Triple("[{\"info\":", 0, "")
            "object" -> Triple("{\"unexpected\":true}", 0, "")
            else -> Triple(Json.array(listOf(Json.obj("info" to message()))).toString(), 0, "")
        } }) { transport ->
            UsageReport(temporary.root.toPath().resolve("missing.db")) { path, options ->
                if (path.startsWith("/experimental")) OpenCodeResponse(Json.array(listOf("records", "broken", "object", "fine").map { Json.obj("id" to it, "title" to it) }))
                else transport.request("GET", path, options = options)
            }.build(true, now)
        }
        assertTrue(report, report.contains("**Totals are incomplete.** 3 of 4 sessions could not be read in full."))
        assertTrue(report, report.contains("| provider | model | 1 | 168 |"))
        val warnings = report.substringAfter("## Warnings")
        assertTrue(warnings, warnings.contains("- records: Could not read messages for session records: ${tooLarge(UsageReport.USAGE_MAX_BYTES)}"))
        assertTrue(warnings, warnings.contains("- broken: ") && warnings.contains("- object: ") && !warnings.contains("fine"))
    }

    @Test fun `cancelling during a large history stops the report`() {
        val cancelled = java.util.concurrent.atomic.AtomicBoolean()
        assertThrows(com.intellij.openapi.progress.ProcessCanceledException::class.java) {
            UsageReport(temporary.root.toPath().resolve("missing.db")) { path, options ->
                if (path.startsWith("/experimental")) return@UsageReport OpenCodeResponse(Json.array(listOf(Json.obj("id" to "only"))))
                assertFalse(options.isCancelled())
                cancelled.set(true)
                options.checkCancelled()
                error("The read must stop")
            }.build(true, now) { if (cancelled.get()) throw com.intellij.openapi.progress.ProcessCanceledException() }
        }
    }

    @Test fun `session report covers the root and nested sessions depth first`() {
        val requests = mutableListOf<String>()
        fun session(id: String, parent: String? = null, created: Long = 0, title: String = id) = Json.obj(
            "id" to id, "directory" to "/repo", "title" to title, "parentID" to parent, "time" to Json.obj("created" to created))
        val sessions = mapOf(
            "root" to session("root", title = "Main | work"), "late" to session("late", "root", 20, "Later child"),
            "early" to session("early", "root", 10, "Earlier child"), "grand" to session("grand", "early", 5, "Grandchild"),
        )
        fun usage(id: String, provider: String, input: Int) = Json.obj("info" to message().apply {
            addProperty("id", "$id-m"); addProperty("parentID", "$id-p"); addProperty("providerID", provider)
            add("tokens", Json.obj("input" to input, "output" to 1, "cache" to Json.obj("read" to 0, "write" to 2)))
        })
        val report = UsageReport(temporary.root.toPath().resolve("missing.db"), { requests += "start" }) { path, options ->
            requests += path
            assertEquals("/repo", options.directory ?: "/repo")
            val id = path.removePrefix("/session/").substringBefore('/')
            OpenCodeResponse(when {
                path.endsWith("/children") -> Json.array(sessions.values.filter { it.get("parentID")?.takeUnless { p -> p.isJsonNull }?.asString == id })
                path.endsWith("/message") -> Json.array(listOf(usage(id, if (id == "grand") "claude-agent" else "provider", if (id == "root") 10 else 1)))
                else -> sessions[id] ?: error("404 Session not found")
            })
        }.buildSession("grand", "/repo", now)
        assertEquals("Main | work", report.title)
        val content = report.content
        assertEquals("start", requests.first())
        // A nested session resolves to its root before listing the tree.
        assertTrue(requests.indexOf("/session/root") < requests.indexOf("/session/root/children"))
        assertTrue(content, content.contains("Session: **Main \\| work** (`root`)"))
        assertTrue(content.contains("from 4 sessions (main session and 3 nested sessions)"))
        assertTrue(content.contains("| Session | Models | Prompts | Total | Duration | Input | Output | Reasoning | Cache read | Cache rate |"))
        val rows = content.lineSequence().filter { it.startsWith("| Main") || it.contains("child |") || it.contains("Grandchild") }.toList()
        assertEquals(listOf("| Main \\| work | provider/model |", "| ↳ Earlier child | provider/model |",
            "| &nbsp;&nbsp;↳ Grandchild | claude/model |", "| ↳ Later child | provider/model |"), rows.map { it.substringBefore(" | 1 |") + " |" })
        assertTrue(content.contains("| claude | model | 1 |"))
        assertTrue(content.contains("| provider | model | 3 |"))
        assertTrue(content, content.contains("| **Total** |  | 4 | 25 |"))
        assertFalse(content.contains("## Warnings"))
    }

    @Test fun `v2 session report applies preserved original completion time only for local servers`() {
        val path = temporary.root.toPath().resolve("timing.db")
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite:${HistoryDatabase.sidecar(path, "stats")}").use { database ->
            OriginalUsageTiming.initialize(database)
            OriginalUsageTiming.insert(database, Json.obj("session_id" to "copy", "message_id" to "m", "source_session_id" to "s",
                "source_message_id" to "m", "time_created" to now - 1000, "provider_id" to "provider", "model_id" to "model",
                "time_completed" to now + 59_000, "provenance" to "v1-message"))
        }
        fun report(attachOnly: Boolean) = UsageReport(path, attachOnly = attachOnly, apiVersion = { 2 }) { route, _ ->
            OpenCodeResponse(when {
                route.endsWith("/children") -> Json.array(emptyList<Any>())
                route.endsWith("/message") -> Json.array(listOf(Json.obj("info" to message())))
                route.contains("/log") -> Json.array(emptyList<Any>())
                else -> Json.obj("id" to "copy", "directory" to "/repo", "metadata" to Json.obj("varroLegacyImport" to Json.obj("sourceSessionID" to "s")))
            })
        }.buildSession("copy", "/repo", now).content
        assertTrue(report(false), report(false).contains("| provider | model | 1 | 168 | 1m |"))
        assertTrue(report(true).contains("| provider | model | 1 | 168 | 1s |"))
    }

    @Test fun `v2 session report attributes completed compactions once with or without retained events`() {
        fun tokens(scale: Int = 1, input: Int = 10 * scale) = Json.obj("input" to input, "output" to 5 * scale, "reasoning" to 2 * scale,
            "cache" to Json.obj("read" to 3 * scale, "write" to scale))
        val model = Json.obj("providerID" to "provider", "id" to "chat")
        fun summary(id: String, vararg changes: Pair<String, Any?>) = Json.obj("type" to "compaction", "id" to id, "reason" to "auto", "status" to "completed",
            "time" to Json.obj("created" to now), "summary" to "Private summary", "model" to model, "tokens" to tokens(), *changes)
        val history = listOf(
            Json.obj("id" to "prompt", "type" to "user", "text" to "Hello", "time" to Json.obj("created" to now - 2000)),
            Json.obj("type" to "assistant", "id" to "reply", "agent" to "build", "model" to model, "tokens" to tokens(), "content" to emptyList<Any>(),
                "time" to Json.obj("created" to now - 2000, "completed" to now)),
            Json.obj("id" to "switch", "type" to "model-switched", "model" to Json.obj("providerID" to "other", "id" to "current"), "time" to Json.obj("created" to now)),
            summary("msg_summary"), summary("msg_summary"),
            summary("manual", "reason" to "manual", "model" to Json.obj("providerID" to "other", "id" to "summary"), "tokens" to tokens(2)),
            summary("missing", "model" to null), summary("running", "status" to "running"),
            summary("failed", "status" to "failed", "error" to Json.obj("message" to "failed")),
            summary("msg_fork_42"), summary("stale", "tokens" to tokens(input = 11)),
        )
        val adapter = varro.server.OpenCodeV2Adapter({ _, path, _, _ ->
            OpenCodeResponse(Json.obj("data" to if (path.endsWith("/inbox")) emptyList() else history.asReversed()))
        }, varro.server.OpenCodeV2SessionState(temporary.newFolder().toPath()))
        for (retained in listOf(false, true)) {
            val content = UsageReport(attachOnly = true, apiVersion = { 2 }) { path, options -> when {
                path.endsWith("/children") -> OpenCodeResponse(Json.array(emptyList<Any>()))
                path.endsWith("/message") -> { assertTrue(options.keepCompactionUsage); adapter.request("GET", path, null, options) }
                path.contains("/log?") -> OpenCodeResponse(Json.toElement((listOfNotNull(Json.obj("id" to "evt_summary", "type" to "session.usage.recorded",
                    "created" to now, "durable" to Json.obj("aggregateID" to "root", "seq" to 1),
                    "data" to Json.obj("sessionID" to "root", "source" to "compaction", "tokens" to tokens())).takeIf { retained }) +
                    Json.obj("type" to "log.synced", "aggregateID" to "root")).joinToString("") { "data: $it\n\n" }))
                else -> OpenCodeResponse(Json.obj("id" to "root", "directory" to "/repo", "title" to "Main task", "tokens" to tokens(5)))
            } }.buildSession("root", "/repo", now).content
            val models = content.substringAfter("## By model").substringBefore("## By session")
            assertTrue(models, models.contains("| provider | chat | 1 | 42 | 2s | 22 | 10 | 4 | 6 |"))
            assertTrue(models, models.contains("| other | summary | 0 | 42 | - | 22 | 10 | 4 | 6 |"))
            assertTrue(models, models.contains("| Unattributed | Other session usage | 0 | 21 | - | 11 | 5 | 2 | 3 |"))
            assertTrue(models, models.contains("| **Total** |  | 1 | 105 | 2s | 55 | 25 | 10 | 15 |"))
            assertFalse(models, models.contains("| Unattributed | Compaction |"))
            assertTrue(content, content.contains("| Main task | provider/chat, other/summary | 1 | 105 | 2s |"))
            assertFalse(content, content.contains("## Warnings"))
        }
        // The webview reads the same endpoint and must not receive the extra field.
        val plain = adapter.request("GET", "/session/root/message", null, varro.server.RequestOptions()).data.toString()
        assertFalse(plain.contains("compactionUsage"))
    }

    @Test fun `session report warns about unreadable nested sessions and rejects cycles`() {
        val report = UsageReport(temporary.root.toPath().resolve("missing.db")) { path, _ ->
            OpenCodeResponse(when {
                path.endsWith("/children") -> error("503 unavailable")
                path.endsWith("/message") -> Json.array(emptyList<Any>())
                else -> Json.obj("id" to "root", "directory" to "/repo")
            })
        }.buildSession("root", null, now)
        assertEquals("root", report.title)
        assertTrue(report.content.contains("_No token usage._"))
        assertTrue(report.content, report.content.contains("- Could not list nested sessions of root: 503 unavailable."))

        val cycle = UsageReport(temporary.root.toPath().resolve("missing.db")) { path, _ ->
            val id = path.removePrefix("/session/")
            OpenCodeResponse(Json.obj("id" to id, "directory" to "/repo", "parentID" to if (id == "a") "b" else "a"))
        }
        assertTrue(assertThrows(IllegalStateException::class.java) { cycle.buildSession("a", null, now) }.message!!.contains("root session of a"))
        val malformed = UsageReport(temporary.root.toPath().resolve("missing.db")) { _, _ -> OpenCodeResponse(Json.obj("id" to "other")) }
        assertThrows(IllegalArgumentException::class.java) { malformed.buildSession("a", null, now) }
    }

    @Test
    fun `benchmark explicitly selected local database read only`() {
        val selected = System.getenv("VARRO_USAGE_BENCHMARK_DB")
        org.junit.Assume.assumeTrue("Set VARRO_USAGE_BENCHMARK_DB to run the read-only benchmark", selected != null)
        val report = UsageReport(Path.of(selected!!), { error("Server must not start") }) { _, _ -> error("API must not be called") }
        for (allTime in listOf(false, true)) {
            val start = System.nanoTime()
            val content = report.build(allTime)
            println("Local usage includeAllTime=$allTime: ${(System.nanoTime() - start) / 1_000_000} ms; ${content.lineSequence().first { it.startsWith("Generated") }}")
        }
    }

    @Test fun `cache rate uses summed prompt tokens rather than averaging rates or output`() {
        val first = message().apply { add("tokens", Json.obj("input" to 100, "output" to 9_000_000, "reasoning" to 500_000, "cache" to Json.obj("read" to 900, "write" to 0))) }
        val second = message().apply { add("tokens", Json.obj("input" to 9_000, "cache" to Json.obj("read" to 0, "write" to 0))) }
        val total = UsageReport.Total().apply { add("s", first); add("s", second) }
        assertTrue(total.row("p", "m", true), total.row("p", "m", true).endsWith("| 900 | 0 | 9.0% |"))
        assertTrue(total.row("p", "m").contains("9M | 500K"))
        assertTrue(UsageReport.Total().row("p", "m").endsWith("| - |"))
    }

    @Test
    fun `local report matches REST without starting server or requesting history`() {
        val path = fixture()
        val local = UsageReport(path, { error("Server must not start") }) { _, _ -> error("API must not be called") }
            .build(true, now)
        var calls = 0
        var starts = 0
        val remote = UsageReport(temporary.root.toPath().resolve("missing.db"), { starts++ }) { route, _ ->
            calls++
            OpenCodeResponse(if (route.startsWith("/experimental")) Json.array(listOf(Json.obj("id" to "s", "directory" to "/test")))
                else Json.array(listOf(Json.obj("info" to message()))))
        }.build(true, now)
        assertEquals(remote, local)
        assertEquals(1, starts)
        assertEquals(2, calls)
        assertTrue(local.contains("| provider | model | 1 | 168 | 1s | 105 | 20 | 3 | 40 | 27.6% |"))
    }

    @Test
    fun `attach only report ignores unrelated local history`() {
        var starts = 0
        var calls = 0
        val report = UsageReport(fixture(), { starts++ }, attachOnly = true) { route, options ->
            calls++
            assertTrue(route.startsWith("/experimental/session"))
            assertTrue(options.unscoped)
            OpenCodeResponse(Json.array(emptyList<Any>()))
        }.build(true, now)
        assertEquals(1, starts)
        assertEquals(1, calls)
        assertTrue(report.contains("0 sessions scanned"))
        assertFalse(report.contains("| provider | model |"))
    }

    @Test
    fun `attach only report explains API history limit`() {
        val report = UsageReport(fixture(), attachOnly = true) { _, _ ->
            OpenCodeResponse(Json.array((1..251).map { Json.obj("id" to "remote-$it") }))
        }
        val failure = assertThrows(IllegalStateException::class.java) { report.build(true, now) }
        assertTrue(failure.message!!.contains("attach-only mode support up to 250 sessions"))
    }

    @Test
    fun `recent report excludes stale sessions and all time includes them`() {
        val path = fixture(now - 40 * 86_400_000L)
        val report = UsageReport(path) { _, _ -> error("API must not be called") }
        assertTrue(report.build(false, now).contains("0 sessions scanned"))
        assertTrue(report.build(true, now).contains("1 sessions scanned"))
    }

    @Test
    fun `database errors do not trigger expensive API fallback`() {
        val path = temporary.newFile("broken.db").toPath()
        assertThrows(java.sql.SQLException::class.java) {
            UsageReport(path) { _, _ -> error("API must not be called") }.build(false, now)
        }
    }

    @Test
    fun `local scan honors cancellation`() {
        val path = fixture()
        assertThrows(com.intellij.openapi.progress.ProcessCanceledException::class.java) {
            UsageReport(path) { _, _ -> error("API must not be called") }.build(false, now) {
                throw com.intellij.openapi.progress.ProcessCanceledException()
            }
        }
    }

    @Test
    fun `missing database fallback refuses bulk history downloads`() {
        var calls = 0
        val report = UsageReport(temporary.root.toPath().resolve("missing.db")) { _, _ ->
            calls++
            OpenCodeResponse(Json.array((1..251).map { Json.obj("id" to "s$it", "directory" to "/test") }))
        }
        assertThrows(IllegalStateException::class.java) { report.build(false, now) }
        assertEquals(1, calls)
    }

    @Test
    fun `SQLite scan can be cancelled before it returns matching messages`() {
        val path = fixture()
        DriverManager.getConnection("jdbc:sqlite:$path").use { database ->
            database.createStatement().use {
                it.execute("WITH RECURSIVE n(x) AS (VALUES(1) UNION ALL SELECT x+1 FROM n WHERE x<10000) " +
                    "INSERT INTO message SELECT 'user' || x, 's', '{\"role\":\"user\"}' FROM n")
            }
        }
        var checks = 0
        assertThrows(com.intellij.openapi.progress.ProcessCanceledException::class.java) {
            UsageReport(path) { _, _ -> error("API must not be called") }.build(false, now) {
                if (++checks >= 4) throw com.intellij.openapi.progress.ProcessCanceledException()
            }
        }
    }

    @Test
    fun `data directory follows XDG and default on all platforms`() {
        assertEquals(Path.of("/custom/history.db"), LocalUsageDatabase.defaultPath(mapOf("OPENCODE_DB" to "/custom/history.db"), "/home"))
        assertEquals(Path.of("/data/opencode/opencode.db"), LocalUsageDatabase.defaultPath(mapOf("XDG_DATA_HOME" to " /data "), "/home"))
        assertEquals(Path.of("/home/.local/share/opencode/opencode.db"), LocalUsageDatabase.defaultPath(emptyMap(), "/home"))
    }

    @Test fun `v2 import replaces original usage instead of double counting`() {
        val path = fixture()
        DriverManager.getConnection("jdbc:sqlite:$path").use { database ->
            database.createStatement().use {
                it.execute("CREATE TABLE session_v2(id TEXT PRIMARY KEY,metadata TEXT,time_updated INTEGER)")
                it.execute("CREATE TABLE session_message(id TEXT PRIMARY KEY,session_id TEXT,type TEXT,seq INTEGER,data TEXT)")
                it.execute("INSERT INTO session_v2 VALUES('copy','{\"varroLegacyImport\":{\"sourceSessionID\":\"s\"}}',$now)")
                it.execute("INSERT INTO session_message VALUES('user','copy','user',1,'{}')")
            }
            val native = message().apply {
                remove("providerID"); remove("modelID"); remove("parentID"); remove("role")
                add("model", Json.obj("providerID" to "native", "id" to "v2-model"))
            }
            database.prepareStatement("INSERT INTO session_message VALUES('assistant','copy','assistant',2,?)").use {
                it.setString(1, native.toString()); it.executeUpdate()
            }
        }
        val report = UsageReport(path) { _, _ -> error("No REST requests expected") }.build(true, now)
        assertTrue(report.contains("1 sessions scanned"))
        assertTrue(report.contains("| native | v2-model | 1 | 168 |"))
        assertFalse(report.contains("| provider | model |"))
    }

    @Test fun `migrated completion time uses matching original identity without reverting token usage`() {
        val path = fixture()
        DriverManager.getConnection("jdbc:sqlite:$path").use { database ->
            database.createStatement().use {
                it.execute("CREATE TABLE session_v2(id TEXT PRIMARY KEY,metadata TEXT,time_updated INTEGER)")
                it.execute("CREATE TABLE session_message(id TEXT PRIMARY KEY,session_id TEXT,type TEXT,seq INTEGER,data TEXT)")
                it.execute("INSERT INTO session_v2 VALUES('copy','{\"varroLegacyImport\":{\"sourceSessionID\":\"s\"}}',$now)")
            }
            val native = message().apply {
                remove("providerID"); remove("modelID")
                add("model", Json.obj("providerID" to "provider", "id" to "model"))
                getAsJsonObject("time").addProperty("completed", now + 86_400_000)
                getAsJsonObject("tokens").addProperty("input", 200)
            }
            database.prepareStatement("INSERT INTO session_message VALUES('m','copy','assistant',1,?)").use {
                it.setString(1, native.toString()); it.executeUpdate()
            }
            val report = UsageReport(path) { _, _ -> error("No REST requests expected") }.build(true, now)
            assertTrue(report, report.contains("| provider | model | 1 | 268 | 1s | 205 |"))
            // An unrelated message with the same ID must not supply the completion time.
            database.createStatement().use {
                it.execute("UPDATE message SET data=json_set(data,'$.providerID','different')")
            }
            val records = mutableListOf<com.google.gson.JsonObject>()
            LocalUsageDatabase(path).read(null, {}) { _, value -> records.add(value) }
            assertEquals(now + 86_400_000, records.single().getAsJsonObject("time").get("completed").asLong)
        }
    }

    private fun message() = Json.obj(
        "id" to "m", "role" to "assistant", "providerID" to "provider", "modelID" to "model", "parentID" to "p",
        "time" to Json.obj("created" to now - 1000, "completed" to now),
        "tokens" to Json.obj("input" to 100, "output" to 20, "reasoning" to 3, "cache" to Json.obj("read" to 40, "write" to 5)),
        "cost" to 0.25,
    )

    private fun fixture(updated: Long = now): Path {
        val path = temporary.root.toPath().resolve("usage.db")
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite:$path").use { database ->
            database.createStatement().use {
                it.execute("CREATE TABLE session (id TEXT PRIMARY KEY, time_updated INTEGER)")
                it.execute("CREATE TABLE message (id TEXT PRIMARY KEY, session_id TEXT, data TEXT)")
                it.execute("INSERT INTO session VALUES ('s', $updated)")
            }
            database.prepareStatement("INSERT INTO message VALUES ('m', 's', ?)").use {
                it.setString(1, message().toString())
                it.executeUpdate()
            }
        }
        return path
    }
}
