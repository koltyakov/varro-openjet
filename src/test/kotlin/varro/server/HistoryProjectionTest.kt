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

    @Test fun `a page that is not JSON is not a size failure`() {
        for (body in listOf("<!doctype html><html></html>", "", "[{\"info\":")) serve(body) { transport ->
            assertThrows(OpenCodeRequestException::class.java) { transport.history(1024, 1024) }
        }
    }
}
