package varro.host

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*
import java.nio.file.Files
import java.util.concurrent.ScheduledThreadPoolExecutor

class QuotaContinuationsTest {
    @JvmField @Rule val temporary = TemporaryFolder()

    @Test fun `failed preparation waits thirty seconds and consumes on the third failure`() {
        val executor = ScheduledThreadPoolExecutor(1)
        var now = 100L
        val attempts = mutableListOf<Long>()
        val errors = mutableListOf<String>()
        val service = QuotaContinuations(pool(entry(1)), { true }, { true }, { _, _ ->
            attempts += now
            error("unavailable")
        }, {}, errors::add, executor) { now }
        try {
            for (time in listOf(100L, 30_099, 30_100, 60_099, 60_100, 90_100)) {
                now = time
                service.runDue()
            }
            assertEquals(listOf(100L, 30_100L, 60_100L), attempts)
            assertEquals(listOf("unavailable"), errors)
            assertTrue(service.list().isEmpty)
        } finally { service.close(); executor.shutdownNow() }
    }

    @Test fun `another host can reschedule and Stop still cancels after take`() {
        val executor = ScheduledThreadPoolExecutor(1)
        val jet = pool(entry(1))
        var connected = false
        lateinit var service: QuotaContinuations
        var checked = false
        service = QuotaContinuations(jet, { true }, { connected }, { _, cancelled ->
            {
                assertTrue(jet.scheduled().isEmpty())
                service.stopSession("ses_1")
                assertTrue(cancelled())
                checked = true
            }
        }, {}, { fail(it) }, executor) { 1000 }
        try {
            service.cancelSession("ses_1")
            pool(entry(1))
            jet.refresh()
            service.poolChanged()
            connected = true
            service.runDue()
            assertTrue(checked)
        } finally { service.close(); executor.shutdownNow() }
    }
    private val directory get() = temporary.root.toPath()
    private val file get() = directory.resolve("continuations.json")
    private fun pool(vararg entries: com.google.gson.JsonObject) = ContinuationPool(directory).apply {
        refresh()
        entries.forEach { schedule(it) }
    }
    private fun entry(reset: Long = 2000) = Json.obj("sessionId" to "ses_1", "messageId" to "msg_error",
        "directory" to "/workspace", "resetAt" to reset, "agent" to "build",
        "model" to Json.obj("providerID" to "fixture", "modelID" to "fixture"))

    @Test fun `consumes durably before a single uncertain send and never replays after reload`() {
        val executor = ScheduledThreadPoolExecutor(1)
        val stored = pool(entry(1))
        var sends = 0
        val errors = mutableListOf<String>()
        val continuations = QuotaContinuations(stored, { true }, { true }, { _, _ ->
            {
                assertTrue(pool().scheduled().isEmpty())
                sends++
                error("uncertain response")
            }
        }, {}, errors::add, executor) { 1000 }
        try {
            continuations.runDue()
            continuations.runDue()
            assertEquals(1, sends)
            assertTrue(continuations.list().isEmpty)
            assertEquals(listOf("uncertain response"), errors)
            val restored = QuotaContinuations(pool(), { true }, { true }, { _, _ -> { sends++ } }, {}, {}, executor) { 1000 }
            restored.runDue()
            restored.close()
            assertEquals(1, sends)
        } finally { continuations.close(); executor.shutdownNow() }
    }

    @Test fun `cancellation selection changes and new activity remove pending work`() {
        for (kind in listOf("cancel", "model", "agent", "activity")) {
            val executor = ScheduledThreadPoolExecutor(1)
            var sent = false
            val service = QuotaContinuations(pool(entry()), { true }, { false }, { _, _ -> { sent = true } }, {}, {}, executor) { 1000 }
            try {
                when (kind) {
                    "cancel" -> service.update(Json.obj("sessionId" to "ses_1", "messageId" to "msg_error", "resetAt" to null))
                    "model" -> service.selectionChanged("ses_1", Json.obj("providerID" to "other", "modelID" to "other"))
                    "agent" -> service.selectionChanged("ses_1", agent = "plan")
                    else -> service.cancelSession("ses_1")
                }
                assertTrue(service.list().isEmpty)
                assertFalse(sent)
            } finally { service.close(); executor.shutdownNow() }
        }
    }

    @Test fun `failed storage cannot admit a send and failed cancellation still suppresses it`() {
        val executor = ScheduledThreadPoolExecutor(1)
        var sends = 0
        val errors = mutableListOf<String>()
        val service = QuotaContinuations(pool(entry(1)), { true }, { true },
            { _, _ -> { sends++ } }, {}, errors::add, executor) { 1000 }
        Files.writeString(file, """{"version":2}""")
        try {
            service.runDue()
            assertEquals(0, sends)
            assertEquals(1, service.list().size())
            service.cancelSession("ses_1")
            service.runDue()
            assertEquals(0, sends)
        } finally { service.close(); executor.shutdownNow() }
    }

    @Test fun `only the failed storage claim backs off across wakeups and other sessions`() {
        val executor = ScheduledThreadPoolExecutor(1)
        var now = 1000L
        val sent = mutableListOf<String>()
        val prepared = mutableListOf<String>()
        val initial = pool(entry(1), entry(3000).apply { addProperty("sessionId", "ses_2") })
        val original = Files.readString(file)
        Files.writeString(file, """{"version":2}""")
        val service = QuotaContinuations(initial, { true }, { true }, { value, _ ->
            val id = value.str("sessionId")!!
            prepared += id
            { sent += id }
        }, {}, {}, executor) { now }
        try {
            service.runDue()
            Files.writeString(file, original)
            service.wake()
            now = 3000
            service.runDue()
            assertEquals(listOf("ses_2"), sent)
            now = 30_999
            service.runDue()
            assertEquals(listOf("ses_1", "ses_2"), prepared)
            now++
            service.runDue()
            assertEquals(listOf("ses_2", "ses_1"), sent)
            assertTrue(service.list().isEmpty)
        } finally { service.close(); executor.shutdownNow() }
    }

    @Test fun `disconnect during preparation preserves the opt in until reconnect`() {
        val executor = ScheduledThreadPoolExecutor(1)
        var connected = true
        var sends = 0
        val service = QuotaContinuations(pool(entry(1)), { true }, { connected },
            { _, _ -> connected = false; { sends++ } }, {}, {}, executor) { 1000 }
        try {
            service.runDue()
            assertEquals(1, service.list().size())
            assertEquals(0, sends)
        } finally { service.close(); executor.shutdownNow() }
    }

    @Test fun `validates shared contract and ignores cancellation of a different error`() {
        assertNotNull(QuotaContinuations.parse(entry()))
        for (bad in listOf(entry().apply { addProperty("resetAt", 0) }, entry().apply { addProperty("resetAt", 1.5) },
            entry().apply { addProperty("sessionId", "__proto__") }, entry().apply { remove("model") },
            entry().apply { addProperty("agent", "bad\nagent") })) assertNull(QuotaContinuations.parse(bad))
        assertTrue(QuotaContinuations.exhausted("Your weekly usage limit is exhausted"))
        assertFalse(QuotaContinuations.exhausted("Temporary connection error"))
        val executor = ScheduledThreadPoolExecutor(1)
        val service = QuotaContinuations(pool(entry()), { true }, { false }, { _, _ -> null }, {}, {}, executor) { 1000 }
        try {
            service.update(Json.obj("sessionId" to "ses_1", "messageId" to "msg_other", "resetAt" to null))
            assertEquals(1, service.list().size())
        } finally { service.close(); executor.shutdownNow() }
    }

    @Test fun `foreign entries stay private and Stop during preparation wins before polling`() {
        val executor = ScheduledThreadPoolExecutor(1)
        val other = entry(1).apply { addProperty("directory", "/other"); addProperty("sessionId", "foreign") }
        val jet = pool(entry(1), other)
        val code = pool()
        var sends = 0
        val service = QuotaContinuations(jet, { it == "/workspace" }, { true }, { value, _ ->
            assertEquals("ses_1", value.str("sessionId"))
            code.stop("ses_1", true);
            { sends++ }
        }, {}, { fail(it) }, executor) { 1000 }
        try {
            assertEquals(Json.array(listOf(entry(1))), service.list())
            service.runDue()
            assertEquals(0, sends)
            assertTrue(service.list().isEmpty)
            assertEquals(listOf(other), code.scheduled())
        } finally { service.close(); executor.shutdownNow() }
    }

    @Test fun `two hosts prepare but only the host taking the schedule sends`() {
        val executor = ScheduledThreadPoolExecutor(1)
        val sends = mutableListOf<String>()
        val outer = pool(entry(1))
        val inner = pool()
        val other = QuotaContinuations(inner, { true }, { true }, { _, _ -> { sends.add("other") } },
            {}, { fail(it) }, executor) { 1000 }
        val jet = QuotaContinuations(outer, { true }, { true }, { _, _ ->
            other.runDue()
            val send: () -> Unit = { sends.add("jet") }
            send
        }, {}, { fail(it) }, executor) { 1000 }
        try {
            jet.runDue()
            assertEquals(listOf("other"), sends)
            assertTrue(jet.list().isEmpty)
        } finally { jet.close(); other.close(); executor.shutdownNow() }
    }
}
