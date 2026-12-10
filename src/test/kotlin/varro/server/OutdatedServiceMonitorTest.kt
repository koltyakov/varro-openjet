package varro.server

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class OutdatedServiceMonitorTest {
    @JvmField @Rule val temporary = TemporaryFolder()
    private inner class Fixture {
        val home = temporary.newFolder().toPath()
        val environment = mapOf("HOME" to home.toString(), "XDG_STATE_HOME" to home.resolve("state").toString())
        val file = OpenCodeConnection.serviceFile(environment)
        var attached = false
        var connected: Pair<String, Long?> = "http://127.0.0.1:5000" to 999L
        var live = true
        var active = Json.obj()
        var reportedPid = 123L
        var identity = "birth-1"
        var stopped = 0
        var afterActive: () -> Unit = {}
        val monitor = OutdatedServiceMonitor(environment, { "2.5.1" }, { connected }, { attached },
            { live }, { registration, path ->
                assertEquals("private-fixture-password", registration.password)
                if (path == "/api/info") Json.obj("pid" to reportedPid, "version" to "2.4.6")
                else Json.obj("data" to active).also { afterActive() }
            }, { identity }, { stopped++; live = false })
        init { register("service-1") }
        fun register(id: String) {
            Files.createDirectories(file.parent)
            Files.writeString(file, Json.stringify(Json.obj("url" to "http://127.0.0.1:4567", "pid" to 123,
                "id" to id, "version" to "2.4.6", "password" to "private-fixture-password")))
            if (!System.getProperty("os.name").startsWith("Windows"))
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
        }
    }
    @Test fun `read only discovery warns once across windows and never exposes the password`() {
        val fixture = Fixture()
        val observation = fixture.monitor.refresh()
        assertEquals("outdated", observation.state)
        assertFalse(observation.describe().contains("password"))
        assertEquals(0, fixture.stopped)
        val notices = fixture.home.resolve("notices")
        assertTrue(fixture.monitor.claimNotice(observation, notices))
        assertFalse(fixture.monitor.claimNotice(observation, notices))
        val blocked = fixture.home.resolve("not-a-directory")
        Files.writeString(blocked, "fixture")
        assertTrue(fixture.monitor.claimNotice(observation, blocked))
        assertFalse(fixture.monitor.claimNotice(observation, blocked))
    }
    @Test fun `connected external stale and unsafe registrations are not stop candidates`() {
        val fixture = Fixture()
        fixture.attached = true
        assertEquals("unchecked", fixture.monitor.refresh().state)
        fixture.attached = false
        fixture.connected = "http://127.0.0.1:4567" to 123L
        assertEquals("none", fixture.monitor.refresh().state)
        fixture.connected = "http://127.0.0.1:5000" to 999L
        fixture.reportedPid = 456L
        assertEquals("none", fixture.monitor.refresh().state)
        Files.writeString(fixture.file, """{"url":"https://remote.example","pid":123}""")
        assertEquals("unchecked", fixture.monitor.refresh().state)
        assertEquals(0, fixture.stopped)
    }
    @Test fun `explicit stop refuses busy unknown and replaced services`() {
        for (change in listOf("busy", "identity", "registration", "connection")) {
            val fixture = Fixture()
            val observation = fixture.monitor.refresh()
            when (change) {
                "busy" -> fixture.active = Json.obj("ses_active" to Json.obj())
                "identity" -> fixture.afterActive = { fixture.identity = "birth-2" }
                "registration" -> fixture.afterActive = { fixture.register("replacement") }
                else -> fixture.afterActive = { fixture.attached = true }
            }
            assertTrue(fixture.monitor.stop(observation) in setOf("busy", "changed"))
            assertEquals(0, fixture.stopped)
            assertTrue(Files.exists(fixture.file))
        }
    }
    @Test fun `explicit stop verifies idle process and leaves registration cleanup to OpenCode`() {
        val fixture = Fixture()
        assertEquals("stopped", fixture.monitor.stop(fixture.monitor.refresh()))
        assertEquals(1, fixture.stopped)
        assertTrue(Files.exists(fixture.file))
    }
    @Test fun `custom databases are never assumed to share the default service`() {
        val fixture = Fixture()
        val monitor = OutdatedServiceMonitor(fixture.environment + ("OPENCODE_DB" to "/fixture/db"),
            { error("Do not probe") }, { error("Do not probe") }, { false })
        assertEquals("unchecked", monitor.refresh().state)
    }
}
