package varro.host

import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test
import varro.protocol.Json
import varro.protocol.str

class DraftAttachmentsTest {
    private val sent = mutableListOf<JsonObject>()
    private val drafts = DraftAttachments(sent::add)
    private val first = "varro.inputDraft:[\"sidebar\",\"/repo\",\"ses_one\"]:session"
    private val second = "varro.inputDraft:[\"sidebar\",\"/repo\",\"ses_two\"]:session"
    private fun select(key: String?) = drafts.select(Json.obj("key" to key, "restore" to true))

    @Test fun `shared drafts keep the original untagged messages`() {
        drafts.markReady(perSession = false)
        drafts.postToSelected("files/dropped", Json.array(listOf(Json.obj("path" to "/repo/a"))))
        assertEquals(listOf(Json.message("files/dropped", Json.array(listOf(Json.obj("path" to "/repo/a"))))), sent)
    }

    @Test fun `replies name the draft that requested them after another is selected`() {
        select(first)
        drafts.markReady(perSession = true)
        val requested = drafts.key
        select(second)
        drafts.post("images/stored", Json.obj("id" to "image"), requested)
        drafts.postToSelected("files/dropped", Json.array(emptyList<String>()))
        assertEquals(listOf(first, second), sent.map { it.str("draftKey") })
        assertFalse(sent.first().getAsJsonObject("payload").has("draftKey"))
        select(null)
        drafts.postToSelected("files/dropped", Json.array(emptyList<String>()))
        assertFalse(sent.last().has("draftKey"))
    }

    @Test fun `attachments for a loading view wait for its restored draft`() {
        drafts.postToSelected("files/dropped", Json.array(listOf("early")))
        assertTrue(sent.isEmpty())
        select(first)
        drafts.markReady(perSession = true)
        assertEquals(listOf(first), sent.map { it.str("draftKey") })
        drafts.reset()
        drafts.postToSelected("files/dropped", Json.array(listOf("reloading")))
        assertEquals(1, sent.size)
        // Turning the setting off returns the view to the shared draft.
        drafts.markReady(perSession = false)
        assertFalse(sent.last().has("draftKey"))
        assertEquals(2, sent.size)
    }

    @Test fun `malformed draft keys leave the selection unchanged`() {
        select(first)
        for (key in listOf("other:session", "varro.inputDraft:x", "varro.inputDraft:" + "x".repeat(9_000) + ":session")) select(key)
        drafts.select(Json.obj("key" to 1))
        drafts.select(Json.obj("restore" to true))
        drafts.select(null)
        assertEquals(first, drafts.key)
    }
}
