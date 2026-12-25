package varro.host

import org.junit.Assert.*
import org.junit.Test
import varro.protocol.*
import varro.server.OpenCodeResponse
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

class SchedulesTest {
    private fun row(id: String = "job_1", status: String = "active", directory: String = "/project") = Json.obj(
        "id" to id, "name" to "Fixture", "directory" to directory, "status" to status, "running" to false,
        "trigger" to Json.obj("type" to "every", "every" to "1 hour"),
        "action" to Json.obj("type" to "shell", "command" to "echo fixture"),
        "time" to Json.obj("created" to 1, "updated" to 2))

    @Test fun `a failed last run is distinct from active status and clears on recovery`() {
        val schedule = row()
        for ((outcome, label) in listOf("failed" to "Failed", "fired" to "Ran")) {
            schedule.addProperty("lastOutcome", outcome)
            val parsed = Schedules.parse(Json.array(listOf(schedule)))!!.single()
            assertEquals("active", parsed.str("status"))
            assertTrue(Schedules.canRun(parsed, true))
            assertEquals(label, Schedules.lastRunLabel(parsed))
        }
    }

    @Test fun `parses timer and event jobs rejects malformed rows and bounds output`() {
        val valid = row().apply { addProperty("lastOutput", "x".repeat(70_000)); addProperty("privateField", "not rendered") }
        val event = row("job_event").apply { add("trigger", Json.obj("type" to "event", "server" to "mcp", "event" to "changed")) }
        assertNull(Schedules.parse(Json.obj("data" to emptyList<String>())))
        val parsed = Schedules.parse(Json.array(listOf(valid, event, row().apply { remove("time") }, row().apply { addProperty("status", "unknown") })))!!
        assertEquals(2, parsed.size)
        assertEquals(65538, parsed.first().str("lastOutput")!!.length)
        assertFalse(parsed.first().has("privateField"))
        assertTrue(Schedules.canRun(parsed.first(), true))
        assertFalse(Schedules.canRun(event, true))
        assertFalse(Schedules.canDelete(valid))
        assertTrue(Schedules.canDelete(row(status = "paused")))
        assertFalse(Schedules.canDelete(row(status = "done").apply { addProperty("running", true) }))
    }

    @Test fun `lists globally counts workspace descendants and refreshes once after controls`() {
        val executor = ScheduledThreadPoolExecutor(1)
        var current = row()
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val service = Schedules({ method, path, _, options ->
            assertTrue(options.unscoped)
            assertEquals(4L * 1024 * 1024, options.maxResponseBytes)
            calls += "$method $path"
            if (method == "POST") current = row(status = "paused")
            OpenCodeResponse(Json.obj("data" to if (path == Schedules.PATH) listOf(current, row("nested", directory = "/project/nested"),
                row("foreign", directory = "/project-other"), row("done", status = "done"), row("paused", status = "paused")) else current))
        }, { true }, { 2 }, { "connection" }, { false }, executor, {})
        try {
            service.refresh()
            executor.submit {}.get(2, TimeUnit.SECONDS)
            assertEquals("available", service.state.availability)
            assertEquals(2, service.summary(listOf("/project")).int("count"))
            assertNull(service.summary(listOf("/elsewhere")))
            val source = service.state.source!!
            service.control("job_1", "pause", source)
            executor.submit {}.get(2, TimeUnit.SECONDS)
            assertEquals("paused", service.state.schedules.first().str("status"))
            assertEquals(1, calls.count { it.startsWith("POST") })
            try { service.control("job_1", "pause", source); fail() } catch (_: IllegalArgumentException) {}
            assertEquals(1, calls.count { it.startsWith("POST") })
        } finally { service.close(); executor.shutdownNow() }
    }

    @Test fun `a late run failure and a pending delete cannot affect a replacement using the same URL and job ID`() {
        val executor = ScheduledThreadPoolExecutor(1)
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        lateinit var service: Schedules
        var current = row()
        service = Schedules({ method, path, _, _ ->
            calls += method
            if (method == "POST") {
                current = row(status = "paused")
                service.statusChanged()
                error("404 Not found")
            }
            OpenCodeResponse(Json.obj("data" to if (path == Schedules.PATH) listOf(current) else current))
        }, { true }, { 2 }, { "same endpoint" }, { false }, executor, {})
        try {
            service.refresh()
            executor.submit {}.get(2, TimeUnit.SECONDS)
            val old = service.state.source!!
            service.control("job_1", "run", old)
            executor.submit {}.get(2, TimeUnit.SECONDS)
            assertTrue(service.state.runNow)
            assertEquals("paused", service.state.schedules.single().str("status"))
            val confirmation = service.state.source!!
            service.statusChanged()
            executor.submit {}.get(2, TimeUnit.SECONDS)
            service.control("job_1", "delete", confirmation)
            assertEquals(listOf("GET", "GET", "POST", "GET", "GET"), calls)
        } finally { service.close(); executor.shutdownNow() }
    }

    @Test fun `missing and disabled routes are explicit and V1 never requests them`() {
        for ((version, error) in listOf(1 to "", 2 to "404 Not found", 2 to "403 Automations are disabled")) {
            val executor = ScheduledThreadPoolExecutor(1)
            var calls = 0
            val service = Schedules({ _, _, _, _ -> calls++; error(error) }, { true }, { version }, { 1 }, { true }, executor, {})
            try {
                service.refresh()
                executor.submit {}.get(2, TimeUnit.SECONDS)
                assertEquals("unavailable", service.state.availability)
                assertNotNull(service.state.reason)
                assertEquals(if (version == 1) 0 else 1, calls)
            } finally { service.close(); executor.shutdownNow() }
        }
    }

    @Test fun `stale list cannot restore rows after reconnection`() {
        val executor = ScheduledThreadPoolExecutor(1)
        var key = 1
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val service = Schedules({ _, _, _, _ ->
            started.countDown(); release.await(2, TimeUnit.SECONDS)
            OpenCodeResponse(Json.obj("data" to listOf(row())))
        }, { true }, { 2 }, { key }, { false }, executor, {})
        try {
            service.refresh()
            assertTrue(started.await(2, TimeUnit.SECONDS))
            key++
            release.countDown()
            executor.submit {}.get(2, TimeUnit.SECONDS)
            assertTrue(service.state.schedules.isEmpty())
        } finally { release.countDown(); service.close(); executor.shutdownNow() }
    }
}
