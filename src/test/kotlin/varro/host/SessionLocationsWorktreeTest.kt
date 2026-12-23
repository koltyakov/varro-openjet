package varro.host

import com.google.gson.JsonElement
import org.junit.Assert.*
import org.junit.Test
import varro.protocol.*
import varro.server.OpenCodeResponse
import varro.server.RequestOptions

class SessionLocationsWorktreeTest {
    private class Fixture {
        var roots = listOf("/origin")
        var version = 2
        var clock = 0L
        var project = Json.obj("id" to "project", "worktree" to "/origin", "canonical" to "/origin", "vcs" to "git")
        var inventory: JsonElement = Json.array(listOf(Json.obj("directory" to "/worktrees/feature", "strategy" to "git")))
        val session = Json.obj("id" to "ses_tree", "projectID" to "project", "directory" to "/worktrees/feature", "title" to "Fixture")
        val calls = mutableListOf<String>()
        val bodies = mutableMapOf<String, JsonElement?>()
        val timeouts = mutableMapOf<String, Long?>()
        var refreshFailure: Exception? = null
        var removalFailure: Exception? = null
        val locations = SessionLocations(::request, { version }, { 1 }, { roots }, { clock })

        fun request(method: String, path: String, body: JsonElement?, options: RequestOptions): OpenCodeResponse {
            assertTrue(options.directory in roots)
            val call = "$method $path"
            calls += call
            bodies[call] = body
            timeouts[call] = options.timeoutMs
            return OpenCodeResponse(when (call) {
                "GET /project/current" -> project.deepCopy()
                "GET /session/ses_tree" -> session.deepCopy()
                "GET /experimental/worktree?projectID=project" -> inventory.deepCopy()
                "POST /experimental/worktree/refresh?projectID=project" -> { refreshFailure?.let { throw it }; Json.toElement(true) }
                "DELETE /experimental/worktree?projectID=project" -> { removalFailure?.let { throw it }; Json.toElement(true) }
                else -> error("Unexpected request $call")
            })
        }

        fun remove(directory: String? = "/worktrees/feature", hidden: Boolean = false) =
            locations.removeWorktree("ses_tree", directory, session, "project", hidden)
    }

    @Test fun `removal refreshes the saved inventory verifies the worktree and deletes it without forcing`() {
        val f = Fixture()
        // A cached inventory from before the refresh must not decide removal.
        f.locations.gitWorktrees("project", "/origin", { false })
        f.calls.clear()
        assertTrue(f.remove())
        assertEquals(listOf(
            "GET /session/ses_tree",
            "POST /experimental/worktree/refresh?projectID=project",
            "GET /experimental/worktree?projectID=project",
            "DELETE /experimental/worktree?projectID=project",
        ), f.calls)
        assertEquals(Json.obj("projectID" to "project"), f.bodies["POST /experimental/worktree/refresh?projectID=project"])
        assertEquals(Json.obj("directory" to "/worktrees/feature"), f.bodies["DELETE /experimental/worktree?projectID=project"])
        // Deleting a large checkout can outlast ordinary location reads.
        assertTrue(f.timeouts["DELETE /experimental/worktree?projectID=project"]!! > 5_000)
        // The removed worktree's inventory is read afresh afterwards.
        f.calls.clear()
        f.locations.gitWorktrees("project", "/origin", { false })
        assertEquals(listOf("GET /experimental/worktree?projectID=project"), f.calls)
    }

    @Test fun `local views of the worktree close after verification and before deletion`() {
        val f = Fixture()
        val closed = mutableListOf<String>()
        f.locations.removeWorktree("ses_tree", "/worktrees/feature", f.session, "project") {
            closed += it
            assertEquals("GET /experimental/worktree?projectID=project", f.calls.last())
        }
        assertEquals(listOf("/worktrees/feature"), closed)
        assertEquals("DELETE /experimental/worktree?projectID=project", f.calls.last())

        val unverified = Fixture().apply { inventory = com.google.gson.JsonArray() }
        assertThrows(IllegalStateException::class.java) {
            unverified.locations.removeWorktree("ses_tree", "/worktrees/feature", unverified.session, "project") { fail("Kept views must stay open") }
        }
    }

    @Test fun `only registered Git worktrees of a project scoped root count as project worktrees`() {
        fun check(directory: String = "/worktrees/feature", scope: String = "project", change: Fixture.() -> Unit = {}) =
            Fixture().apply(change).locations.isProjectWorktree(directory, scope)
        assertTrue(check())
        assertFalse(check("/worktrees/other"))
        assertFalse(check("/worktrees/feature/nested"))
        assertFalse(check(scope = "directory"))
        assertFalse(check(scope = "nested"))
        assertFalse(check { version = 1 })
        assertFalse(check { project.addProperty("vcs", "none") })
        assertFalse(check { inventory = Json.obj("malformed" to true) })
    }

    @Test fun `a failed refresh still verifies against a fresh inventory`() {
        val f = Fixture()
        f.refreshFailure = IllegalStateException("remote server")
        assertTrue(f.remove())
        assertTrue("DELETE /experimental/worktree?projectID=project" in f.calls)
    }

    @Test fun `removal is refused on V1 open folders stale locations hidden sessions and unverified worktrees`() {
        val scenarios = listOf<Pair<String, (Fixture) -> Unit>>(
            "v1" to { it.version = 1 },
            "open" to { it.roots = listOf("/origin", "/worktrees/feature") },
            "unverified" to { it.inventory = Json.array(listOf(Json.obj("directory" to "/worktrees/other", "strategy" to "git"))) },
            "copy" to { it.inventory = Json.array(listOf(Json.obj("directory" to "/worktrees/feature", "strategy" to "copy"))) },
            "malformed" to { it.inventory = Json.obj("data" to it.inventory) },
        )
        for ((name, change) in scenarios) {
            val f = Fixture()
            change(f)
            assertThrows(name, Exception::class.java) { f.remove() }
            assertFalse(name, f.calls.any { it.startsWith("DELETE") })
        }
        for ((name, remove) in listOf<Pair<String, (Fixture) -> Unit>>(
            "moved" to { it.remove("/worktrees/moved") },
            "hidden" to { it.remove(hidden = true) },
        )) {
            val f = Fixture()
            assertThrows(name, Exception::class.java) { remove(f) }
            assertFalse(name, f.calls.any { it.startsWith("DELETE") || it.startsWith("POST") })
        }
        val open = Fixture().apply { roots = listOf("/origin", "/worktrees/feature") }
        assertEquals("This worktree is open in this project. Close it before removing it.",
            assertThrows(IllegalStateException::class.java) { open.remove() }.message)
        val v1 = Fixture().apply { version = 1 }
        assertEquals("Removing worktrees requires OpenCode V2", assertThrows(IllegalStateException::class.java) { v1.remove() }.message)
        assertTrue(v1.calls.isEmpty())
    }

    @Test fun `a failed removal drops the cached inventory and reports the server error`() {
        val f = Fixture()
        f.removalFailure = IllegalStateException("Worktree has uncommitted changes")
        assertEquals("Worktree has uncommitted changes", assertThrows(IllegalStateException::class.java) { f.remove() }.message)
        f.calls.clear()
        f.locations.gitWorktrees("project", "/origin", { false })
        assertEquals(listOf("GET /experimental/worktree?projectID=project"), f.calls)
    }

    @Test fun `labels survive inventory eviction until an update invalidates them`() {
        val f = Fixture()
        // Saved-inventory reads that never reach a view do not mark labels.
        f.locations.gitWorktrees("project", "/origin", { false })
        assertFalse(f.locations.invalidateLabels("project"))
        // A labeled list read marks the project even after removal drops the cache.
        f.locations.annotate(Json.array(listOf(f.session))) { false }
        assertTrue(f.remove())
        assertFalse(f.locations.invalidateProject("project"))
        assertTrue(f.locations.invalidateLabels("project"))
        assertFalse(f.locations.invalidateLabels("project"))
        // Location labels mark it as well, and an update during a failed read still counts.
        f.locations.location("ses_tree", "/worktrees/feature", f.session, "project")
        assertTrue(f.locations.invalidateLabels("project"))
        f.inventory = Json.obj("data" to f.inventory)
        assertTrue(f.locations.annotate(Json.array(listOf(f.session))) { false }.single().asJsonObject.bool("isGitWorktree") == null)
        assertTrue(f.locations.invalidateLabels("project"))
    }

    @Test fun `open project worktrees are reconciled at most once per interval and only for Git V2 projects`() {
        val f = Fixture()
        f.locations.gitWorktrees("project", "/origin", { false })
        f.locations.refreshOpenProjectWorktrees()
        f.locations.refreshOpenProjectWorktrees()
        assertEquals(1, f.calls.count { it.startsWith("POST /experimental/worktree/refresh") })
        // List reads keep their inventory; `worktree.updated` invalidates it.
        assertEquals(1, f.calls.count { it.startsWith("GET /experimental/worktree") })
        assertTrue(f.locations.invalidateProject("project"))
        assertFalse(f.locations.invalidateProject("project"))
        f.clock += 30_000_000_000
        f.refreshFailure = IllegalStateException("remote server")
        f.locations.refreshOpenProjectWorktrees()
        assertEquals(2, f.calls.count { it.startsWith("POST /experimental/worktree/refresh") })
        f.clock += 30_000_000_000
        for (change in listOf<(Fixture) -> Unit>({ it.version = 1 }, { it.project.addProperty("vcs", "hg") }, { it.project.addProperty("id", "global") })) {
            val g = Fixture().apply { clock = f.clock }
            change(g)
            g.locations.refreshOpenProjectWorktrees()
            assertFalse(g.calls.any { it.startsWith("POST") })
        }
    }
}
