package varro.server

import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*

class OpenCodeV2ToolTitleTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun message(status: String, metadata: JsonObject = Json.obj()) = Json.obj("id" to "msg_one", "type" to "assistant",
        "time" to Json.obj("created" to 10), "content" to listOf(Json.obj("type" to "tool", "id" to "call_shell", "name" to "shell",
            "time" to Json.obj("created" to 11, "ran" to 12),
            "state" to Json.obj("status" to status, "input" to Json.obj("command" to "npm test"), "metadata" to metadata, "content" to emptyList<Any>()))))
    private fun title(message: JsonObject?) = message.arr("parts")!![0].asJsonObject.obj("state").str("title")
    private fun event(type: String, metadata: JsonObject = Json.obj()) = Json.obj("id" to "evt_one", "created" to 12, "type" to "session.tool.$type",
        "data" to Json.obj("sessionID" to "ses_one", "assistantMessageID" to "msg_one", "id" to "call_shell", "metadata" to metadata))

    @Test fun `history and events show only titles that say more than the command`() {
        for ((title, expected) in listOf(null to null, 42 to null, "  " to null, "shell" to null, "Code Mode script" to null,
            "Find TODO comments" to null, " Run the\n  unit tests " to "Run the unit tests", "x".repeat(600) to "x".repeat(512))) {
            val metadata = Json.obj("title" to title)
            for (status in listOf("running", "completed"))
                assertEquals("$title", expected, title(OpenCodeV2Projection.message(message(status, metadata), "ses_one")))
            assertEquals("$title", expected, OpenCodeV2Events.project(event("progress", metadata), Json.obj()).single().obj("properties").str("title"))
        }
    }

    @Test fun `a running title survives message reads until the tool settles`() {
        // OpenCode does not save progress with the message.
        val adapter = OpenCodeV2Adapter({ _, path, _, _ ->
            OpenCodeResponse(when {
                path.endsWith("/inbox") -> Json.obj("data" to emptyList<Any>())
                path.contains("/message/msg_one") -> Json.obj("data" to message("running"))
                else -> Json.obj("data" to listOf(message("running")), "cursor" to Json.obj())
            })
        }, OpenCodeV2SessionState(temporary.root.toPath()))
        fun titles() = listOf(
            title(adapter.request("GET", "/session/ses_one/message", null, RequestOptions()).data!!.asJsonArray[0].asJsonObject),
            title(adapter.request("GET", "/session/ses_one/message/msg_one", null, RequestOptions()).data.asObjectOrNull()))
        assertEquals(listOf(null, null), titles())
        for (end in listOf("success", "failed", "called")) {
            adapter.events(event("progress", Json.obj("title" to "Run unit tests")))
            adapter.events(event("progress", Json.obj("output" to "ok")))
            assertEquals(listOf("Run unit tests", "Run unit tests"), titles())
            adapter.events(event(end))
            assertEquals(end, listOf(null, null), titles())
        }
        adapter.events(event("progress", Json.obj("title" to "Run unit tests")))
        adapter.reset()
        assertEquals(listOf(null, null), titles())
    }
}
