package varro.host

import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test
import varro.protocol.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RestartCheckTest {
    private val events = java.util.concurrent.CopyOnWriteArrayList<String>()
    private fun blockers(count: Int) = Json.obj("totalSessionCount" to count,
        "directories" to if (count == 0) emptyList() else listOf(Json.obj("directory" to "/repo", "sessionCount" to count)))
    private fun check(attachOnly: Boolean = false, restarts: Boolean = true, read: () -> JsonObject) = RestartCheck({ attachOnly }, read,
        { events += "restart"; restarts }, { events += "show ${it.int("totalSessionCount")} for ${it.int("checkId")}" }, { events += "close" })

    @Test fun `polling shows running chats and restarts once the last one finished`() {
        var running = 2
        val check = check { blockers(running) }
        check.check(4)
        running = 1
        check.check(5)
        assertEquals(listOf("show 2 for 4", "show 1 for 5"), events)
        running = 0
        check.check(6)
        // The page rejects a count of zero, so sending it would leave the screen waiting forever.
        assertEquals("restart", events.last())
        assertEquals(3, events.size)
    }

    @Test fun `a restart that cannot happen closes the screen instead of failing on every poll`() {
        check(restarts = false) { blockers(0) }.check(1)
        assertEquals(listOf("restart", "close"), events)
        events.clear()
        check(attachOnly = true, restarts = false) { error("An attached server is not inspected") }.check(1)
        assertEquals(listOf("restart", "close"), events)
    }

    @Test fun `views that poll together restart once and a failed check can be repeated`() {
        val reading = CountDownLatch(1); val release = CountDownLatch(1)
        val check = check { reading.countDown(); release.await(5, TimeUnit.SECONDS); blockers(0) }
        val first = Thread { check.check(1) }.apply { start() }
        assertTrue(reading.await(5, TimeUnit.SECONDS))
        check.check(2)
        assertTrue(events.isEmpty())
        release.countDown(); first.join(5000)
        assertEquals(listOf("restart"), events)

        var reads = 0
        val flaky = check { if (++reads == 1) error("503 unavailable") else blockers(1) }
        assertThrows(IllegalStateException::class.java) { flaky.check(3) }
        flaky.check(4)
        assertEquals("show 1 for 4", events.last())
    }
}
