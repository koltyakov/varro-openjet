package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.Base64

class DraftImageStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val directory: Path by lazy { temporary.root.toPath().resolve("draft-images") }
    private val first = "varro.inputDraft:[\"sidebar\",\"/repo\",\"ses_one\"]:session"
    private val second = "varro.inputDraft:[\"sidebar\",\"/repo\",\"ses_two\"]:session"

    private fun image(id: String, bytes: Int = 4) = Json.obj("id" to id, "mime" to "image/png", "filename" to "$id.png", "size" to bytes,
        "url" to "data:image/png;base64,${Base64.getEncoder().encodeToString(ByteArray(bytes))}", "attachmentSequence" to 2)
    private fun payload(vararg images: JsonObject) = Json.obj("images" to images.toList())
    private fun JsonArray.ids() = map { it.asObjectOrNull().str("id") }
    private fun files() = if (!Files.exists(directory)) emptyList() else Files.walk(directory).use { paths -> paths.filter { Files.isRegularFile(it) }.toList() }

    /** One loaded chat document. A reload keeps the host's objects, and a restart replaces them. */
    private inner class View(private val viewId: String, private val store: DraftImageStore = DraftImageStore(directory)) {
        val sent = mutableListOf<JsonObject>()
        val drafts = DraftAttachments(sent::add) { store.list(viewId, it) }
        fun update(payload: JsonObject) = store.update(viewId, payload, drafts.key)
        fun restored() = sent.filter { it.str("type") == "composer/images-sync" }
            .map { it.str("draftKey") to it.obj("payload")!!.arr("images")!!.ids() }.also { sent.clear() }
        fun load(perSession: Boolean, key: String? = null) {
            drafts.reset()
            if (perSession) drafts.select(Json.obj("key" to key, "restore" to true))
            drafts.markReady(perSession)
        }
    }

    @Test fun `shared draft images return after a reload and a restart until they are sent`() {
        val view = View("sidebar").apply { load(perSession = false) }
        assertTrue(view.restored().isEmpty())
        val pasted = image("a").apply { add("contextFile", Json.obj("path" to "/tmp/a.png", "relativePath" to "a.png", "type" to "file")) }
        assertTrue(view.update(payload(pasted, image("b"))))

        view.load(perSession = false)
        assertEquals(listOf(null to listOf("a", "b")), view.restored())
        val restarted = View("sidebar").apply { load(perSession = false) }
        // The attachment copy may be gone by now, so the page stores a new one if it needs it.
        assertEquals(Json.array(listOf(image("a"), image("b"))), restarted.sent.single().obj("payload")!!.arr("images"))
        assertTrue(View("editor-ses_one").apply { load(perSession = false) }.restored().isEmpty())

        assertTrue(restarted.update(payload()))
        assertTrue(files().isEmpty())
        assertTrue(View("sidebar").apply { load(perSession = false) }.restored().isEmpty())
    }

    @Test fun `each chat restores its own images when it is opened`() {
        View("sidebar").apply {
            load(perSession = true, key = first)
            update(payload(image("one")))
            // A send that failed can return an image to a chat that is no longer open.
            update(payload(image("two")).apply { addProperty("key", second) })
            update(payload(image("shared")).apply { add("key", null) })
            load(perSession = true, key = first)
            assertEquals(listOf(first to listOf("one")), restored())
        }
        val restarted = View("sidebar").apply { load(perSession = true, key = second) }
        assertEquals(listOf(second to listOf("two")), restarted.restored())
        restarted.drafts.select(Json.obj("key" to first, "restore" to true))
        // The page still has this draft's images, so it does not ask for them.
        restarted.drafts.select(Json.obj("key" to second, "restore" to false))
        assertEquals(listOf(first to listOf("one")), restarted.restored())
        restarted.load(perSession = false)
        assertEquals(listOf(null to listOf("shared")), restarted.restored())
    }

    @Test fun `a new chat's images move to the session it creates`() {
        val newChat = "varro.inputDraft:[\"sidebar\",\"/repo\",null]:session"
        View("sidebar").apply {
            load(perSession = true, key = newChat)
            update(payload(image("a")))
            // The page's order when a session is created from an unsent draft.
            update(payload(image("a")).apply { addProperty("key", first) })
            update(payload().apply { addProperty("key", newChat) })
            drafts.select(Json.obj("key" to first, "restore" to false, "adoptFrom" to newChat))
        }
        assertEquals(listOf(first to listOf("a")), View("sidebar").apply { load(perSession = true, key = first) }.restored())
        assertTrue(View("sidebar").apply { load(perSession = true, key = newChat) }.restored().isEmpty())
    }

    @Test fun `large images wait for a loading page instead of making it reload again`() {
        DraftImageStore(directory).update("sidebar", payload(image("large", 4 * 1024 * 1024)).apply { addProperty("key", first) }, null)
        var reloads = 0
        val delivered = mutableListOf<String>()
        val outbox = WebviewOutbox(schedule = { it() }, send = delivered::add, resynchronize = { reloads++ })
        val store = DraftImageStore(directory)
        val drafts = DraftAttachments({ outbox.post(WebviewMessage.encode(it)) }) { store.list("sidebar", it) }
        drafts.select(Json.obj("key" to first, "restore" to true))
        outbox.markReady()
        drafts.markReady(perSession = true)
        assertEquals(0, reloads)
        assertEquals("composer/images-sync", Json.parse(delivered.single()).asJsonArray.single().asObjectOrNull().str("type"))
    }

    @Test fun `malformed updates keep the saved images`() {
        val store = DraftImageStore(directory)
        store.update("sidebar", payload(image("a")), null)
        fun changed(change: JsonObject.() -> Unit) = payload(image("b").apply(change))
        for (bad in listOf(null, Json.obj(), Json.obj("images" to "none"), payload(*Array(6) { image("$it") }),
            payload(image("b", 5 * 1024 * 1024 + 1)), changed { remove("id") }, changed { addProperty("size", 5) }, changed { addProperty("size", 4.5) },
            changed { addProperty("url", "https://example.test/a.png") }, changed { addProperty("url", "data:image/png;base64,A*==") },
            changed { addProperty("mime", "image/jpeg") }, changed { addProperty("contentKey", 1) }, changed { addProperty("attachmentSequence", -1) },
            payload().apply { addProperty("key", "other") }, payload().apply { addProperty("key", 1) })) {
            assertFalse("$bad".take(200), store.update("sidebar", bad, null))
        }
        assertEquals(listOf("a"), DraftImageStore(directory).list("sidebar", null).ids())
    }

    @Test fun `an unreadable file neither blocks the view nor the next paste`() {
        val store = DraftImageStore(directory)
        store.update("sidebar", payload(image("a")), null)
        for (damaged in listOf("{", "[]", "{\"images\":[{}]}")) {
            Files.writeString(files().single(), damaged)
            assertTrue(store.list("sidebar", null).isEmpty)
        }
        assertTrue(store.update("sidebar", payload(image("b")), null))
        assertEquals(listOf("b"), store.list("sidebar", null).ids())
    }

    @Test fun `abandoned drafts are dropped oldest first`() {
        val store = DraftImageStore(directory, maxBytes = 9_000)
        for ((index, view) in listOf("old", "middle", "new").withIndex()) {
            val before = files().toSet()
            store.update(view, payload(image(view, 3_000)), null)
            Files.setLastModifiedTime((files() - before).single(), FileTime.fromMillis(1_000L + index))
        }
        assertTrue(store.list("old", null).isEmpty)
        assertEquals(listOf("middle"), store.list("middle", null).ids())
        // A draft over the limit on its own is still saved.
        store.update("huge", payload(image("huge", 9_000)), null)
        assertEquals(listOf("huge"), store.list("huge", null).ids())
        assertEquals(1, files().size)
    }
}
