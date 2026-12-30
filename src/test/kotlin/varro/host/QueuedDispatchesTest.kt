package varro.host

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*

class QueuedDispatchesTest {
    @JvmField @Rule val temporary = TemporaryFolder()

    @Test fun `Stop revokes an active lease but a posted request can still complete`() {
        for (posted in listOf(false, true)) {
            val original = Json.array(listOf(Json.obj("id" to "item", "sessionId" to "s")))
            val queue = QueuedDispatches(temporary.root.toPath().resolve("$posted.json"), original)
            val lease = queue.claim("sidebar", "s", "item", false)!!
            val request = Json.obj("method" to "POST", "path" to "/session/s/prompt_async",
                "queuedMessageDispatch" to Json.obj("itemId" to "item", "lease" to lease),
                "body" to Json.obj("messageID" to "msg"))
            assertTrue(queue.admit("sidebar", request))
            assertTrue(queue.mayPost("sidebar", "s", "item", lease))
            queue.pauseSessions(mapOf("s" to 10L))
            assertFalse(queue.mayPost("sidebar", "s", "item", lease))
            queue.complete(request, posted, rejected = !posted)
            queue.update("sidebar", original)
            if (posted) assertTrue(queue.messages().isEmpty)
            else {
                assertNull(queue.claim("sidebar", "s", "item", false))
                assertEquals(10L, queue.messages().single().asJsonObject.long("heldAt"))
                queue.update("sidebar", original.deepCopy().apply { single().asJsonObject.addProperty("heldAt", 10) })
                assertNotNull(queue.claim("sidebar", "s", "item", false))
            }
        }
    }

    @Test fun `only a matching heldAt can resume and the same Stop cannot revoke that decision after restart`() {
        val file = temporary.root.toPath().resolve("queue.json")
        fun snapshot(held: Any?) = Json.array(listOf(Json.obj("id" to "item", "sessionId" to "s", "heldAt" to held)))
        val queue = QueuedDispatches(file, Json.array(listOf(Json.obj("id" to "item", "sessionId" to "s"))))
        queue.pauseSessions(mapOf("s" to 100L))
        for (bad in listOf(null, "100", 100.5, 9_007_199_254_740_992L))
            assertThrows(IllegalArgumentException::class.java) { queue.update("sidebar", snapshot(bad)) }
        queue.update("sidebar", snapshot(99))
        assertTrue(queue.messages().single().asJsonObject.bool("paused") == true)
        queue.update("sidebar", snapshot(100))
        val restored = QueuedDispatches(file, snapshot(0))
        val lease = restored.claim("sidebar", "s", "item", false)
        assertNotNull(lease)
        assertFalse(restored.pauseSessions(mapOf("s" to 100L)))
        assertEquals(lease, restored.claim("sidebar", "s", "item", false))
        assertTrue(restored.pauseSessions(mapOf("s" to 101L)))
        assertNull(restored.claim("sidebar", "s", "item", false))
    }

    @Test fun `automatic claim refreshes another hosts Stop before polling and revokes pending leases`() {
        val dir = temporary.root.toPath()
        val path = dir.resolve("queue.json")
        val messages = Json.array(listOf("a", "b", "c").map { Json.obj("id" to it, "sessionId" to it) })
        val queue = QueuedDispatches(path, messages)
        val jet = ContinuationPool(dir, onHeld = { queue.pauseSessions(it) })
        val code = ContinuationPool(dir)
        jet.refresh()
        assertNotNull(queue.claim("sidebar", "b", "b", false))
        code.stop("a", true)
        code.stop("b", true)
        code.stop("c", false)
        assertNull(queue.claim("sidebar", "a", "a", false, jet::refresh))
        assertNull(queue.claim("sidebar", "b", "b", false))
        assertNotNull(queue.claim("sidebar", "c", "c", false))
        assertNotNull(queue.claim("sidebar", "a", "a", true) { fail("Manual steer should not wait") })
        assertNull(QueuedDispatches(path, messages).claim("sidebar", "a", "a", false))
    }

    @Test fun `held sessions stop running and paused Ralph managers and iterations only`() {
        fun run(child: String, status: String) = Json.obj("status" to status, "config" to Json.obj("workspaceDirectory" to "/repo"),
            "iterations" to listOf(Json.obj("childSessionId" to child)))
        val initial = Json.obj("a" to run("x", "running"), "b" to run("y", "paused"), "c" to run("z", "running"))
        val runner = RalphRunner(initial, "/repo", {}, {}, { _, _, _, _ -> null }, { _, _ -> null })
        try {
            runner.stopRunsOf(setOf("a", "y"))
            val runs = runner.snapshot().obj("runs")
            assertEquals("stopped", runs.obj("a").str("status"))
            assertEquals("stopped", runs.obj("b").str("status"))
            assertEquals("running", runs.obj("c").str("status"))
        } finally { runner.close() }
    }

    @Test fun `a pause revokes automatic admission but preserves a manual steer across other session claims`() {
        val item = Json.obj("id" to "item", "sessionId" to "s")
        val other = Json.obj("id" to "other", "sessionId" to "s2")
        val queue = QueuedDispatches(temporary.root.toPath().resolve("queue.json"), Json.array(listOf(item, other)))
        val automatic = queue.claim("sidebar", "s", "item", false)!!
        assertNull(queue.claim("sidebar", "s", "item", true))
        item.addProperty("paused", true)
        queue.update("sidebar", Json.array(listOf(item, other)))
        fun request(lease: Long) = Json.obj("method" to "POST", "path" to "/session/s/prompt_async",
            "queuedMessageDispatch" to Json.obj("itemId" to "item", "lease" to lease), "body" to Json.obj())
        assertFalse(queue.admit("sidebar", request(automatic)))
        val manual = queue.claim("sidebar", "s", "item", true)!!
        queue.update("sidebar", Json.array(listOf(item, other)))
        assertNotNull(queue.claim("sidebar", "s2", "other", false))
        assertNull(queue.claim("sidebar", "s", "item", false))
        assertEquals(manual, queue.claim("sidebar", "s", "item", true))
        assertTrue(queue.admit("sidebar", request(manual)))
    }

    @Test fun `queued follow-up title survives restart and write-ahead admission without changing the prompt`() {
        val path = temporary.root.toPath().resolve("queue.json")
        val item = Json.obj("id" to "item", "sessionId" to "s", "messageId" to "msg_fixture", "text" to "Run only the parser tests",
            "followupTitle" to "Test parser", "ownerViewId" to "editor", "droppedFiles" to emptyList<Any>(), "clipboardImages" to emptyList<Any>())
        val queue = QueuedDispatches(path, Json.array(emptyList<Any>()))
        queue.update("editor", Json.array(listOf(item)))
        val restored = QueuedDispatches(path, Json.array(emptyList<Any>()))
        assertEquals(item, restored.messages().single())
        val lease = restored.claim("editor", "s", "item", false)!!
        assertTrue(restored.admit("editor", Json.obj("method" to "POST", "path" to "/session/s/prompt_async",
            "queuedMessageDispatch" to Json.obj("itemId" to "item", "lease" to lease),
            "body" to Json.obj("messageID" to "msg_fixture", "followupTitle" to "Test parser"))))
        val admitted = QueuedDispatches(path, Json.array(emptyList<Any>())).messages().single().asJsonObject
        assertEquals("Test parser", admitted.str("followupTitle"))
        assertEquals("Run only the parser tests", admitted.str("text"))
    }

    @Test fun `invalid queued follow-up labels reject the update without overwriting durable messages`() {
        val path = temporary.root.toPath().resolve("queue.json")
        val queue = QueuedDispatches(path, Json.array(emptyList<Any>()))
        val valid = Json.obj("id" to "item", "sessionId" to "s", "text" to "Prompt")
        queue.update("sidebar", Json.array(listOf(valid)))
        for (label in listOf("", "x".repeat(41), "two\nlines", "unsafe\u202e")) {
            try { queue.update("sidebar", Json.array(listOf(valid.deepCopy().apply { addProperty("followupTitle", label) }))); fail("Expected invalid label") }
            catch (_: IllegalArgumentException) { }
            assertEquals(Json.array(listOf(valid)), QueuedDispatches(path, Json.array(emptyList<Any>())).messages())
        }
    }
}
