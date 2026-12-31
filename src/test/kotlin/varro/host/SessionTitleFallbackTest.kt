package varro.host

import org.junit.Assert.*
import org.junit.Test
import varro.protocol.*
import varro.server.OpenCodeResponse

class SessionTitleFallbackTest {
    @Test fun `generic screenshot title uses the original V2 session only once and respects manual renames`() {
        for (manual in listOf(false, true)) {
            var generated = 0
            var patches = 0
            lateinit var service: SessionTitleFallback
            service = SessionTitleFallback({ method, path, body, options ->
                assertEquals("/repo", options.directory)
                OpenCodeResponse(when {
                    method == "PATCH" -> { patches++; Json.obj("id" to "s", "title" to body.asObjectOrNull().str("title")) }
                    path == "/session/s" -> Json.obj("id" to "s", "title" to "Check this!")
                    path.endsWith("/message?limit=20") -> {
                        assertEquals(40 * 1024 * 1024L, options.maxResponseBytes)
                        Json.parse("""[{"info":{"role":"user"},"parts":[{"type":"text","text":"[Image 1] compare"},
                            {"type":"file","mime":"image/png","filename":"Image 1","url":"data:image/png;base64,YWJj"}]}]""")
                    }
                    path == "/api/session/s/generate" -> {
                        generated++
                        assertTrue(body.asObjectOrNull().str("prompt")!!.contains("Caption: \"compare\""))
                        assertFalse(body.toString().contains("base64"))
                        if (manual) service.onExplicitRename("s")
                        Json.obj("data" to Json.obj("text" to "```json\n{\"title\":\"Compare failed build logs\"}\n```"))
                    }
                    else -> throw AssertionError(path)
                })
            }, { 2 }, { true }, { fail("Unexpected helper") })
            assertNull(service.rename("s", null, "/repo") { false })
            service.trackUntitledCreation("s")
            val result = service.rename("s", null, "/repo") { false }
            assertEquals(if (manual) null else "Compare failed build logs", result.str("title"))
            assertNull(service.rename("s", null, "/repo") { false })
            assertEquals(1, generated)
            assertEquals(if (manual) 0 else 1, patches)
        }
    }

    @Test fun `V1 image title keeps the original model and only forwards valid opening images`() {
        var deleted = false
        val service = SessionTitleFallback({ method, path, body, _ ->
            OpenCodeResponse(when {
                method == "PATCH" -> Json.obj("id" to "s", "title" to body.asObjectOrNull().str("title"))
                path == "/session/s" -> Json.obj("id" to "s", "title" to "Screenshots")
                path.endsWith("/message?limit=20") -> Json.parse("""[{"info":{"role":"user","model":{"providerID":"p","modelID":"vision"}},
                    "parts":[{"type":"file","mime":"image/png","url":"data:image/png;base64,YWJj"},
                    {"type":"file","mime":"image/png","url":"https://invalid.example/test"},
                    {"type":"file","mime":"image/png","url":"data:image/png;base64,abcd","ignored":true}]}]""")
                path == "/session" -> Json.obj("id" to "helper")
                path == "/session/helper/message" -> {
                    assertEquals("vision", body.asObjectOrNull().obj("model").str("modelID"))
                    val parts = body.asObjectOrNull().arr("parts")!!
                    assertEquals(2, parts.size())
                    assertEquals("data:image/png;base64,YWJj", parts[1].asJsonObject.str("url"))
                    Json.obj("info" to Json.obj("structured" to Json.obj("title" to "Compare failed build logs")))
                }
                method == "DELETE" -> { deleted = true; Json.obj() }
                else -> throw AssertionError(path)
            })
        }, { 1 }, { true }, {})
        service.trackUntitledCreation("s")
        assertEquals("Compare failed build logs", service.rename("s", null, "/repo") { false }.str("title"))
        assertTrue(deleted)
    }

    @Test fun `two unsuccessful generations exhaust a session but empty history does not`() {
        var count = 0
        var text = ""
        val service = SessionTitleFallback({ method, path, _, _ ->
            OpenCodeResponse(when (path) {
                "/session/ses_title" -> Json.obj("id" to "ses_title", "title" to "New session")
                "/session/ses_title/message?limit=20" -> Json.array(listOf(Json.obj("info" to Json.obj("role" to "user"),
                    "parts" to listOf(Json.obj("type" to "text", "text" to text)))))
                "/config" -> Json.obj("small_model" to "local/title")
                "/openapi.json" -> Json.obj("paths" to Json.obj("/api/experimental/generate/text" to Json.obj("post" to Json.obj())))
                "/api/experimental/generate/text" -> { count++; Json.obj("data" to Json.obj("text" to "invalid title output")) }
                else -> error("Unexpected $method $path")
            })
        }, { 2 }, { true }, { error("Unexpected helper") })
        repeat(3) { assertNull(service.rename("ses_title", null, "/repo") { false }) }
        assertEquals(0, count)
        text = "Rename the configuration option"
        repeat(4) { assertNull(service.rename("ses_title", null, "/repo") { false }) }
        assertEquals(2, count)
    }

    @Test fun `a Claude chat is named with its subscription's Haiku`() {
        var model: com.google.gson.JsonObject? = null
        val service = SessionTitleFallback({ method, path, body, _ ->
            OpenCodeResponse(when {
                method == "PATCH" -> Json.obj("id" to "s", "title" to body.asObjectOrNull().str("title"))
                path == "/session/s" -> Json.obj("id" to "s", "title" to "New session")
                path.endsWith("/message?limit=20") -> Json.parse("""[{"info":{"role":"user","model":{"providerID":"claude-agent","modelID":"opus"}},
                    "parts":[{"type":"text","text":"Fix the parser"}]}]""")
                path == "/config" -> Json.obj()
                path == "/config/providers" -> Json.parse("""{"providers":[{"id":"openai","models":{"gpt-6-luna":{"name":"GPT-6 Luna"}}},
                    {"id":"claude-agent","models":{"opus":{},"haiku":{"name":"Claude Haiku 5.5"}}}]}""")
                path == "/openapi.json" -> Json.obj("paths" to Json.obj("/api/experimental/generate/text" to Json.obj("post" to Json.obj())))
                path == "/api/experimental/generate/text" -> {
                    model = body.asObjectOrNull().obj("model")
                    Json.obj("data" to Json.obj("text" to "{\"title\":\"Fix the Parser\"}"))
                }
                else -> throw AssertionError(path)
            })
        }, { 2 }, { true }, { fail("Unexpected helper") })
        assertEquals("Fix the Parser", service.rename("s", null, "/repo") { false }.str("title"))
        assertEquals(Json.obj("providerID" to "claude-agent", "id" to "haiku"), model)
    }
}
