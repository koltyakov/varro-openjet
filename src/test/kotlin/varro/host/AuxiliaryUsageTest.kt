package varro.host

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*
import java.nio.file.Files

class AuxiliaryUsageTest {
    @get:Rule val temporary = TemporaryFolder()
    private val now = 1_800_000_000_000L
    private fun tokens(input: Int, output: Int = 0) = Json.obj("input" to input, "output" to output, "reasoning" to 0, "cache" to Json.obj("read" to 0, "write" to 0))

    @Test fun `auxiliary events and cumulative remainder survive archival without model or prompt attribution`() {
        val f = HistoryFixture(temporary.root.toPath().resolve("usage.db"))
        val session = f.session("s", updated = 1000)
        f.message(session, "assistant", "assistant", f.assistant(created = now - 1000, completed = now - 500, input = 10), 1)
        f.execute("CREATE TABLE event(id TEXT PRIMARY KEY,aggregate_id TEXT,type TEXT,created INTEGER,data TEXT)")
        for (column in listOf("cost", "tokens_input", "tokens_output", "tokens_reasoning", "tokens_cache_read", "tokens_cache_write"))
            f.execute("ALTER TABLE session_v2 ADD COLUMN $column NUMERIC NOT NULL DEFAULT 0")
        // Message 15 + recorded auxiliary 3 + undated remainder 4 = native 22 tokens.
        f.execute("UPDATE session_v2 SET cost=0.75,tokens_input=17,tokens_output=5")
        val event = Json.obj("sessionID" to "s", "source" to "generate", "tokens" to tokens(3), "cost" to 0.25,
            "providerID" to "must-not-attribute", "parentID" to "not-a-prompt", "private" to "PRIVATE")
        f.execute("INSERT INTO event VALUES('event','s','session.usage.recorded.1',?,?)", now - 100, event.toString())
        val before = Files.readAllBytes(f.path)
        val report = UsageReport(f.path, readAnnotations = { Json.obj() }) { _, _ -> error("No API") }.build(true, now)
        assertArrayEquals(before, Files.readAllBytes(f.path))
        assertTrue(report, report.contains("| Unattributed | Session generation | 0 | 3 | - |"))
        assertTrue(report, report.contains("| Unattributed | Other session usage | 0 | 4 | - |"))
        val today = report.substringAfter("## Today").substringBefore("## Last 7")
        assertFalse(today.contains("Other session usage"))
        val csv = f.csv()
        assertEquals(3, csv.rows)
        assertTrue(csv.csv, csv.csv.contains(",generate,1,1"))
        assertTrue(csv.csv, csv.csv.contains("unknown,unknown,unknown,unknown,0,4,0,0,0,0,4,0.25,0,unrecorded,,"))
        assertFalse(csv.csv.contains("must-not-attribute"))
        f.archive.archive(listOf(session))
        f.execute("DELETE FROM event"); f.execute("DELETE FROM session_message"); f.execute("DELETE FROM session_v2")
        assertEquals(csv, f.csv())
        HistoryDatabase.open(f.archive.archivePath).use { archive ->
            val stored = HistoryDatabase.query(archive, "SELECT data FROM usage_auxiliary") { it.getString(1) }
            assertEquals(2, stored.size); assertTrue(stored.none { it.contains("PRIVATE") })
        }
        Files.delete(f.path)
        assertEquals(csv, f.csv())
    }

    @Test fun `today's provider totals count compactions, one copy of imports and no fork copies like the report`() {
        val f = HistoryFixture(temporary.root.toPath().resolve("today.db"))
        val zone = java.time.ZoneId.systemDefault()
        val midnight = java.time.LocalDate.of(2026, 12, 30).atStartOfDay(zone).toInstant().toEpochMilli()
        val now = midnight + 12 * 3_600_000L
        val source = f.session("source", version = 1, updated = now - 10)
        f.message(source, "stale", "assistant", f.assistant(now - 20, now - 10), 1)
        val imported = f.session("one", updated = now, identity = "source")
        f.message(imported, "reply", "assistant", f.assistant(now - 20, now), 1)
        val older = f.session("older", updated = now)
        f.message(older, "older", "assistant", f.assistant(midnight - 2000, midnight - 1), 1)
        // Finished today, although its session was last updated yesterday.
        val overnight = f.session("overnight", updated = midnight - 1)
        f.message(overnight, "overnight", "assistant", f.assistant(midnight - 1000, midnight), 1)
        counters(f, 100, 10.0)
        event(f, "title", now, "title")
        val claude = Json.obj("providerID" to "claude-agent", "id" to "summary")
        f.message(imported, "summary", "compaction", summary(now, tokens = tokens(100), model = claude), 4)
        f.message(imported, "msg_fork_5", "compaction", summary(now, tokens = tokens(100), model = claude), 5)
        val reader = UsageReport(f.path, readAnnotations = { Json.obj() }) { _, _ -> error("No API") }
        val expected = UsageReport.Today(151, listOf("claude" to 100L, "provider" to 30L, "Unattributed" to 21L))
        assertEquals(expected, reader.today(now))
        val today = reader.build(false, now).substringAfter("## Today\n").substringBefore("\n## ")
        assertTrue(today, today.contains(Regex("\\| \\*\\*Total\\*\\* \\|  \\| \\d+ \\| 151 \\|")))
        f.archive.archive(listOf(imported))
        f.execute("DELETE FROM event"); f.execute("DELETE FROM session_message WHERE session_id='one'"); f.execute("DELETE FROM session_v2 WHERE id='one'")
        f.execute("DELETE FROM message"); f.execute("DELETE FROM session")
        assertEquals(expected, reader.today(now))
    }

    @Test fun `today's usage is null without a database and its read can be cancelled`() {
        val f = HistoryFixture(temporary.root.toPath().resolve("cancel.db"))
        f.message(f.session("one", updated = now), "reply", "assistant", f.assistant(now, now), 1)
        val reader = UsageReport(f.path, readAnnotations = { Json.obj() }) { _, _ -> error("No API") }
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            reader.today(now) { throw java.util.concurrent.CancellationException("cancelled") }
        }
        Files.delete(f.path)
        assertNull(reader.today(now))
    }

    private fun usage(scale: Int = 1, input: Int = 10 * scale) = Json.obj("input" to input, "output" to 5 * scale, "reasoning" to 2 * scale,
        "cache" to Json.obj("read" to 3 * scale, "write" to scale))
    private fun summary(created: Long = now, status: String = "completed", tokens: com.google.gson.JsonObject = usage(), cost: Double = 0.125,
        model: com.google.gson.JsonObject = Json.obj("providerID" to "provider", "id" to "chat")) = Json.obj("status" to status, "reason" to "auto",
        "summary" to "PRIVATE SUMMARY", "time" to Json.obj("created" to created), "model" to model, "tokens" to tokens, "cost" to cost)
    private fun counters(f: HistoryFixture, scale: Int, cost: Double) {
        f.execute("CREATE TABLE event(id TEXT PRIMARY KEY,aggregate_id TEXT,type TEXT,created INTEGER,data TEXT)")
        for (column in listOf("cost", "tokens_input", "tokens_output", "tokens_reasoning", "tokens_cache_read", "tokens_cache_write"))
            f.execute("ALTER TABLE session_v2 ADD COLUMN $column NUMERIC NOT NULL DEFAULT 0")
        f.execute("UPDATE session_v2 SET cost=?,tokens_input=?,tokens_output=?,tokens_reasoning=?,tokens_cache_read=?,tokens_cache_write=?",
            cost, 10 * scale, 5 * scale, 2 * scale, 3 * scale, scale)
    }
    private fun event(f: HistoryFixture, id: String, created: Long, source: String, data: com.google.gson.JsonObject = Json.obj()) =
        f.execute("INSERT INTO event VALUES(?,'one','session.usage.recorded.1',?,?)", id, created, data.apply {
            addProperty("sessionID", "one"); addProperty("source", source); add("tokens", usage()); addProperty("cost", 0.125)
        }.toString())

    @Test fun `compactions move retained events and counters to recorded models without changing totals or archives`() {
        val f = HistoryFixture(temporary.root.toPath().resolve("compaction.db"))
        val session = f.session("one", updated = now)
        f.message(session, "reply", "assistant", Json.obj("model" to Json.obj("providerID" to "provider", "id" to "chat"), "parentID" to "prompt",
            "time" to Json.obj("created" to now - 4000, "completed" to now), "tokens" to usage(), "cost" to 0.125), 1)
        counters(f, 7, 0.875)
        val old = now - 60 * 86_400_000L
        event(f, "event", old, "compaction", Json.obj("providerID" to "must-not-attribute", "modelID" to "must-not-attribute"))
        event(f, "title", now, "title")
        fun report() = UsageReport(f.path, readAnnotations = { Json.obj() }, showCacheWrite = true) { _, _ -> error("No API") }.build(true, now)
        fun section(report: String, name: String) = report.substringAfter("## $name\n").substringBefore("\n## ")
        val total = "| **Total** |  | 1 | 147 | 4s | 70 | 35 | 14 | 21 | 7 | 21.4% |"
        val before = report()
        assertTrue(before, section(before, "All time").contains(total))
        assertTrue(before, section(before, "All time").contains("| Unattributed | Compaction | 0 | 21 | - |"))
        assertTrue(before, section(before, "Undated session usage").contains("| Unattributed | Other session usage | 0 | 84 |"))
        assertFalse(before.contains("must-not-attribute"))

        f.message(session, "logged", "compaction", summary(), 4)
        f.message(session, "unlogged", "compaction", summary(tokens = usage(2), cost = 0.25,
            model = Json.obj("providerID" to "other", "id" to "summary", "variant" to "high")), 5)
        f.message(session, "failed", "compaction", summary(status = "failed"), 6)
        f.message(session, "running", "compaction", summary(status = "running"), 7)
        f.message(session, "missing", "compaction", summary(model = Json.obj("id" to "missing-provider")), 8)
        f.message(session, "msg_fork_9", "compaction", summary(), 9)
        f.message(session, "stale", "compaction", summary(tokens = usage(input = 1000)), 10)
        f.message(session, "zero", "compaction", summary(tokens = usage(0)), 11)
        f.message(session, "invalid", "compaction", summary(tokens = usage(input = -1)), 12)
        val source = Files.readAllBytes(f.path)
        val report = report()
        assertArrayEquals(source, Files.readAllBytes(f.path))
        val all = section(report, "All time")
        assertTrue(report, all.contains(total))
        assertTrue(report, all.contains("| provider | chat | 1 | 42 | 4s | 20 | 10 | 4 | 6 | 2 |"))
        assertTrue(report, all.contains("| other | summary | 0 | 42 | - | 20 | 10 | 4 | 6 | 2 |"))
        assertTrue(report, all.contains("| Unattributed | Session titles | 0 | 21 | - |"))
        assertFalse(report, all.contains("| Unattributed | Compaction |"))
        assertTrue(report, section(report, "Today").contains("| provider | chat | 1 | 21 | 4s |"))
        assertTrue(report, section(report, "Today").contains("| other | summary | 0 | 42 | - |"))
        assertTrue(report, section(report, "Undated session usage").contains("| Unattributed | Other session usage | 0 | 42 |"))
        val live = f.csv()
        assertEquals(5, live.rows)
        val day = java.time.Instant.ofEpochMilli(old).toString().take(10)
        assertTrue(live.csv, live.csv.contains("$day,provider,chat,unknown,0,10,5,2,3,1,21,0.125,0,compaction,1,1"))
        assertTrue(live.csv, live.csv.contains(",other,summary,high,0,20,10,4,6,2,42,0.25,0,compaction,1,1"))
        assertTrue(live.csv, live.csv.contains(",unknown,unknown,unknown,0,10,5,2,3,1,21,0.125,0,title,1,1"))
        assertTrue(live.csv, live.csv.contains("unknown,unknown,unknown,unknown,0,20,10,4,6,2,42,0.25,0,unrecorded,,"))

        f.archive.archive(listOf(session))
        HistoryDatabase.open(f.archive.archivePath).use { archive ->
            val stored = HistoryDatabase.query(archive, "SELECT id,data FROM usage_auxiliary") { it.getString(1) to Json.parse(it.getString(2)).asJsonObject }.toMap()
            assertEquals(setOf("event", "title", "unlogged", "native-total-residual"), stored.keys)
            assertEquals("high", stored["unlogged"].str("variant"))
            // Varro shares this file and treats any stored provider as a recorded one.
            assertFalse(stored["title"].hasNonNull("providerID")); assertFalse(stored["native-total-residual"].hasNonNull("modelID"))
            assertTrue(stored.values.none { it.toString().contains("PRIVATE") })
        }
        Files.delete(f.path)
        assertEquals(live, f.csv())
        assertEquals(all, section(report(), "All time"))
        // Archives written before attribution stored either no identity or the literal "unknown".
        for (identity in listOf("NULL", "'unknown'")) {
            HistoryDatabase.open(f.archive.archivePath, writable = true).use {
                HistoryDatabase.execute(it, "UPDATE usage_auxiliary SET data=json_set(data,'$.providerID',$identity,'$.modelID',$identity,'$.variant',NULL)")
            }
            assertTrue(section(report(), "All time").contains("| Unattributed | Compaction | 0 | 63 | - |"))
            assertTrue(f.csv().csv.contains(",unknown,unknown,unknown,0,20,10,4,6,2,42,0.25,0,compaction,1,1"))
        }
    }

    @Test fun `each compaction identifies one event and a cost outside the counters becomes unknown`() {
        val f = HistoryFixture(temporary.root.toPath().resolve("once.db"))
        val session = f.session("one", updated = now)
        val other = f.session("two", updated = now)
        counters(f, 3, 0.3)
        event(f, "first", now, "compaction"); event(f, "second", now, "compaction")
        f.message(session, "only", "compaction", summary(), 1)
        // The same counts in another session identify nothing here, and are recovered from its own counters.
        f.message(other, "foreign", "compaction", summary(cost = 9.0, model = Json.obj("providerID" to "other", "id" to "summary")), 1)
        val rows = f.csv().csv.lines()
        assertEquals(1, rows.count { it.contains(",provider,chat,unknown,0,10,5,2,3,1,21,0.125,0,compaction,1,1") })
        assertEquals(1, rows.count { it.contains(",unknown,unknown,unknown,0,10,5,2,3,1,21,0.125,0,compaction,1,1") })
        assertEquals(1, rows.count { it.contains(",other,summary,unknown,0,10,5,2,3,1,21,,0,compaction,1,0") })
        // Session one keeps 1 of 3 units and session two 2 of 3, with all of its cost.
        assertTrue(rows.toString(), rows.any { it.startsWith("unknown,unknown,unknown,unknown,0,30,15,6,9,3,63,0.35,0,unrecorded,,") })
    }

    @Test fun `stored events cannot claim internal or unknown sources`() {
        for (source in listOf("compaction-message", "unrecorded", "step")) {
            val f = HistoryFixture(temporary.newFolder().toPath().resolve("invalid.db"))
            f.session("one", updated = now)
            counters(f, 1, 0.0)
            event(f, "event", now, source, Json.obj("model" to Json.obj("providerID" to "provider", "id" to "chat")))
            assertThrows(source, IllegalArgumentException::class.java) { f.csv() }
        }
    }

    @Test fun `finite logs validate ownership sync and sources and deduplicate retained events`() {
        val event = Json.obj("id" to "evt", "type" to "session.usage.recorded", "created" to now,
            "durable" to Json.obj("aggregateID" to "s"), "data" to Json.obj("sessionID" to "s", "source" to "generate", "tokens" to tokens(7)))
        val synced = Json.obj("type" to "log.synced", "aggregateID" to "s")
        fun read(vararg events: com.google.gson.JsonObject) = AuxiliaryUsage.log(Json.toElement(events.joinToString("") { "data: $it\n\n" }), "s")
        assertEquals(1, read(event, event, synced).size)
        assertThrows(IllegalArgumentException::class.java) { read(event) }
        assertThrows(IllegalArgumentException::class.java) { read(event.deepCopy().apply { obj("durable")!!.addProperty("aggregateID", "foreign") }, synced) }
        assertThrows(IllegalArgumentException::class.java) { read(event.deepCopy().apply { obj("data")!!.addProperty("source", "step") }, synced) }
        assertThrows(IllegalArgumentException::class.java) { read(synced, event) }
    }

    @Test fun `malformed auxiliary events fail closed before archival`() {
        val f = HistoryFixture(temporary.root.toPath().resolve("invalid.db"))
        val session = f.session("s")
        f.execute("CREATE TABLE event(id TEXT PRIMARY KEY,aggregate_id TEXT,type TEXT,created INTEGER,data TEXT)")
        f.execute("INSERT INTO event VALUES('event','s','session.usage.recorded.1',100,?)",
            Json.obj("sessionID" to "foreign", "source" to "generate", "tokens" to tokens(7)).toString())
        assertThrows(IllegalArgumentException::class.java) { f.archive.archive(listOf(session)) }
        assertFalse(Files.exists(f.archive.archivePath))
    }
}
