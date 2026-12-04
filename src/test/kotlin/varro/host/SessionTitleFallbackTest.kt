package varro.host

import org.junit.Assert.*
import org.junit.Test
import varro.protocol.*
import varro.server.OpenCodeResponse

class SessionTitleFallbackTest {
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
}
