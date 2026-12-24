package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import varro.protocol.Json
import varro.protocol.bool
import varro.protocol.str

/**
 * Names the composer draft that owns host attachments. With per-session drafts the webview drops
 * an attachment that does not name its draft, so replies carry the key selected when they were
 * requested, even if another chat is open by the time a file has been read. When a new chat's
 * draft becomes its session's draft, those replies follow it.
 *
 * The webview keeps files in its own per-view state, so the host replays only pasted images, which
 * [images] reads for one draft.
 */
class DraftAttachments(private val send: (JsonObject) -> Unit, private val images: (key: String?) -> JsonArray = { JsonArray() }) {
    /** One selected draft. Only adoption changes its key, so a later draft can reuse the old one. */
    class Draft internal constructor(@Volatile internal var key: String?)

    @Volatile var current = Draft(null)
        private set
    val key: String? get() = current.key
    private var ready = false
    private val waiting = mutableListOf<Pair<String, Any?>>()
    private val restoring = mutableListOf<Draft>()

    /** Accepts only well-formed selections. A null key is the shared draft. */
    fun select(payload: JsonObject?) {
        val value = payload?.get("key") ?: return
        val next = if (value.isJsonNull) null else payload.str("key")?.takeIf(::isKey) ?: return
        if (payload.has("adoptFrom")) {
            val source = payload.str("adoptFrom")?.takeIf(::isKey)
            if (next == null || source == null || payload.bool("restore") != false) return
            if (source == current.key) { current.key = next; return }
        }
        if (next != current.key) current = Draft(next)
        if (payload.bool("restore") == true) restoreImages(current)
    }

    /** A loading view asks before it is ready. Images would overflow its message queue until then. */
    @Synchronized private fun restoreImages(draft: Draft) {
        if (!ready) { restoring += draft; return }
        val saved = images(draft.key)
        if (!saved.isEmpty) post("composer/images-sync", Json.obj("images" to saved), draft)
    }

    fun post(type: String, payload: Any?, owner: Draft?) = send(Json.message(type, payload).apply {
        owner?.key?.let { addProperty("draftKey", it) }
    })

    /** For attachments from outside the view: a loading view has not named its draft yet. */
    @Synchronized fun postToSelected(type: String, payload: Any?) {
        if (ready) post(type, payload, current) else waiting += type to payload
    }

    /** The view names its restored draft before it becomes ready. */
    @Synchronized fun markReady(perSession: Boolean) {
        if (!perSession) {
            // The view does not ask for the shared draft.
            current = Draft(null)
            restoring.clear()
            restoring += current
        }
        ready = true
        restoring.forEach(::restoreImages)
        restoring.clear()
        waiting.forEach { (type, payload) -> post(type, payload, current) }
        waiting.clear()
    }

    @Synchronized fun reset() { ready = false; restoring.clear() }

    companion object {
        private const val MAX_KEY_LENGTH = 2 * 4096
        fun isKey(value: String) = value.length <= MAX_KEY_LENGTH && value.startsWith("varro.inputDraft:") && value.endsWith(":session")
    }
}
