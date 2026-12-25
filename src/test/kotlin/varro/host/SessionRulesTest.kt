package varro.host

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test
import varro.protocol.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Rules of one session through mode changes, approvals and edits. V1 appends an update and V2 replaces the list. */
class SessionRulesTest {
    private val auto = SessionPermissionRules.forMode("auto")
    private val approval = PermissionRule("bash", "npm test *", "allow")
    private val denial = PermissionRule("bash", "npm run db *", "deny")
    private val removed = PermissionRule("bash", "git push *", "deny")
    private val agent = listOf(PermissionRule("*", "*", "allow"), PermissionRule("edit", "*", "deny"))
    private val message = "POST /session/session-1/message"
    private val update = "PATCH /session/session-1"

    private inner class Server(
        val version: Int, var list: List<PermissionRule> = emptyList(), var metadata: JsonElement = JsonObject(),
        val agents: List<List<PermissionRule>>? = null, val others: List<JsonObject> = emptyList(),
    ) {
        val patches = mutableListOf<List<PermissionRule>>()
        val requests = mutableListOf<String>()
        val messages = mutableSetOf<String>()
        val notices = mutableListOf<Pair<String, Boolean>>()
        val busy = mutableSetOf<String>()
        val hidden = mutableSetOf<String>()
        val approvals = mutableListOf<JsonObject>()
        /** How many more session updates fail before they are applied. */
        var rejectedUpdates = 0
        var loseMessageReply = false
        var status = "idle"
        var now = 0L
        var onMessage: () -> Unit = {}
        val rules = SessionRules({ version }, { it in busy }, { it in hidden },
            { project -> assertEquals("project-1", project); approvals }, { text, warning -> notices += text to warning }, { now }, ::request)

        private fun request(method: String, path: String, body: JsonElement?, directory: String?): JsonElement? {
            assertEquals("/repo", directory)
            val name = "$method $path"
            synchronized(requests) { requests += name }
            val value = body.asObjectOrNull()
            when (name) {
                "GET /session/status" -> return if (status == "idle") JsonObject() else Json.obj("session-1" to Json.obj("type" to status))
                "GET /agent" -> return Json.array((agents ?: error("No agents")).map { Json.obj("permission" to it.toJson()) })
                "GET /session?roots=true&limit=1000000" -> return Json.array(others + session())
                "POST /session/session-1/abort" -> { status = "idle"; return Json.toElement(true) }
                message -> {
                    messages += value.str("messageID")!!
                    list = value.obj("tools")!!.keySet().map { PermissionRule(it, "*", "allow") }
                    onMessage()
                    if (loseMessageReply) error("timed out")
                    return Json.toElement(true)
                }
                update -> {
                    if (rejectedUpdates > 0) { rejectedUpdates--; error("socket closed") }
                    value.arr("permission")?.let {
                        val written = SessionPermissionRules.read(it)
                        patches += written
                        list = if (version == 1) list + written else written
                    }
                    value.obj("metadata")?.let { metadata = it.deepCopy() }
                }
                "GET /session/session-1" -> Unit
                else -> { assertEquals("DELETE", method); messages -= path.substringAfterLast('/'); return Json.toElement(true) }
            }
            return session()
        }

        fun session() = Json.obj("id" to "session-1", "projectID" to "project-1", "directory" to "/repo", "title" to "Current",
            "permission" to list.toJson(), "metadata" to metadata.deepCopy(), "agent" to "build",
            "model" to Json.obj("id" to "model-1", "providerID" to "provider-1"))

        fun select(mode: String) = rules.installMode("session-1", mode, agent.takeIf { mode == "default" }, "/repo")
        fun own() = rules.own("session-1", "/repo")
        fun save(vararg own: PermissionRule) = rules.update("session-1", own.toList(), agent, "/repo")
        fun approve(pattern: String = approval.pattern) = rules.allow("session-1", "bash", listOf(pattern), "/repo")
        fun send() { rules.prepareTurn("session-1", "/repo"); synchronized(requests) { requests += "SEND" } }
        /** The turn of the last message was reported and has ended. */
        fun finishTurn() { status = "idle"; busy.clear(); rules.turnReported("session-1") }

        /** V1 copies each of these into a new subagent session. */
        fun denials() = list.filter { it.action == "deny" }
        fun actionFor(command: String) = list.lastOrNull { rule ->
            rule.permission in setOf("*", "bash") && "$command ".startsWith(rule.pattern.removeSuffix("*"))
        }?.action
    }

    private fun both(test: (Int) -> Unit) = listOf(1, 2).forEach(test)

    @Test fun `an approval is added once and returns after mode rules override it`() = both { version ->
        val server = Server(version, auto)
        server.approve()
        assertEquals(auto + approval, server.list)
        assertEquals(if (version == 1) listOf(approval) else auto + approval, server.patches.single())
        server.approve()
        assertEquals(1, server.patches.size)

        val repeated = Server(version, auto + approval + auto)
        repeated.approve()
        assertEquals(auto + approval + auto + approval, repeated.list)
        for (mode in listOf("full", "default")) {
            server.select(mode)
            server.select("auto")
            assertEquals("ask", server.actionFor("npm test unit"))
            assertTrue(server.own().isEmpty())
            server.approve()
            assertEquals("allow", server.actionFor("npm test unit"))
        }
    }

    @Test fun `a broader approval does not override a session denial`() = both { version ->
        val server = Server(version, auto + denial)
        server.approve("npm run *")
        assertEquals("allow", server.actionFor("npm run lint"))
        assertEquals("deny", server.actionFor("npm run db drop"))
        assertEquals(listOf(PermissionRule("bash", "npm run *", "allow"), denial), server.own())
        val approved = server.list
        server.approve("npm run *")
        assertEquals(approved, server.list)
    }

    @Test fun `denials stay through every mode change without the mode's or agent's rules`() = both { version ->
        val server = Server(version, listOf(denial))
        for (mode in listOf("auto", "full", "default", "full", "auto", "default")) {
            server.select(mode)
            assertEquals("deny", server.actionFor("npm run db drop"))
            assertEquals(listOf(denial), server.own())
            assertEquals(mode, server.metadata.asObjectOrNull().obj("varro").str("permissionMode"))
            val edit = server.list.lastOrNull { it.permission in setOf("*", "edit") }?.action
            assertEquals(when (mode) { "full" -> "allow"; "auto" -> "ask"; else -> "deny".takeIf { version == 1 } }, edit)
        }
    }

    @Test fun `older sessions keep their denials but not those of their agent`() = both { version ->
        val metadata = Json.obj("varro" to Json.obj("permissionMode" to "default"))
        val agentOnly = Server(version, auto + agent, metadata, listOf(agent))
        agentOnly.select("full")
        assertTrue(agentOnly.own().isEmpty())
        assertEquals(PermissionRule("*", "*", "allow"), agentOnly.list.last())
        for (current in listOf(agent, agent + PermissionRule("webfetch", "*", "ask"))) {
            val server = Server(version, auto + agent + denial, metadata, listOf(emptyList(), current))
            server.select("full")
            assertEquals(listOf(denial), server.own())
        }
        // Without the agents, every denial is kept.
        val unknown = Server(version, auto + agent + denial, metadata)
        unknown.select("full")
        assertEquals(listOf(agent.last(), denial), unknown.own())
    }

    @Test fun `a session rule can be removed and edited in every mode`() = both { version ->
        for (mode in listOf("auto", "full", "default")) {
            val server = Server(version)
            server.select(mode)
            val before = server.actionFor("npm run db drop")
            server.save(denial, approval)
            assertEquals("deny", server.actionFor("npm run db drop"))
            assertEquals(listOf(approval), server.save(approval))
            // In Default, OpenCode's own configuration decides again.
            assertEquals(before.takeIf { mode != "default" }, server.actionFor("npm run db drop"))
            assertEquals("allow", server.actionFor("npm test unit"))
            assertEquals(listOf(approval), server.own())
        }
        val server = Server(version)
        val edited = approval.copy(action = "ask")
        server.save(denial)
        server.save(denial, approval)
        assertEquals(listOf(denial, edited), server.save(denial, edited))
        assertEquals(if (version == 1) listOf(listOf(denial), listOf(approval), listOf(edited))
            else listOf(listOf(denial), listOf(denial, approval), listOf(denial, edited)), server.patches)
    }

    @Test fun `default mode asks for everything when the agent rules are unknown`() = both { version ->
        val server = Server(version)
        server.select("full")
        server.rules.installMode("session-1", "default", null, "/repo")
        assertEquals("ask", server.actionFor("npm test unit"))
        // V1 ignores an empty update, which would leave full access in force.
        server.select("full")
        server.rules.installMode("session-1", "default", emptyList(), "/repo")
        assertEquals(if (version == 1) "ask" else null, server.actionFor("npm test unit"))
    }

    @Test fun `a preconfigured mode only records itself`() = both { version ->
        val server = Server(version, auto)
        server.rules.recordMode("session-1", "auto", "/repo")
        assertEquals("auto", server.metadata.asObjectOrNull().obj("varro").str("permissionMode"))
        val written = server.requests.count { it == update }
        server.rules.recordMode("session-1", "auto", "/repo")
        assertEquals(1, written)
        assertEquals(1, server.requests.count { it == update })
        assertTrue(server.patches.isEmpty())
    }

    @Test fun `removed V1 denials are not left for new subagents`() {
        for (mode in listOf("auto", "full", "default", null)) {
            val server = Server(1)
            mode?.let(server::select)
            server.save(denial, removed)
            assertEquals(listOf(denial), server.save(denial))
            assertEquals(listOf(denial), server.denials())
            assertTrue(server.messages.isEmpty())
            assertEquals(listOf(denial), server.own())
            assertEquals(when (mode) { "auto" -> "ask"; "full" -> "allow"; else -> null }, server.actionFor("npm run lint"))
            server.select("full")
            assertEquals(listOf(denial), server.own())
        }
        val approved = Server(1, listOf(denial, removed))
        approved.save(denial, removed.copy(action = "allow"))
        assertEquals(listOf(denial), approved.denials())
    }

    @Test fun `a removal from a running V1 turn finishes before the next message`() {
        val server = Server(1, listOf(denial, removed))
        server.status = "busy"
        server.save(denial)
        server.send()
        assertEquals("allow", server.actionFor("git push origin"))
        assertTrue(removed in server.denials())
        assertFalse(message in server.requests)

        server.finishTurn()
        server.send()
        assertEquals(listOf(denial), server.denials())
        assertTrue(server.messages.isEmpty())
        assertTrue(server.requests.lastIndexOf(message) < server.requests.lastIndexOf("SEND"))
        server.finishTurn()
        server.send()
        assertEquals(1, server.requests.count { it == message })
    }

    @Test fun `V1 rules are not replaced while the turn of a sent message is about to start`() {
        val server = Server(1, listOf(denial, removed))
        server.send()
        // V1 still reports the session as idle.
        server.save(denial)
        assertFalse(message in server.requests)
        // The busy event arrives, and then the turn ends.
        server.busy += "session-1"
        server.rules.turnReported("session-1")
        server.rules.settle("session-1", "/repo")
        assertFalse(message in server.requests)
        server.busy.clear()
        server.rules.settle("session-1", "/repo")
        assertEquals(listOf(denial), server.denials())

        // A turn that is never reported does not block the change forever.
        val silent = Server(1, listOf(denial, removed))
        silent.send()
        silent.now = TimeUnit.SECONDS.toNanos(31)
        silent.save(denial)
        assertEquals(listOf(denial), silent.denials())
    }

    @Test fun `messages wait until the rules of a failed V1 replacement are back`() {
        val server = Server(1, listOf(denial, removed))
        server.onMessage = { server.rejectedUpdates = 4 }
        assertThrows(IllegalStateException::class.java) { server.save(denial) }
        assertTrue(server.denials().isEmpty())
        assertThrows(IllegalStateException::class.java) { server.send() }
        assertFalse("SEND" in server.requests)
        server.send()
        assertEquals(listOf(denial), server.denials())
        assertEquals(listOf(denial), server.own())
    }

    @Test fun `a V1 replacement interrupted by a restart is finished before rules are used`() {
        for (action in listOf<(Server) -> Unit>({ it.send() }, { assertEquals(listOf(denial), it.own()) }, { it.select("full") })) {
            val interrupted = Server(1, listOf(denial, removed))
            interrupted.onMessage = { interrupted.rejectedUpdates = 9 }
            assertThrows(IllegalStateException::class.java) { interrupted.save(denial) }
            val server = Server(1, interrupted.list, interrupted.metadata)
            action(server)
            assertEquals("deny", server.actionFor("npm run db drop"))
            assertEquals(listOf(denial), server.own())
        }
    }

    @Test fun `a lost V1 reply and a turn of another client keep every denial`() {
        val next = arrayOf(denial, removed.copy(action = "allow"))
        val lost = Server(1, listOf(denial, removed)).apply { loseMessageReply = true }
        assertEquals(next.toList(), lost.save(*next))
        assertEquals(listOf(denial), lost.denials())

        val server = Server(1, listOf(denial, removed))
        server.onMessage = { server.status = "busy" }
        assertEquals(listOf(denial), server.save(denial))
        assertTrue("POST /session/session-1/abort" in server.requests)
        assertTrue(server.messages.isEmpty())
        assertEquals(true, server.notices.single().second)
        assertTrue(server.notices.single().first.startsWith("Varro stopped a turn"))
    }

    @Test fun `a message is sent only after a V1 replacement that already started`() {
        val server = Server(1, listOf(denial, removed))
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        server.onMessage = { started.countDown(); assertTrue(release.await(10, TimeUnit.SECONDS)) }
        val executor = Executors.newFixedThreadPool(2)
        try {
            val saved = executor.submit { server.save(denial) }
            assertTrue(started.await(10, TimeUnit.SECONDS))
            val sent = executor.submit { server.send() }
            assertThrows(java.util.concurrent.TimeoutException::class.java) { sent.get(100, TimeUnit.MILLISECONDS) }
            release.countDown()
            saved.get(10, TimeUnit.SECONDS)
            sent.get(10, TimeUnit.SECONDS)
        } finally { release.countDown(); executor.shutdownNow() }
        assertTrue(server.requests.indexOf("SEND") > server.requests.lastIndexOf(update))
        assertEquals(listOf(denial), server.denials())
    }

    @Test fun `a V1 server approval that overlaps a denial stays in its session`() {
        fun other(id: String, vararg rules: PermissionRule) = Json.obj("id" to id, "title" to "Release", "permission" to rules.toList().toJson())
        val same = Server(1, listOf(denial))
        val another = Server(1, others = listOf(other("session-2", denial)))
        for ((server, source) in listOf(same to "a deny rule in this session", another to "the session \"Release\"")) {
            assertTrue(server.rules.limitV1Approval("session-1", "bash", listOf("npm run *"), "/repo"))
            assertEquals("allow", server.actionFor("npm run lint"))
            assertTrue(source in server.notices.single().first)
            assertFalse(server.notices.single().second)
        }
        assertEquals("deny", same.actionFor("npm run db drop"))

        // Neither a binned chat nor unclaimed agent rules limit an approval.
        val server = Server(1, listOf(removed), others = listOf(other("binned", denial), other("old", *agent.toTypedArray(), denial)))
        server.hidden += "binned"
        assertFalse(server.rules.limitV1Approval("session-1", "bash", listOf("npm run *"), "/repo"))
        assertEquals(listOf(removed), server.list)
        assertTrue(server.notices.isEmpty())
        server.approvals += Json.obj("permission" to "bash", "pattern" to "npm run *")
        server.save(removed, denial)
        assertTrue("\"bash npm run *\" overrides the new deny rule" in server.notices.single().first)
        assertTrue(server.notices.single().second)

        assertFalse(Server(2, listOf(denial)).rules.limitV1Approval("session-1", "bash", listOf("npm run *"), "/repo"))
    }

    @Test fun `V2 sends do not read the session first`() {
        val server = Server(2, listOf(denial))
        server.send()
        assertEquals(listOf("SEND"), server.requests)
    }

    @Test fun `an id that is not a session is rejected before any request`() = both { version ->
        val server = Server(version)
        for (id in listOf("", "../config", "a/b")) assertThrows(IllegalArgumentException::class.java) { server.rules.own(id, "/repo") }
        assertTrue(server.requests.isEmpty())
    }
}
