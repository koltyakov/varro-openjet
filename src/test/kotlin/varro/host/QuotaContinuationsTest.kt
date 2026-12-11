package varro.host

import com.google.gson.JsonArray
import org.junit.Assert.*
import org.junit.Test
import varro.protocol.*
import java.util.concurrent.ScheduledThreadPoolExecutor

class QuotaContinuationsTest {
    private fun entry(reset: Long = 2000) = Json.obj("sessionId" to "ses_1", "messageId" to "msg_error",
        "directory" to "/workspace", "resetAt" to reset, "agent" to "build",
        "model" to Json.obj("providerID" to "fixture", "modelID" to "fixture"))

    @Test fun `consumes durably before a single uncertain send and never replays after reload`() {
        val executor = ScheduledThreadPoolExecutor(1)
        var stored = Json.array(listOf(entry(1)))
        var sends = 0
        val errors = mutableListOf<String>()
        val continuations = QuotaContinuations(stored, { stored = it.deepCopy() }, { true }, { _, _ ->
            {
                assertTrue(stored.isEmpty)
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
            val restored = QuotaContinuations(stored, {}, { true }, { _, _ -> { sends++ } }, {}, {}, executor) { 1000 }
            restored.runDue()
            restored.close()
            assertEquals(1, sends)
        } finally { continuations.close(); executor.shutdownNow() }
    }

    @Test fun `cancellation selection changes and new activity remove pending work`() {
        for (kind in listOf("cancel", "model", "agent", "activity")) {
            val executor = ScheduledThreadPoolExecutor(1)
            var sent = false
            val service = QuotaContinuations(Json.array(listOf(entry())), {}, { false }, { _, _ -> { sent = true } }, {}, {}, executor) { 1000 }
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
        val service = QuotaContinuations(Json.array(listOf(entry(1))), { error("disk full") }, { true },
            { _, _ -> { sends++ } }, {}, errors::add, executor) { 1000 }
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
        var writes = 0
        val initial = Json.array(listOf(entry(1), entry(3000).apply { addProperty("sessionId", "ses_2") }))
        val service = QuotaContinuations(initial, { if (++writes == 1) error("disk full") }, { true }, { value, _ ->
            val id = value.str("sessionId")!!
            prepared += id
            { sent += id }
        }, {}, {}, executor) { now }
        try {
            service.runDue()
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
        val service = QuotaContinuations(Json.array(listOf(entry(1))), {}, { connected },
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
        val service = QuotaContinuations(Json.array(listOf(entry())), {}, { false }, { _, _ -> null }, {}, {}, executor) { 1000 }
        try {
            service.update(Json.obj("sessionId" to "ses_1", "messageId" to "msg_other", "resetAt" to null))
            assertEquals(1, service.list().size())
        } finally { service.close(); executor.shutdownNow() }
    }
}
