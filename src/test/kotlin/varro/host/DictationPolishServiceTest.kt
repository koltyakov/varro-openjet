package varro.host

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test
import varro.protocol.*
import varro.server.OpenCodeResponse
import varro.server.RequestOptions
import java.util.concurrent.CancellationException

class DictationPolishServiceTest {
    private val input = Json.obj("text" to "um fix the the parser", "before" to "Hi. ", "after" to "")
    private val calls = mutableListOf<Triple<String, JsonElement?, RequestOptions>>()
    private val hidden = mutableListOf<String>()
    private val chatModels = mutableListOf<JsonObject?>()
    private var trace = false
    private var cancelled = false

    private fun service(version: Int, timeoutMs: Long = 90_000, answer: (String, RequestOptions) -> JsonElement) = DictationPolishService(
        request = { method, path, body, options ->
            calls += Triple("$method $path", body, options)
            OpenCodeResponse(answer("$method $path", options))
        },
        apiVersion = { version }, awaitServer = {}, hide = { hidden += it }, trace = { trace },
        resolveModel = { chat, _ -> chatModels += chat; Json.obj("providerID" to "test", "modelID" to "small", "variant" to "low") },
        cleanup = { it.run() }, timeoutMs = timeoutMs,
    )

    private fun v2(text: String) = service(2) { route, _ ->
        when (route) {
            "GET /openapi.json" -> Json.obj("paths" to Json.obj("/api/experimental/generate/text" to Json.obj("post" to Json.obj())))
            "POST /api/experimental/generate/text" -> Json.obj("data" to Json.obj("text" to text))
            else -> throw AssertionError(route)
        }
    }

    private fun routes() = calls.map { it.first }
    private fun message(text: String): JsonObject = Json.obj("info" to Json.obj(), "parts" to listOf(Json.obj("type" to "text", "text" to text)))

    @Test fun `V2 cleans up dictation without creating a session`() {
        trace = true
        assertEquals("Fix the parser.", v2("```json\n{\"text\":\" Fix the parser. \"}\n```").polish(input, "/repo") { false }.str("text"))
        assertEquals(listOf("GET /openapi.json", "POST /api/experimental/generate/text"), routes())
        val (_, body, options) = calls.last()
        assertEquals("/repo", options.directory)
        assertEquals(Json.obj("providerID" to "test", "id" to "small", "variant" to "low"), body.asObjectOrNull().obj("model"))
        val prompt = body.asObjectOrNull().str("prompt")!!
        assertTrue(prompt.startsWith("VARRO_TRACE_V1 {\"purpose\":\"dictation-polish\""))
        assertTrue(prompt.endsWith("\n\n" + Json.stringify(input)))
        assertTrue(hidden.isEmpty())
    }

    @Test fun `output that is not a cleaned-up version is rejected`() {
        for (output in listOf("Fix the parser.", "{\"text\":\" \"}", "{\"text\":7}", "{\"text\":\"Fix\\u0007\"}",
            Json.stringify(Json.obj("text" to "Here is the parser. ".repeat(40))))) {
            val failure = assertThrows(IllegalStateException::class.java) { v2(output).polish(input, "/repo") { false } }
            assertEquals(output, "The model returned no usable text.", failure.message)
        }
        assertEquals("One.\n\nTwo.", DictationPolishService.normalize(Json.toElement("One.\r\n\r\nTwo.\r"), "one two"))
    }

    @Test fun `invalid requests never reach a model`() {
        fun change(name: String, value: Any?) = input.deepCopy().apply { add(name, Json.toElement(value)) }
        for (body in listOf(null, Json.obj("text" to "words"), change("text", " "), change("text", 7), change("before", null),
            change("text", "x".repeat(20_001)), change("before", "x".repeat(2_001)), change("after", "x".repeat(2_001)))) {
            assertEquals("Invalid dictation polish request",
                assertThrows(IllegalArgumentException::class.java) { v2("{}").polish(body, "/repo") { false } }.message)
        }
        assertTrue(calls.isEmpty())
        DictationPolishService.parse(change("text", "x".repeat(20_000)))
    }

    @Test fun `the request's own chat selects the model and stays out of the prompt`() {
        val chat = Json.obj("providerID" to "claude-agent", "modelID" to "opus")
        val body = input.deepCopy().apply { add("chatModel", chat) }
        v2("{\"text\":\"Fix the parser.\"}").polish(body, "/repo") { false }
        assertEquals(listOf(chat), chatModels)
        assertTrue(calls.last().second.asObjectOrNull().str("prompt")!!.endsWith("\n\n" + Json.stringify(input)))
        calls.clear()
        body.addProperty("chatModel", "opus")
        assertEquals("Invalid chat model", assertThrows(IllegalArgumentException::class.java) { v2("{}").polish(body, "/repo") { false } }.message)
        assertTrue(calls.isEmpty())
    }

    @Test fun `V1 uses a hidden session without tools and deletes it`() {
        val service = service(1) { route, _ ->
            when (route) {
                "POST /session" -> Json.obj("id" to "helper")
                "POST /session/helper/message" -> message("{\"text\":\"Fix the parser.\"}")
                "DELETE /session/helper" -> Json.toElement(true)
                else -> throw AssertionError(route)
            }
        }
        assertEquals("Fix the parser.", service.polish(input, "/repo") { false }.str("text"))
        assertEquals(listOf("POST /session", "POST /session/helper/message", "DELETE /session/helper"), routes())
        assertTrue(calls.all { it.third.directory == "/repo" })
        assertTrue(InternalHelperSessions.isHidden(calls[0].second.asObjectOrNull()!!))
        assertTrue(InternalHelperSessions.isHidden(calls[0].second!!.deepCopy().asJsonObject.apply { remove("metadata") }))
        assertEquals(listOf("helper"), hidden)
        val body = calls[1].second.asObjectOrNull()
        assertEquals(Json.obj("providerID" to "test", "modelID" to "small"), body.obj("model"))
        assertEquals("low", body.str("variant"))
    }

    @Test fun `V1 provider errors are reported and the session is still deleted`() {
        val service = service(1) { route, _ ->
            when (route) {
                "POST /session" -> Json.obj("id" to "helper")
                "POST /session/helper/message" -> Json.obj("info" to Json.obj("error" to Json.obj("data" to Json.obj("message" to "No credit"))))
                else -> Json.toElement(true)
            }
        }
        assertEquals("No credit", assertThrows(IllegalStateException::class.java) { service.polish(input, "/repo") { false } }.message)
        assertEquals("DELETE /session/helper", routes().last())
    }

    @Test fun `cancelling stops and deletes the hidden session`() {
        for (at in listOf("POST /session", "POST /session/helper/message")) {
            calls.clear()
            cancelled = false
            val service = service(1) { route, options ->
                if (route == at) cancelled = true
                when (route) {
                    "POST /session" -> { assertFalse("creation must finish", options.isCancelled()); Json.obj("id" to "helper") }
                    "POST /session/helper/message" -> { options.checkCancelled(); message("{}") }
                    else -> { assertFalse(options.isCancelled()); Json.toElement(true) }
                }
            }
            assertThrows(CancellationException::class.java) { service.polish(input, "/repo") { cancelled } }
            assertEquals(listOf("POST /session/helper/abort", "DELETE /session/helper"), routes().takeLast(2))
        }
    }

    @Test fun `a slow model is reported as a timeout`() {
        val service = service(1, timeoutMs = 20) { route, options ->
            when (route) {
                "POST /session" -> Json.obj("id" to "helper")
                "POST /session/helper/message" -> { Thread.sleep(40); options.checkCancelled(); message("{}") }
                else -> Json.toElement(true)
            }
        }
        assertEquals("The model took too long to answer.",
            assertThrows(IllegalStateException::class.java) { service.polish(input, "/repo") { false } }.message)
        assertEquals(listOf("POST /session/helper/abort", "DELETE /session/helper"), routes().takeLast(2))
    }
}
