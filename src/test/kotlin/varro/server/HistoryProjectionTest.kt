package varro.server

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.*
import org.junit.Test
import varro.protocol.*
import java.net.InetSocketAddress

class HistoryProjectionTest {
    private fun <T> serve(body: String, use: (OpenCodeTransport) -> T): T {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val bytes = body.toByteArray()
            // A client that stops at its limit closes the connection early.
            runCatching { exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) } }
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}"
        val transport = OpenCodeTransport({ url }, { "/fixture" }, { ServerStatus.Running(url) }, { false }, {}, {})
        try { return use(transport) } finally { transport.dispose(); server.stop(0) }
    }

    private fun OpenCodeTransport.history(wire: Long, kept: Long) =
        request("GET", "/session/root/message", options = RequestOptions(maxResponseBytes = wire, maxProjectedHistoryBytes = kept)).data

    @Test fun `attachments and file bodies are dropped before the kept limit applies`() {
        val body = "é".repeat(100_000)
        val files = { extra: Pair<String, Any?> -> listOf(Json.obj("file" to "a.kt", "additions" to 1, extra)) }
        fun history(patch: Pair<String, Any?>?, attachment: Pair<String, Any?>?) = Json.array(listOf(Json.obj(
            "info" to Json.obj("cost" to 0.5, "summary" to Json.obj("diffs" to files(patch ?: ("status" to null)))),
            "parts" to listOf(Json.obj("type" to "tool", "state" to Json.obj("input" to Json.obj("patch" to "*** Update File: a.kt"),
                "metadata" to Json.obj("files" to files(patch ?: ("status" to null))))).apply {
                    attachment?.let { obj("state")!!.add(it.first, Json.toElement(it.second)) }
                }))))
        serve(history("patch" to body, "attachments" to listOf(Json.obj("url" to body))).toString()) { transport ->
            val kept = transport.history(1024 * 1024, 1024).toString()
            assertTrue(kept.length < 400)
            assertTrue(kept.contains("Update File: a.kt"))
            assertEquals(2, Regex("\"additions\":1").findAll(kept).count())
            assertThrows(OpenCodeResponseTooLargeException::class.java) { transport.history(1024, 1024) }
            assertThrows(OpenCodeResponseTooLargeException::class.java) { transport.history(1024 * 1024, 64) }
        }
        serve(Json.array(listOf(Json.obj("text" to body))).toString()) { transport ->
            assertThrows(OpenCodeResponseTooLargeException::class.java) { transport.history(1024 * 1024, 150_000) }
        }
    }

    @Test fun `a usage read keeps what reports count and drops every message body`() {
        val body = "é".repeat(100_000)
        fun tool(name: String, start: Int, end: Int) = Json.obj("type" to "tool", "tool" to name, "callID" to "call", "state" to Json.obj(
            "status" to "completed", "input" to Json.obj("type" to body, "time" to Json.obj("start" to 99)), "output" to body, "time" to Json.obj("start" to start, "end" to end)))
        val info = Json.obj("id" to "m", "role" to "assistant", "providerID" to "p", "modelID" to "model", "time" to Json.obj("created" to 1, "completed" to 9),
            "tokens" to Json.obj("input" to 1, "output" to 2, "cache" to Json.obj("read" to 3, "write" to 4)))
        val sent = Json.array(listOf(
            Json.obj("info" to info, "parts" to listOf(Json.obj("type" to "text", "text" to body), tool("question", 2, 8), tool("bash", 3, 4))),
            Json.obj("info" to info.deepCopy().apply { add("summary", Json.obj("diffs" to listOf(Json.obj("patch" to body)))); addProperty("system", body) },
                "parts" to listOf(tool("bash", 3, 4))),
            // A native V2 page has the same facts under other names.
            Json.obj("id" to "m2", "type" to "assistant", "snapshot" to Json.obj("files" to listOf(body)), "tokens" to info.get("tokens"), "content" to listOf(
                Json.obj("type" to "reasoning", "text" to body), Json.obj("type" to "tool", "name" to "question", "time" to Json.obj("created" to 1, "ran" to 2, "completed" to 8),
                    "state" to Json.obj("status" to "completed", "content" to listOf(Json.obj("type" to "text", "text" to body))))))))
        fun timing(name: String, start: Int, end: Int) = Json.obj("type" to "tool", "tool" to name, "state" to Json.obj("status" to "completed", "time" to Json.obj("start" to start, "end" to end)))
        val kept = Json.array(listOf(
            Json.obj("info" to info, "parts" to listOf(timing("question", 2, 8), timing("bash", 3, 4))),
            Json.obj("info" to info.deepCopy().apply { add("summary", Json.obj()); addProperty("system", "é".repeat(1024)) }, "parts" to emptyList<Any>()),
            Json.obj("id" to "m2", "type" to "assistant", "snapshot" to Json.obj(), "tokens" to info.get("tokens"), "content" to listOf(
                Json.obj("type" to "tool", "name" to "question", "time" to Json.obj("created" to 1, "ran" to 2, "completed" to 8), "state" to Json.obj("status" to "completed"))))))
        val wire = sent.toString().toByteArray().size.toLong(); val size = kept.toString().toByteArray().size.toLong()
        serve(sent.toString()) { transport ->
            fun usage(wire: Long, kept: Long) = transport.request("GET", "/session/root/message",
                options = RequestOptions(maxResponseBytes = wire, maxProjectedHistoryBytes = kept, historyUsageOnly = true)).data
            assertEquals(kept.toString(), usage(wire, size).toString())
            assertThrows(OpenCodeResponseTooLargeException::class.java) { usage(wire - 1, size) }
            assertThrows(OpenCodeResponseTooLargeException::class.java) { usage(wire, size - 1) }
            assertThrows("Chat histories must keep their text", OpenCodeResponseTooLargeException::class.java) { transport.history(wire, size) }
        }
        val cursor = "c".repeat(5000)
        serve(Json.obj("data" to emptyList<Any>(), "cursor" to Json.obj("next" to cursor)).toString()) { transport ->
            assertEquals(cursor, transport.request("GET", "/session/root/message", options = RequestOptions(maxProjectedHistoryBytes = 6000, historyUsageOnly = true))
                .data.asObjectOrNull().obj("cursor").str("next"))
        }
    }

    @Test fun `a page that is not JSON is not a size failure`() {
        for (body in listOf("<!doctype html><html></html>", "", "[{\"info\":")) serve(body) { transport ->
            assertThrows(OpenCodeRequestException::class.java) { transport.history(1024, 1024) }
        }
    }
}
