package varro.server

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*
import java.util.Base64

class OpenCodeV2SyncTest {
    @JvmField @Rule val temporary = TemporaryFolder()
    private fun adapter(wire: (String, String, JsonElement?) -> JsonElement?) = OpenCodeV2Adapter(
        { method, path, body, _ -> OpenCodeResponse(wire(method, path, body)) }, OpenCodeV2SessionState(temporary.newFolder().toPath()))
    private fun fails(text: String, action: () -> Unit) {
        try { action(); fail("Expected $text") } catch (expected: IllegalArgumentException) { assertTrue(expected.message, expected.message!!.contains(text)) }
    }
    private fun form() = Json.obj("id" to "frm", "sessionID" to "child", "title" to "Connection", "metadata" to Json.obj("tool" to Json.obj("id" to "call", "messageID" to "msg")),
        "fields" to listOf(Json.obj("key" to "enabled", "type" to "boolean", "default" to false, "hidden" to true),
            Json.obj("key" to "choice", "type" to "string", "when" to listOf(Json.obj("key" to "enabled", "op" to "eq", "value" to true)),
                "options" to listOf(Json.obj("label" to "Same", "value" to "a"), Json.obj("label" to "Same", "value" to "b")))))

    @Test fun `redo parks a lone fork notice across the runner wake even on cancellation or failure`() {
        val notice = Json.obj("id" to "msg_fork_notice_ses", "type" to "synthetic", "delivery" to "queue",
            "payload" to Json.obj("text" to "Fork", "metadata" to Json.obj("origin" to "parent")))
        for (mode in listOf("normal", "cancel", "failure", "mixed")) {
            val calls = mutableListOf<String>()
            var cancelled = false
            val native = adapter { verb, path, body ->
                calls += "$verb $path"
                when (path) {
                    "/api/session/ses/inbox" -> Json.obj("data" to if (mode == "mixed") listOf(notice, Json.obj("type" to "user")) else listOf(notice))
                    "/api/session/ses/inbox/msg_fork_notice_ses" -> { cancelled = mode == "cancel"; null }
                    "/api/session/ses/revert" -> if (mode == "failure") error("revert failed") else null
                    "/api/experimental/session/ses/wait" -> null
                    "/api/session/ses/synthetic" -> {
                        assertEquals(Json.obj("id" to "msg_fork_notice_ses", "delivery" to "queue", "resume" to false,
                            "text" to "Fork", "metadata" to Json.obj("origin" to "parent")), body)
                        null
                    }
                    "/api/session/ses" -> Json.obj("data" to Json.obj("id" to "ses"))
                    else -> error(path)
                }
            }
            val result = runCatching { native.request("POST", "/session/ses/unrevert", null, RequestOptions(isCancelled = { cancelled })) }
            when (mode) {
                "cancel" -> assertTrue(result.exceptionOrNull() is java.util.concurrent.CancellationException)
                "failure" -> assertEquals("revert failed", result.exceptionOrNull()?.message)
                else -> assertEquals("ses", result.getOrThrow().data.asObjectOrNull().str("id"))
            }
            assertEquals(buildList {
                add("GET /api/session/ses/inbox")
                if (mode != "mixed") add("DELETE /api/session/ses/inbox/msg_fork_notice_ses")
                add("DELETE /api/session/ses/revert")
                if (mode != "mixed") {
                    if (mode != "failure") add("POST /api/experimental/session/ses/wait")
                    add("POST /api/session/ses/synthetic")
                }
                if (mode == "mixed" || mode == "normal") add("GET /api/session/ses")
            }, calls)
        }
    }

    @Test fun `prompts from another session keep their sender while waiting and in history`() {
        fun metadata(id: Any?) = Json.obj("sessionOrigin" to Json.obj("sessionID" to id))
        fun prompt(metadata: JsonObject) = Json.obj("id" to "msg_steer", "type" to "user", "text" to "Focus on the adapter",
            "time" to Json.obj("created" to 3), "metadata" to metadata)
        fun admitted(type: String, metadata: JsonObject) = OpenCodeV2Events.project(Json.obj("type" to "session.inbox.enqueued", "data" to Json.obj(
            "sessionID" to "ses_one", "inboxID" to "msg_steer", "item" to Json.obj("type" to type, "payload" to Json.obj("metadata" to metadata)))), Json.obj())
            .single().also { assertEquals("session.next.prompt.admitted", it.str("type")) }.obj("properties")
        assertEquals("ses_source", admitted("user", metadata("ses_source")).str("originSessionID"))
        assertEquals("msg_steer", admitted("user", metadata("ses_source")).str("messageID"))
        assertFalse(admitted("synthetic", metadata("ses_source"))!!.has("originSessionID"))

        val native = adapter { _, path, _ -> Json.obj("data" to if (!path.endsWith("/inbox")) emptyList<Any>() else listOf(Json.obj(
            "id" to "msg_steer", "sessionID" to "ses_one", "type" to "user", "delivery" to "steer", "time" to Json.obj("created" to 3),
            "payload" to Json.obj("text" to "Focus on the adapter", "metadata" to metadata("ses_source"))))) }
        val waiting = native.request("GET", "/session/ses_one/message", null, RequestOptions()).data.asArrayOrNull()!!.single().asObjectOrNull().obj("info")
        assertEquals("ses_source", waiting.str("originSessionID")); assertEquals("steer", waiting.str("pendingDelivery"))
        val delivered = OpenCodeV2Projection.message(prompt(metadata("ses_source")), "ses_one").obj("info")
        assertEquals("ses_source", delivered.str("originSessionID")); assertFalse(delivered!!.has("pendingDelivery"))

        // Only OpenCode's own metadata counts, and a session cannot name itself.
        for (id in listOf(null, "ses_one", "ses_bad/path", 123)) {
            assertFalse("$id", OpenCodeV2Projection.message(prompt(metadata(id)), "ses_one").obj("info")!!.has("originSessionID"))
            assertFalse("$id", admitted("user", metadata(id))!!.has("originSessionID"))
        }
    }

    @Test fun `a waiting message changed by another client reaches the view`() {
        for (type in listOf("session.inbox.cancelled", "session.inbox.delivery.changed")) {
            val event = OpenCodeV2Events.project(Json.obj("type" to type, "data" to Json.obj("sessionID" to "ses_one", "inboxID" to "msg_steer")), Json.obj()).single()
            assertEquals("session.next.inbox.updated", event.str("type"))
            assertEquals(Json.obj("sessionID" to "ses_one", "messageID" to "msg_steer"), event.obj("properties"))
            assertNotNull(ServerEvents.parse(event))
        }
    }

    @Test fun `a finished turn keeps its server time until another turn starts`() {
        val native = adapter { method, path, _ -> error("Unexpected $method $path") }
        fun execution(state: String, at: Long) = native.events(Json.obj("type" to "session.execution.$state", "created" to at, "data" to Json.obj("sessionID" to "ses_one")))
        assertNull(native.executionEndedAt("ses_one"))
        execution("started", 1000); assertNull(native.executionEndedAt("ses_one"))
        execution("succeeded", 2000); assertEquals(2000L, native.executionEndedAt("ses_one"))
        assertNull(native.executionEndedAt("ses_two"))
        execution("started", 3000); assertNull(native.executionEndedAt("ses_one"))
        execution("interrupted", 4000); assertNull(native.executionEndedAt("ses_one"))
    }

    @Test fun `native parent identity overrides stale compatibility annotations`() {
        val state = OpenCodeV2SessionState(temporary.newFolder().toPath())
        state.update("child", Json.obj("parentID" to "stale-parent"))
        val native = OpenCodeV2Adapter({ _, _, _, _ -> OpenCodeResponse(Json.obj("data" to Json.obj("id" to "child", "parentID" to "native-parent"))) }, state)
        assertEquals("native-parent", native.request("GET", "/session/child", null, RequestOptions()).data.asObjectOrNull().str("parentID"))
    }

    @Test fun `native forms retain keyed fields conditions defaults and tool attribution`() {
        val native = form(); val projected = OpenCodeV2Projection.form(native)
        assertEquals(native, projected.obj("form")); assertEquals("native-form", projected.str("kind"))
        assertEquals("call", projected.obj("tool").str("callID")); assertEquals(false, projected.arr("questions")!!.single().asJsonObject.bool("custom"))
        val event = OpenCodeV2Events.project(Json.obj("type" to "form.created", "data" to Json.obj("form" to native)), Json.obj()).single()
        assertEquals(projected, event.obj("properties"))
        val settled = OpenCodeV2Events.project(Json.obj("type" to "form.replied", "data" to Json.obj("id" to "frm", "sessionID" to "child", "answer" to Json.obj("secret" to "excluded"))), Json.obj()).single()
        assertEquals(Json.obj("sessionID" to "child", "requestID" to "frm"), settled.obj("properties"))
    }

    @Test fun `global MCP forms never enter session snapshots events or reply state`() {
        val global = form().apply { addProperty("id", "frm_global"); addProperty("sessionID", "global") }
        val requests = mutableListOf<String>()
        val native = adapter { method, path, _ ->
            requests += "$method $path"
            assertEquals("GET", method)
            assertEquals("/api/form?location%5Bdirectory%5D=%2Frepo", path)
            Json.obj("data" to listOf(global, form()))
        }
        assertTrue(native.events(Json.obj("type" to "form.created", "data" to Json.obj("form" to global))).isEmpty())
        assertEquals(Json.array(listOf(OpenCodeV2Projection.form(form()))),
            native.request("GET", "/question", null, RequestOptions(directory = "/repo")).data)
        for (type in listOf("form.replied", "form.cancelled")) {
            assertTrue(native.events(Json.obj("type" to type, "data" to Json.obj("id" to "frm_global", "sessionID" to "global"))).isEmpty())
        }
        // A fresh creation must not make either session-scoped mutation available.
        native.events(Json.obj("type" to "form.created", "data" to Json.obj("form" to global)))
        for (action in listOf("reject", "reply")) {
            val failure = assertThrows(IllegalStateException::class.java) {
                native.request("POST", "/question/frm_global/$action", null, RequestOptions(directory = "/repo"))
            }
            assertTrue(failure.message!!.contains("no longer pending"))
        }
        assertEquals(3, requests.size)
        assertEquals("question.asked", native.events(Json.obj("type" to "form.created", "data" to Json.obj("form" to form()))).single().str("type"))
    }

    @Test fun `unsupported malformed and duplicate native fields remain visible and non-answerable`() {
        for (field in listOf(Json.obj("key" to "secret", "type" to "password"), Json.obj("key" to "n", "type" to "number", "default" to "NaN"),
            Json.obj("key" to "secret", "type" to "string", "format" to "password"), Json.obj("key" to "choices", "type" to "multiselect", "options" to "broken"))) {
            val form = form().apply { add("fields", Json.array(listOf(field))) }
            assertEquals("unsupported", OpenCodeV2Forms.parse(form).arr("fields")!!.single().asJsonObject.str("type"))
            fails("unsupported fields") { OpenCodeV2Forms.answer(Json.obj("kind" to "native-form", "sessionID" to "child", "answer" to Json.obj()), form) }
        }
        val duplicate = form().apply { add("fields", Json.array(listOf(Json.obj("key" to "x", "type" to "boolean"), Json.obj("key" to "x", "type" to "boolean")))) }
        assertEquals("unsupported", OpenCodeV2Forms.parse(duplicate).arr("fields")!![1].asJsonObject.str("type"))
    }

    @Test fun `only typed replies acknowledge forms and failures retain pending identity`() {
        var reject = true; var posts = 0
        val native = adapter { method, path, body -> when {
            path.startsWith("/api/form") -> Json.obj("data" to listOf(form()))
            path.endsWith("/reply") -> {
                posts++; assertEquals(Json.obj("enabled" to false, "choice" to "b", "n" to 0, "empty" to emptyList<String>()), body.asObjectOrNull().obj("answer"))
                if (reject) error("422 rejected")
                Json.obj()
            }
            method == "DELETE" -> Json.obj()
            else -> error(path)
        } }
        native.request("GET", "/question", null, RequestOptions())
        val reply = Json.obj("kind" to "native-form", "sessionID" to "child", "answer" to Json.obj("enabled" to false, "choice" to "b", "n" to 0, "empty" to emptyList<String>()))
        for (bad in listOf(Json.obj("answers" to listOf(listOf("Same"))), reply.deepCopy().apply { addProperty("sessionID", "parent") }, reply.deepCopy().apply { addProperty("extra", true) }))
            fails("keyed, typed") { native.request("POST", "/question/frm/reply", bad, RequestOptions()) }
        assertEquals(0, posts)
        try { native.request("POST", "/question/frm/reply", reply, RequestOptions()); fail() } catch (_: IllegalStateException) { }
        reject = false
        assertEquals(true, native.request("POST", "/question/frm/reply", reply, RequestOptions()).data!!.asBoolean)
        assertEquals(2, posts)
    }

    @Test fun `lost shell notices appear from inbox with stable identity and no prompt admission`() {
        val payload = Json.obj("text" to "Background command cancelled", "metadata" to Json.obj("source" to "shell", "state" to "cancelled"))
        var delivered = false
        val native = adapter { method, path, _ ->
            assertEquals("GET", method)
            if (path.endsWith("/inbox")) Json.obj("data" to if (delivered) emptyList<Any>() else listOf(Json.obj("id" to "notice", "type" to "synthetic", "payload" to payload, "time" to Json.obj("created" to 10))))
            else Json.obj("data" to if (delivered) listOf(payload.deepCopy().apply { addProperty("id", "notice"); addProperty("type", "synthetic"); add("time", Json.obj("created" to 10)) }) else emptyList<Any>())
        }
        val pending = native.request("GET", "/session/child/message", null, RequestOptions()).data
        delivered = true
        assertEquals(pending, native.request("GET", "/session/child/message", null, RequestOptions()).data)
    }

    @Test fun `concurrent native form replies never race a reply against rejection`() {
        val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        val native = adapter { _, path, _ ->
            if (path == "/api/form") Json.obj("data" to listOf(form())) else {
                assertTrue(path.endsWith("/reply")); entered.countDown()
                assertTrue(release.await(5, java.util.concurrent.TimeUnit.SECONDS)); Json.obj()
            }
        }
        native.request("GET", "/question", null, RequestOptions())
        val first = java.util.concurrent.CompletableFuture.supplyAsync {
            native.request("POST", "/question/frm/reply", Json.obj("kind" to "native-form", "sessionID" to "child", "answer" to Json.obj()), RequestOptions())
        }
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            try { native.request("POST", "/question/frm/reject", null, RequestOptions()); fail() }
            catch (expected: IllegalStateException) { assertTrue(expected.message!!.contains("already in progress")) }
        } finally { release.countDown(); first.get(5, java.util.concurrent.TimeUnit.SECONDS) }
    }

    private fun pdf() = Json.obj("type" to "file", "mime" to "application/pdf", "filename" to "test.pdf",
        "url" to "data:application/pdf;base64,${Base64.getEncoder().encodeToString("%PDF-fixture".toByteArray())}")

    @Test fun `PDF admission checks authoritative capabilities before any mutation`() {
        for (capability in listOf(listOf("text"), null, listOf("text", "pdf"))) {
            val methods = mutableListOf<String>()
            val native = adapter { method, path, _ ->
                methods += method
                when {
                    path.startsWith("/api/model?") -> Json.obj("data" to listOf(Json.obj("providerID" to "p", "id" to "m", "capabilities" to Json.obj("input" to capability))))
                    path == "/api/session/child" -> Json.obj("data" to Json.obj())
                    else -> Json.obj()
                }
            }
            val input = Json.obj("model" to Json.obj("providerID" to "p", "modelID" to "m"), "parts" to listOf(pdf()))
            if (capability == listOf("text", "pdf")) {
                native.request("POST", "/session/child/prompt_async", input, RequestOptions(directory = "/repo"))
                assertTrue(methods.contains("POST"))
            } else {
                fails(if (capability == null) "unknown" else "does not support") { native.request("POST", "/session/child/prompt_async", input, RequestOptions(directory = "/repo")) }
                assertEquals(listOf("GET"), methods)
            }
        }
        fails("configured commands") { NativePdfInput.validate(listOf(pdf()), "command", Json.obj()) }
        fails("one-shot") { NativePdfInput.validate(listOf(pdf()), "message", Json.obj("system" to "test")) }
        for (url in listOf("data:application/pdf;base64,JVBERi0", "data:application/pdf;base64,bm90IGEgcGRm", "https://example.com/test.pdf")) assertNull(NativePdfInput.size(url))
        assertNotNull(NativePdfInput.size(pdf().str("url")))
    }
}
