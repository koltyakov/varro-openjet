package varro.host

import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test
import varro.protocol.*
import varro.server.ServerEvents
import varro.settings.VarroSettings
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.CancellationException

class DailyUsageTest {
    private var now = at(30, 12)
    private var enabled = true
    private val reads = mutableListOf<() -> Unit>()
    private val tasks = ArrayDeque<() -> Unit>()
    private var result: () -> UsageReport.Today? = { usage(421_405_233) }
    private val daily = DailyUsage({ _, check -> reads.add(check); check(); result() }, { now }, tasks::addLast)

    private fun at(day: Int, hour: Int, minute: Int = 0, second: Int = 0) =
        LocalDateTime.of(2026, 12, day, hour, minute, second).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private fun usage(total: Long) = UsageReport.Today(total, listOf("claude" to total - 1_000_000, "openai" to 1_000_000L))
    private fun event(type: String, props: JsonObject = Json.obj("sessionID" to "one")) =
        requireNotNull(ServerEvents.parse(Json.obj("type" to type, "properties" to props)))
    private fun finish() = daily.event(event("session.next.step.ended"))
    private fun tick() = daily.tick(enabled)
    private fun settle(): DailyUsage.Display {
        tick()
        while (tasks.isNotEmpty()) tasks.removeFirst()()
        return tick()
    }
    private fun advance(seconds: Int): DailyUsage.Display {
        repeat(seconds) { now += 1_000; settle() }
        return settle()
    }

    @Test fun `it is off by default and reads nothing`() {
        assertFalse(VarroSettings().usageReportsShowTodayInStatusBar)
        enabled = false
        finish()
        assertEquals(DailyUsage.Display(), advance(60))
        assertTrue(reads.isEmpty())
    }

    @Test fun `shows the total with provider totals`() {
        val display = settle()
        assertEquals("421M", display.text)
        assertTrue(display.tooltip, display.tooltip.startsWith("Tokens used today: ${java.text.NumberFormat.getIntegerInstance().format(421_405_233)}\nclaude: 420.4M\nopenai: 1M\n\nUpdated at "))
        assertTrue(display.tooltip.endsWith("Click to open the usage report"))
        assertEquals(listOf("0", "999", "2K", "1M", "3B"), listOf(0L, 999, 1_500, 999_999, 2_500_000_000).map(DailyUsage::compact))
    }

    @Test fun `only finished responses refresh, at most once in 30 seconds`() {
        settle()
        for (unfinished in listOf(
            event("session.status", Json.obj("sessionID" to "one", "status" to Json.obj("type" to "busy"))),
            event("message.updated", Json.obj("info" to Json.obj("role" to "assistant", "time" to Json.obj()))),
            event("message.updated", Json.obj("info" to Json.obj("role" to "user", "time" to Json.obj("completed" to 1)))),
        )) daily.event(unfinished)
        advance(3_600)
        assertEquals(1, reads.size)
        for (finished in listOf(
            event("session.idle"), event("session.next.compaction.ended"),
            event("session.status", Json.obj("sessionID" to "one", "status" to Json.obj("type" to "idle"))),
            event("message.updated", Json.obj("info" to Json.obj("role" to "assistant", "time" to Json.obj("completed" to 1)))),
        )) {
            val before = reads.size
            daily.event(finished)
            settle()
            assertEquals(finished.type, before + 1, reads.size)
            repeat(29) { finish(); advance(1) }
            assertEquals(before + 1, reads.size)
            advance(1)
            assertEquals(before + 2, reads.size)
            advance(60)
            assertEquals(before + 2, reads.size)
        }
    }

    @Test fun `a response that finishes during a slow read refreshes again`() {
        tick()
        finish()
        now += 10_000
        tick()
        assertEquals(1, tasks.size)
        settle()
        assertEquals(1, reads.size)
        advance(20)
        assertEquals(2, reads.size)
    }

    @Test fun `resets at local midnight and discards a read that crossed it`() {
        now = at(30, 23, 59, 50)
        settle()
        result = { usage(3_000_000) }
        val midnight = advance(10)
        assertEquals("0", midnight.text)
        assertFalse(midnight.tooltip.contains("claude"))
        assertEquals("3M", advance(20).text)

        // The same after the computer slept, with a read still running.
        finish()
        now += 40_000
        tick()
        now = at(31, 23, 59, 59) + 9 * 3_600_000L
        assertEquals("0", tick().text)
        tasks.removeFirst()()
        assertEquals("0", tick().text)
        result = { usage(5_000_000) }
        assertEquals("5M", settle().text)
    }

    @Test fun `turning it off or closing hides the total and cancels a read`() {
        for (stop in listOf({ enabled = false }, { daily.close() })) {
            enabled = true
            tick()
            val read = tasks.removeFirst()
            var cancelled = false
            result = { reads.last().let { check -> assertThrows(CancellationException::class.java) { stop(); tick(); check() }; cancelled = true }; usage(2_000_000) }
            read()
            assertTrue(cancelled)
            assertEquals(DailyUsage.Display(), tick())
            assertTrue(tasks.isEmpty())
            now += 60_000
        }
    }

    @Test fun `keeps the last total when a refresh fails and explains a first failure`() {
        val failure = { error("database is locked") }
        val success = result
        result = failure
        val first = settle()
        assertEquals("⚠ Tokens", first.text)
        assertTrue(first.tooltip.contains("Could not refresh: database is locked"))
        result = success
        finish()
        assertFalse(advance(30).tooltip.contains("Could not refresh"))
        result = failure
        finish()
        val later = advance(30)
        assertEquals("421M", later.text)
        assertTrue(later.tooltip.contains("Could not refresh: database is locked"))
    }

    @Test fun `stays hidden without a local usage database`() {
        result = { null }
        assertEquals(DailyUsage.Display(), settle())
    }
}
