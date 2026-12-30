package varro.server

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*

/** A turn woken by a completed subagent must not stay Waiting on the job it just consumed. */
class OpenCodeV2BackgroundWaitVerificationTest {
    @JvmField @Rule val temporary = TemporaryFolder()

    private data class Published(val sessionID: String, val directory: String?, val status: JsonElement)

    private fun subagent(id: String, child: String, description: String) = Json.obj(
        "kind" to "subagent", "id" to id, "sessionID" to SESSION, "childSessionID" to child, "agent" to "general",
        "description" to description, "status" to "running", "time" to Json.obj("started" to 5),
    )
    private val design = subagent("job_design", "ses_design", "Redesign the home page")
    private val review = subagent("job_review", "ses_review", "Review the copy")

    /** A native-jobs server and a publisher that, like the transport, re-reads status on demand. */
    private inner class Fixture(var jobs: List<JsonObject>) {
        var now = 0L
        val published = mutableListOf<Published>()
        val refreshes = mutableListOf<Runnable>()
        val adapter: OpenCodeV2Adapter = OpenCodeV2Adapter({ _, path, _, _ ->
            val route = path.substringBefore('?')
            OpenCodeResponse(Json.obj("data" to when {
                route == "/api/session/active" -> Json.obj()
                route == "/api/shell" -> Json.array(emptyList<Any>())
                route == "/api/experimental/job" -> Json.array(jobs.map { it.deepCopy() })
                route.startsWith("/api/session/") -> Json.obj("id" to route.removePrefix("/api/session/"), "location" to Json.obj("directory" to SITE))
                else -> error("Unexpected request $path")
            }))
        }, OpenCodeV2SessionState(temporary.newFolder().toPath()), null, { id, directory, known ->
            val status = known ?: readStatus(directory).obj(id) ?: Json.obj("type" to "idle")
            published += Published(id, directory, status)
        }, null, { refreshes += it }, clock = { now }).apply { setServerVersion("2.2.6") }

        fun readStatus(directory: String?) = adapter.request("GET", "/session/status", null, RequestOptions(directory = directory)).data.asObjectOrNull()!!
        fun observe(type: String, data: JsonObject = Json.obj()) = adapter.events(Json.obj("type" to type,
            "data" to data.apply { addProperty("sessionID", SESSION) }, "location" to Json.obj("directory" to SITE)))
        /** The projected status an idle event would show for the session now. */
        fun idleStatus() = observe("session.status.updated", Json.obj("status" to Json.obj("type" to "idle"))).single().obj("properties").obj("status")!!
        fun releaseRefreshes() { val pending = refreshes.toList(); refreshes.clear(); pending.forEach(Runnable::run) }

        /** The first turn starts the subagent; its result later wakes a second turn that ends. */
        fun wakeAfterDelivery(): List<JsonObject> {
            observe("session.execution.started")
            observe("session.step.started")
            observe("session.step.ended", Json.obj("finish" to "stop"))
            observe("session.execution.succeeded")
            // A status read while the subagent runs caches the job snapshot.
            val running = readStatus(SITE).obj(SESSION)!!
            assertEquals("busy", running.str("type"))
            assertEquals(true, running.bool("background"))
            assertEquals("subagent", running.str("backgroundKind"))
            jobs = jobs.filter { it.str("id") != "job_design" }
            observe("session.execution.started")
            observe("session.step.started")
            observe("session.step.ended", Json.obj("finish" to "stop"))
            return observe("session.execution.succeeded")
        }
    }

    @Test fun `the cached snapshot keeps the woken turn waiting until its refresh runs`() {
        val fixture = Fixture(listOf(design))
        val ended = fixture.wakeAfterDelivery().single().obj("properties").obj("status")!!
        assertEquals("busy", ended.str("type"))
        assertEquals(true, ended.bool("background"))
        assertEquals("ses_design", ended.str("backgroundSessionID"))
        // Status reads for the window's folder never reconcile a session in another directory.
        assertEquals(true, fixture.readStatus(WINDOW).obj(SESSION).bool("background"))
        assertEquals(true, fixture.idleStatus().bool("background"))
        assertEquals(1, fixture.refreshes.size)
        assertTrue(fixture.published.isEmpty())
    }

    @Test fun `the refresh re-reads the session directory and publishes idle once the turn ends`() {
        val fixture = Fixture(listOf(design))
        fixture.wakeAfterDelivery()
        fixture.releaseRefreshes()
        assertEquals(listOf(Published(SESSION, SITE, Json.obj("type" to "idle"))), fixture.published)
        assertEquals("idle", fixture.idleStatus().str("type"))
        assertEquals(Json.obj(), fixture.readStatus(SITE))
        // Verification is requested once per stale wait.
        assertTrue(fixture.refreshes.isEmpty())
    }

    @Test fun `the refresh keeps waiting when the fresh snapshot still lists other work`() {
        val fixture = Fixture(listOf(design, review))
        fixture.wakeAfterDelivery()
        fixture.releaseRefreshes()
        val published = fixture.published.single()
        assertEquals(SESSION, published.sessionID)
        assertEquals(SITE, published.directory)
        val status = published.status.asJsonObject
        assertEquals("busy", status.str("type"))
        assertEquals(true, status.bool("background"))
        assertEquals("Review the copy", status.str("backgroundCommand"))
        assertEquals("ses_review", status.str("backgroundSessionID"))
        assertEquals(true, fixture.idleStatus().bool("background"))
    }

    @Test fun `a status read that ends a wait publishes idle to other open views`() {
        val fixture = Fixture(listOf(design))
        assertEquals(true, fixture.readStatus(SITE).obj(SESSION).bool("background"))
        // The job is delivered but no turn events reach this window.
        fixture.jobs = emptyList()
        assertEquals(true, fixture.readStatus(SITE).obj(SESSION).bool("background"))
        assertTrue(fixture.published.isEmpty())
        fixture.now += 2_000
        assertEquals(Json.obj(), fixture.readStatus(SITE))
        assertEquals(listOf(Published(SESSION, SITE, Json.obj("type" to "idle"))), fixture.published)
        // Later reads do not repeat the transition.
        fixture.readStatus(SITE)
        assertEquals(1, fixture.published.size)
        assertTrue(fixture.refreshes.isEmpty())
    }

    @Test fun `a turn after a fresh snapshot needs no verification`() {
        val fixture = Fixture(listOf(design, review))
        fixture.observe("session.execution.started")
        fixture.observe("session.step.started")
        fixture.readStatus(SITE)
        fixture.observe("session.step.ended", Json.obj("finish" to "stop"))
        fixture.observe("session.execution.succeeded")
        assertTrue(fixture.refreshes.isEmpty())
        assertEquals(true, fixture.idleStatus().bool("background"))
    }

    private companion object {
        /** The session lives in /site while the editor window's folder is /window. */
        const val SITE = "/site"
        const val WINDOW = "/window"
        const val SESSION = "ses_site"
    }
}
