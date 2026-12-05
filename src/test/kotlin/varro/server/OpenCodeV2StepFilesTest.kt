package varro.server

import org.junit.Assert.*
import org.junit.Test
import varro.host.MessageContent
import varro.protocol.*

class OpenCodeV2StepFilesTest {
    @Test fun `history and streaming project the same shell files before the step settles`() {
        val placement = SessionPlacement("/repo/pkg", "project", "pkg")
        val session = "ses_test"
        val message = "msg_1"
        val tracker = OpenCodeV2StepFiles()
        tracker.remember(session, placement)
        val files = listOf("pkg/src/a.ts", "pkg/src/a.tsx", "pkg/edited", "node_modules/x")
        val command = Json.obj("command" to "cd src && touch ./a.ts")
        val edit = Json.obj("path" to "edited")
        val model = Json.obj("providerID" to "claude-agent")
        fun event(type: String, vararg data: Pair<String, Any?>) = tracker.observe("session.$type",
            Json.obj("sessionID" to session, "assistantMessageID" to message, *data), 10L)
        event("step.started", "model" to model, "snapshot" to "start")
        for ((id, name, input) in listOf(Triple("call_1", "shell", command), Triple("call_2", "edit", edit))) {
            event("tool.input.started", "id" to id, "name" to name)
            event("tool.called", "id" to id, "input" to input)
            event("tool.success", "id" to id)
        }
        val live = event("step.ended", "files" to files, "snapshot" to "end")!!
        assertNull(event("step.ended", "files" to files))
        fun tool(name: String, input: Any) = Json.obj("type" to "tool", "name" to name,
            "state" to Json.obj("status" to "completed", "input" to input))
        val native = Json.obj("id" to message, "type" to "assistant", "model" to model, "time" to Json.obj("completed" to 10),
            "snapshot" to Json.obj("files" to files, "start" to "start", "end" to "end"),
            "content" to listOf(tool("shell", command), tool("edit", edit)))
        val projected = Json.obj("parts" to listOf(Json.obj("type" to "tool"), Json.obj("type" to "text")))
        tracker.add(projected, native, session, placement)
        assertEquals(live, projected.arr("parts")!![1])
        val summary = MessageContent.project(live, placement.directory)
        val info = summary.obj("state").obj("metadata").obj("stepFiles")!!
        assertEquals(Json.array(listOf(Json.obj("path" to "/repo/pkg/src/a.ts"))), info.arr("matched"))
        assertEquals(Json.array(listOf(Json.obj("path" to "/repo/pkg/src/a.tsx"))), info.arr("others"))
        assertEquals(1, info.int("otherCount"))
        assertFalse(info.has("snapshot"))
        assertTrue(summary.str("deferred")!!.contains("msg_1%3Astep-files"))
        native.obj("model")!!.addProperty("providerID", "anthropic")
        assertFalse(OpenCodeV2StepFiles.eligible(native))
        tracker.observe("session.moved", Json.obj("sessionID" to session), null)
        assertNull(tracker.session(session))
        assertEquals(placement, tracker.message(message))
    }

    @Test fun `durable resume data stays out of both events and running tool history`() {
        val data = Json.obj("sessionID" to "ses_one", "id" to "call_1", "data" to "private-resume-handle")
        val event = OpenCodeV2Events.project(Json.obj("type" to "session.tool.durable", "id" to "evt",
            "data" to data, "durable" to Json.obj("seq" to 9)), Json.obj()).single()
        assertEquals(true, event.bool("sequenceOnly"))
        assertEquals(9, event.int("seq"))
        assertFalse(event.toString().contains("private-resume-handle"))
        val message = Json.obj("type" to "assistant", "id" to "msg_1", "content" to listOf(Json.obj("type" to "tool",
            "name" to "task", "id" to "call_1", "state" to Json.obj("status" to "running", "input" to Json.obj(), "data" to "private-resume-handle"))))
        val part = OpenCodeV2Projection.message(message, "ses_one", "/repo").arr("parts")!!.single().asJsonObject
        assertEquals("running", part.obj("state").str("status"))
        assertFalse(part.toString().contains("private-resume-handle"))
    }

    @Test fun `command paths at a Windows drive root match without confusing a filename prefix`() {
        val message = Json.obj("id" to "msg_win", "type" to "assistant", "model" to Json.obj("providerID" to "claude-agent"),
            "time" to Json.obj("completed" to 5), "snapshot" to Json.obj("files" to listOf("src/note.txt", "src/note.tx")),
            "content" to listOf(Json.obj("type" to "tool", "name" to "shell", "state" to Json.obj("status" to "completed",
                "input" to Json.obj("command" to "notepad .\\SRC\\Note.txt")))))
        val projected = Json.obj("parts" to emptyList<Any>())
        OpenCodeV2StepFiles().add(projected, message, "ses_win", SessionPlacement("C:/", "project", null))
        val files = projected.arr("parts")!!.single().asJsonObject.obj("state").obj("metadata").obj("stepFiles")!!
        assertEquals("C:/src/note.txt", files.arr("matched")!!.single().asJsonObject.str("path"))
        assertEquals("C:/src/note.tx", files.arr("others")!!.single().asJsonObject.str("path"))
    }
}
