package varro.host

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*
import varro.store.JsonJournal
import java.nio.file.Files
import java.util.concurrent.Executors

class ContinuationPoolTest {
    @JvmField @Rule val temporary = TemporaryFolder()
    private val directory get() = temporary.root.toPath()
    private val file get() = directory.resolve("continuations.json")
    private fun host() = ContinuationPool(directory)
    @Test fun `only user input counts as a prompt and assistant progress keeps the budget`() {
        val jet = host()
        jet.reserveRetry("s", "a", now = 1)
        jet.claimRetry("s", "a", "x")
        fun event(type: String) = ContinuationPool.personPrompt("session.next.prompt.admitted",
            Json.obj("sessionID" to "s", "messageID" to "input", "item" to Json.obj("type" to type),
                "timestamp" to 9), jet::prompted)
        event("synthetic")
        event("compaction")
        ContinuationPool.personPrompt("message.updated", Json.obj("info" to Json.obj("sessionID" to "s",
            "role" to "assistant", "id" to "step", "time" to Json.obj("completed" to 2))), jet::prompted)
        assertEquals(2, jet.reserveRetry("s", "b", now = 3).int("attempt"))
        jet.stop("s", true, 5)
        event("synthetic")
        val auto = OpenCodeId.automaticMessage()
        ContinuationPool.personPrompt("session.next.prompt.admitted", Json.obj("sessionID" to "s", "messageID" to auto,
            "item" to Json.obj("type" to "user"), "timestamp" to 7), jet::prompted)
        ContinuationPool.personPrompt("message.updated", Json.obj("info" to Json.obj("sessionID" to "s",
            "role" to "user", "id" to auto, "time" to Json.obj("created" to 8))), jet::prompted)
        assertTrue(jet.stopped("s"))
        event("user")
        assertFalse(jet.stopped("s"))
        assertEquals(1, jet.reserveRetry("s", "c", now = 10).int("attempt"))
    }
    private val entry = """{"sessionId":"ses_one","messageId":"msg_failed","resetAt":9000000000000,"directory":"/repo","agent":"build","model":{"providerID":"openai","modelID":"gpt"}}"""

    @Test fun `reads and writes the exact TypeScript version one document`() {
        val document = """{"version":1,"scheduled":{"ses_one":$entry},"retries":{"ses_two":{"messageId":"msg_a","attempt":1,"at":6000}},"stopped":{"ses_three":{"at":2000,"hold":true}}}"""
        Files.writeString(file, document)
        val jet = host()
        jet.refresh()
        assertEquals(listOf(Json.parse(entry)), jet.scheduled())
        assertEquals(mapOf("ses_three" to 2000L), jet.held())
        assertTrue(jet.claimRetry("ses_two", "msg_a", "msg_retry"))
        assertEquals(document.replace("6000}", """6000,"claimedAs":"msg_retry"}"""), Files.readString(file))
    }

    @Test fun `three hosts share one claim and spend the same three attempts`() {
        val hosts = List(3) { host() }
        val threads = Executors.newFixedThreadPool(3)
        try {
            for ((i, delay) in listOf(5000, 10000, 20000).withIndex()) {
                val failed = "failure$i"
                hosts.forEachIndexed { index, pool ->
                    assertEquals(Json.obj("state" to "scheduled", "messageId" to failed, "attempt" to i + 1, "at" to delay),
                        pool.reserveRetry("s", failed, now = index.toLong()))
                }
                val claims = hosts.mapIndexed { index, pool -> threads.submit<Boolean> { pool.claimRetry("s", failed, "prompt$index") } }
                assertEquals(1, claims.count { it.get() })
                assertEquals("claimed", hosts.first().reserveRetry("s", failed).str("state"))
            }
            assertEquals("exhausted", hosts.last().reserveRetry("s", "another", now = 1_819_999).str("state"))
            assertEquals(1, hosts.last().reserveRetry("s", "another", now = 1_820_000).int("attempt"))
            assertEquals(1, hosts.first().reserveRetry("other", "failure").int("attempt"))
        } finally { threads.shutdownNow() }
    }

    @Test fun `only matching unsent advances and a person restores the budget`() {
        val jet = host()
        val code = host()
        jet.reserveRetry("s", "a", now = 1)
        assertEquals(1, code.reserveRetry("s", "b", now = 2).int("attempt"))
        assertFalse(jet.claimRetry("s", "a", "x"))
        assertTrue(jet.claimRetry("s", "b", "x"))
        code.prompted("s", "x", 4)
        code.prompted("s", "older", 1)
        assertEquals("claimed", jet.reserveRetry("s", "b", unsent = "other").str("state"))
        assertEquals(2, jet.reserveRetry("s", "b", unsent = "x", now = 5).int("attempt"))
        code.prompted("s", "person", 5)
        assertEquals(1, jet.reserveRetry("s", "c", now = 7).int("attempt"))
        jet.claimRetry("s", "c", "retry")
        code.stop("s", true, 9)
        code.stop("s", false, 10)
        jet.prompted("s", "retry", 11)
        jet.prompted("s", "older", 6)
        assertFalse(jet.claimRetry("s", "c", "late"))
        assertEquals("stopped", jet.reserveRetry("s", "d").str("state"))
        assertEquals(mapOf("s" to 10L), jet.held())
        jet.prompted("s", "user", 10)
        assertEquals(1, code.reserveRetry("s", "new").int("attempt"))
        code.stop("s", true)
        jet.forget("s")
        assertEquals(1, code.reserveRetry("s", "again").int("attempt"))
    }

    @Test fun `a pending Stop blocks a claim and an older save cannot undo a newer Stop`() {
        val jet = host()
        jet.reserveRetry("s", "a", now = 1)
        assertTrue(jet.claimRetry("s", "a", "retry"))
        assertTrue(jet.isClaimed("retry"))
        assertFalse(host().isClaimed("retry"))
        assertTrue(jet.mayContinue("s", "retry"))
        val save = jet.beginStop("s", true, 10)
        assertEquals(ContinuationPool.Stop(10, true), jet.stopSince("s", 10))
        assertFalse(jet.mayContinue("s", "retry"))
        host().stop("s", false, 20)
        save()
        jet.prompted("s", "older", 15)
        assertEquals(ContinuationPool.Stop(20, true), jet.stopSince("s", 20))
        assertEquals(mapOf("s" to 20L), jet.held())
        jet.prompted("s", "person", 21)
        assertNull(jet.stopSince("s", 0))
        assertFalse(jet.mayContinue("s", "retry"))
        jet.reserveRetry("s", "b", now = 22)
        jet.prompted("s", "retry", 23)
        assertEquals(5022L, jet.retryAt("s", "b"))
    }

    @Test fun `locked claim observes a newer reservation and an unreadable file blocks automatic work`() {
        val jet = host()
        val other = host()
        jet.reserveRetry("s", "a", now = 10)
        assertFalse(jet.claimRetry("s", "a", "early", now = 4959))
        assertTrue(other.claimRetry("s", "a", "first", now = 4960))
        other.reserveRetry("s", "a", "first", now = 5010)
        assertFalse(jet.claimRetry("s", "a", "late", now = 5010))
        assertTrue(jet.claimRetry("s", "a", "second", now = 15010))
        assertTrue(jet.mayContinue("s", "second"))
        Files.writeString(file, "{broken")
        assertFalse(jet.sync())
        assertFalse(jet.mayStart("s"))
        assertFalse(jet.mayContinue("s", "second"))
    }

    @Test fun `taking a prepared Continue cannot consume its replacement`() {
        val jet = host()
        val row = Json.parse(entry).asJsonObject
        jet.schedule(row)
        val code = host()
        assertTrue(code.take("ses_one", "msg_failed"))
        code.schedule(row.apply { addProperty("resetAt", 200) })
        assertFalse(jet.take("ses_one", "msg_failed", 9000000000000L))
        assertTrue(jet.take("ses_one", "msg_failed", 200))
    }

    @Test fun `migrates once under lock without replacing existing schedules or reviving stopped sessions`() {
        val legacy = JsonJournal(directory.resolve("quota-continuations.json"))
        val original = Json.parse(entry).asJsonObject
        legacy.write(Json.obj("entries" to listOf(original, original.deepCopy().apply { addProperty("sessionId", "held") },
            original.deepCopy().apply { addProperty("sessionId", "existing") })))
        val code = host()
        code.stop("held", true)
        code.schedule(original.deepCopy().apply { addProperty("sessionId", "existing"); addProperty("messageId", "newer") })
        val jet = host()
        jet.migrate(legacy)
        assertEquals(listOf("newer", "msg_failed"), jet.scheduled().map { it.str("messageId") })
        assertTrue(code.take("ses_one", "msg_failed"))
        host().migrate(legacy)
        assertFalse(jet.take("ses_one", "msg_failed"))
        assertTrue(jet.schedule(original.deepCopy().apply { addProperty("sessionId", "held") }))
        assertTrue(jet.held().isEmpty())
    }

    @Test fun `failed migration retains the original journal until the shared file is writable`() {
        val legacy = JsonJournal(directory.resolve("quota-continuations.json"))
        val original = Json.obj("entries" to listOf(Json.parse(entry)))
        legacy.write(original)
        Files.writeString(file, """{"version":2}""")
        val jet = host()
        assertThrows(IllegalStateException::class.java) { jet.migrate(legacy) }
        assertEquals(original, legacy.read(Json.obj()))
        Files.writeString(file, """{"version":1}""")
        jet.migrate(legacy)
        assertTrue(host().take("ses_one", "msg_failed"))
        assertTrue(legacy.read(Json.obj()).arr("entries")!!.isEmpty)
    }

    @Test fun `damaged entries are ignored unknown fields disappear on change and newer files survive`() {
        Files.writeString(file, """{"version":1,"future":true,"scheduled":{"wrong":$entry},"retries":{"a":{"messageId":"x","at":1,"attempt":1.5},"b":{"messageId":"x","at":1,"attempt":1,"claimedAs":42,"extra":true}},"stopped":{"constructor":{"at":1},"c":{"at":-1}}}""")
        val pool = host()
        pool.stop("d", false, 1)
        assertEquals("""{"version":1,"scheduled":{},"retries":{"b":{"messageId":"x","attempt":1,"at":1}},"stopped":{"d":{"at":1,"hold":false}}}""", Files.readString(file))
        Files.writeString(file, """{"version":2}""")
        assertThrows(IllegalStateException::class.java) { pool.reserveRetry("s", "m") }
        assertEquals("""{"version":2}""", Files.readString(file))
    }

    @Test fun `evicts oldest first at one thousand`() {
        val stops = (1..1000).associate { "s$it" to Json.obj("at" to it, "hold" to true) }
        Files.writeString(file, Json.obj("version" to 1, "stopped" to stops).toString())
        val pool = host()
        pool.stop("s1", true)
        pool.stop("new", true)
        assertEquals(1000, pool.held().size)
        assertFalse("s2" in pool.held())
    }
}
