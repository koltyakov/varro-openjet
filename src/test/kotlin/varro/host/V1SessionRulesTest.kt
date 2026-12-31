package varro.host

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test
import varro.protocol.*

class V1SessionRulesTest {
    private enum class Fault { REJECTED, /** Applied, but the reply does not arrive. */ LOST }
    private val denial = PermissionRule("bash", "rm *", "deny")
    private val removed = PermissionRule("bash", "git push *", "deny")

    /** Stores one session as V1 does: a message with `tools` replaces its rules and an update appends. */
    private inner class Server(change: JsonObject.() -> Unit = {}) {
        var session = Json.obj("id" to "session-1", "agent" to "build",
            "model" to Json.obj("id" to "model-1", "providerID" to "provider-1", "variant" to "high"),
            "metadata" to Json.obj("varro" to Json.obj("permissionMode" to "auto")),
            "permission" to listOf(denial, removed).toJson()).apply(change)
        val requests = mutableListOf<String>()
        val messages = linkedMapOf<String, JsonObject>()
        val faults = mutableMapOf<String, MutableList<Fault?>>()
        var status = "idle"
        var stopped = 0
        var after: (String) -> Unit = {}
        val rules = V1SessionRules(::request) { stopped++ }

        fun request(method: String, path: String, body: JsonElement?): JsonElement? {
            val value = body.asObjectOrNull()
            val name = if (method == "DELETE") method else "$method " +
                if (value?.has("permission") == true) "rules" else if (value?.has("metadata") == true) "metadata" else path.substringAfterLast('/')
            requests += name
            val fault = faults[name]?.removeFirstOrNull()
            if (fault == Fault.REJECTED) error("$name rejected")
            val response = apply(method, path, value)
            after(name)
            if (fault == Fault.LOST) error("$name timed out")
            return response.deepCopy()
        }

        private fun apply(method: String, path: String, body: JsonObject?): JsonElement {
            when {
                path == "/session/status" -> return Json.obj("session-1" to Json.obj("type" to status))
                path == "/session/session-1/abort" -> { status = "idle"; return Json.toElement(true) }
                path == "/session/session-1/message" -> {
                    messages[body.str("messageID")!!] = body!!
                    session.add("permission", body.obj("tools")!!.keySet().map { PermissionRule(it, "*", "allow") }.toJson())
                    return Json.toElement(true)
                }
                method == "DELETE" -> return Json.toElement(messages.remove(path.substringAfterLast('/')) != null)
                method == "PATCH" -> {
                    session = session.deepCopy()
                    body?.get("metadata")?.let { session.add("metadata", it.deepCopy()) }
                    session.add("permission", (list() + SessionPermissionRules.read(body?.get("permission"))).toJson())
                }
            }
            return session
        }

        fun list() = SessionPermissionRules.read(session.get("permission"))
        fun denials() = list().filter { it.action == "deny" }
        fun own() = SessionPermissionRules.split(session).own
        fun copy() = session.obj("metadata").obj("varro").obj("permissionRulesReplacement")
        fun replace(mode: String? = null) = rules.replace(session, mode, listOf(denial))
    }

    @Test fun `the list is replaced through a message that keeps the selection and is deleted`() {
        val v1 = Server()
        var message: JsonObject? = null
        var copy: JsonObject? = null
        v1.after = { if (it == "POST message") { message = v1.messages.values.single(); copy = v1.copy() } }
        assertTrue(v1.replace("default"))
        assertEquals(true, message.bool("noReply"))
        assertEquals("build", message.str("agent"))
        assertEquals(Json.obj("providerID" to "provider-1", "modelID" to "model-1"), message.obj("model"))
        assertEquals("high", message.str("variant"))
        assertEquals(0, message.arr("parts")!!.size())
        assertTrue(V1SessionRules.isPlaceholderMessage(message))
        assertFalse(V1SessionRules.isPlaceholderMessage(Json.obj("tools" to Json.obj("bash" to true))))
        val fallback = SessionPermissionRules.FALLBACK
        // The copy is complete before the list is cleared.
        assertEquals((fallback + denial).toJson(), copy.arr("rules"))
        assertEquals(fallback.size, copy.int("ownStart"))
        assertEquals(fallback + denial, v1.list().drop(1))
        assertEquals(Json.obj("varro" to Json.obj("permissionMode" to "auto", "schemaVersion" to 1,
            "permissionRulesStart" to Json.obj("sessionID" to "session-1", "index" to 1 + fallback.size))), v1.session.obj("metadata"))
        assertTrue(v1.messages.isEmpty())
        assertEquals(0, v1.stopped)
    }

    @Test fun `nothing changes while the session cannot take the message`() {
        for ((status, change) in listOf<Pair<String, JsonObject.() -> Unit>>(
            "busy" to {}, "idle" to { add("revert", Json.obj("messageID" to "message-1")) }, "idle" to { remove("agent") })) {
            val v1 = Server(change)
            v1.status = status
            assertFalse(v1.replace())
            assertTrue(v1.requests.all { it.startsWith("GET") })
        }
        // A turn or an undo starts after the copy was stored.
        for (event in listOf("turn", "undo")) {
            val v1 = Server()
            v1.after = {
                if (it == "PATCH metadata" && event == "turn") v1.status = "busy"
                if (it == "GET status" && event == "undo") v1.session.add("revert", Json.obj("messageID" to "message-1"))
            }
            assertFalse(v1.replace())
            assertFalse("POST message" in v1.requests || "POST abort" in v1.requests)
            assertEquals(listOf(denial, removed), v1.denials())
        }
    }

    @Test fun `rejected and lost replies never lose a denial`() {
        for (request in listOf("PATCH metadata", "POST message")) {
            val v1 = Server()
            v1.faults[request] = mutableListOf(Fault.REJECTED)
            assertFalse(v1.replace())
            assertEquals(listOf(denial, removed), v1.denials())
        }
        for (request in listOf("POST message", "PATCH rules")) {
            val v1 = Server()
            v1.faults[request] = mutableListOf(Fault.LOST)
            assertTrue(v1.replace())
            assertEquals(listOf(denial), v1.denials())
            assertEquals(listOf(denial), v1.own())
            assertNull(v1.copy())
            assertEquals(1, v1.requests.count { it == "PATCH rules" })
        }
        val retried = Server()
        retried.faults["PATCH rules"] = mutableListOf(Fault.REJECTED)
        assertTrue(retried.replace())
        assertEquals(listOf(denial), retried.own())
    }

    @Test fun `an unfinished replacement keeps its copy and finishes after a restart`() {
        for (faults in listOf(
            mapOf("PATCH rules" to listOf(Fault.REJECTED, Fault.REJECTED), "GET session-1" to listOf(null)),
            mapOf("PATCH rules" to listOf(Fault.REJECTED), "GET session-1" to listOf(Fault.REJECTED)),
            mapOf("POST message" to listOf(Fault.LOST), "GET session-1" to listOf(Fault.REJECTED)),
            mapOf("PATCH metadata" to listOf(null, Fault.REJECTED)),
        )) {
            val v1 = Server()
            faults.forEach { (name, values) -> v1.faults[name] = values.toMutableList() }
            val failure = assertThrows(IllegalStateException::class.java) { v1.replace("full") }
            assertTrue("did not confirm the rules" in failure.message!!)
            assertNotNull(v1.copy())
            // Only the stored session is known after a restart.
            assertEquals(v1.rules.finish(v1.session.deepCopy()), v1.session)
            assertEquals(listOf(denial), v1.denials())
            assertEquals(listOf(denial), v1.own())
            assertEquals("full", SessionPermissionRules.split(v1.session).mode)
            assertNull(v1.copy())
            assertTrue(v1.messages.isEmpty())
        }
    }

    @Test fun `a turn that starts without the rules is stopped before the message is deleted`() {
        for (start in listOf("POST message", "PATCH rules")) {
            val v1 = Server()
            v1.after = { if (it == start) v1.status = "busy" }
            assertTrue(v1.replace())
            assertEquals("idle", v1.status)
            assertEquals(1, v1.stopped)
            assertTrue(v1.requests.indexOf("PATCH rules") < v1.requests.indexOf("POST abort"))
            // V1 refuses to delete a message during a turn.
            assertTrue(v1.requests.indexOf("POST abort") < v1.requests.indexOf("DELETE"))
            assertEquals(listOf(denial), v1.denials())
        }
        val v1 = Server()
        v1.after = { if (it == "POST message") v1.status = "busy" }
        v1.faults["POST abort"] = mutableListOf(Fault.REJECTED)
        assertThrows(IllegalStateException::class.java) { v1.replace() }
        assertNotNull(v1.copy())
        v1.rules.finish(v1.session)
        assertEquals("idle", v1.status)
        assertEquals(1, v1.stopped)
        assertEquals(listOf(denial), v1.denials())
    }

    @Test fun `a copy that did not clear this list is ignored`() {
        val v1 = Server()
        v1.faults["POST message"] = mutableListOf(Fault.REJECTED)
        v1.replace()
        assertNotNull(v1.copy())
        v1.requests.clear()
        val fork = v1.session.deepCopy().apply { addProperty("id", "fork") }
        assertSame(v1.session, v1.rules.finish(v1.session))
        assertSame(fork, v1.rules.finish(fork))
        assertTrue(v1.requests.isEmpty())
    }

    @Test fun `the rules follow others that were added to the cleared list`() {
        val v1 = Server()
        v1.faults["PATCH rules"] = mutableListOf(Fault.REJECTED, Fault.REJECTED)
        assertThrows(IllegalStateException::class.java) { v1.replace() }
        val added = PermissionRule("edit", "*", "ask")
        v1.request("PATCH", "/session/session-1", Json.obj("permission" to listOf(added).toJson()))
        v1.rules.finish(v1.session)
        assertEquals(listOf(added, denial), v1.list().drop(1))
        assertEquals(listOf(denial), v1.own())
    }

    @Test fun `replaced denials and external directory rules are the ones subagents inherit`() {
        val directory = PermissionRule("external_directory", "/tmp/*", "allow")
        assertTrue(V1SessionRules.leavesInherited(listOf(denial), emptyList()))
        assertTrue(V1SessionRules.leavesInherited(listOf(denial), listOf(denial.copy(action = "allow"))))
        assertTrue(V1SessionRules.leavesInherited(listOf(directory), emptyList()))
        assertFalse(V1SessionRules.leavesInherited(listOf(denial, directory), listOf(directory, denial)))
        assertFalse(V1SessionRules.leavesInherited(listOf(denial.copy(action = "allow")), emptyList()))
    }

    @Test fun `message ids sort in order within one millisecond`() {
        val ids = List(50) { OpenCodeId.message(1_800_000_000_000) }
        assertEquals(ids.sorted(), ids)
        assertTrue(ids.all { it.matches(Regex("msg_[0-9a-f]{12}[0-9A-Za-z]{14}")) })
        for (id in listOf(OpenCodeId.message(), OpenCodeId.automaticMessage())) {
            assertTrue(OpenCodeId.renew(id) > id)
            assertEquals(OpenCodeId.isAutomatic(id), OpenCodeId.isAutomatic(OpenCodeId.renew(id)))
        }
    }
}
