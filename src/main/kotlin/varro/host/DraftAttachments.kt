package varro.host

import com.google.gson.JsonObject
import varro.protocol.Json
import varro.protocol.str

/**
 * Names the composer draft that owns host attachments. With per-session drafts the webview drops
 * an attachment that does not name its draft, so replies carry the key selected when they were
 * requested, even if another chat is open by the time a file has been read.
 *
 * The webview keeps files in its own per-view state, so the host holds no attachments to replay.
 */
class DraftAttachments(private val send: (JsonObject) -> Unit) {
    @Volatile var key: String? = null
        private set
    private var ready = false
    private val waiting = mutableListOf<Pair<String, Any?>>()

    /** Accepts only well-formed selections. A null key is the shared draft. */
    fun select(payload: JsonObject?) {
        val value = payload?.get("key") ?: return
        key = if (value.isJsonNull) null else payload.str("key")?.takeIf(::isKey) ?: return
    }

    fun post(type: String, payload: Any?, owner: String?) = send(Json.message(type, payload).apply {
        owner?.let { addProperty("draftKey", it) }
    })

    /** For attachments from outside the view: a loading view has not named its draft yet. */
    @Synchronized fun postToSelected(type: String, payload: Any?) {
        if (ready) post(type, payload, key) else waiting += type to payload
    }

    /** The view names its restored draft before it becomes ready. */
    @Synchronized fun markReady(perSession: Boolean) {
        if (!perSession) key = null
        ready = true
        waiting.forEach { (type, payload) -> post(type, payload, key) }
        waiting.clear()
    }

    @Synchronized fun reset() { ready = false }

    companion object {
        private const val MAX_KEY_LENGTH = 2 * 4096
        fun isKey(value: String) = value.length <= MAX_KEY_LENGTH && value.startsWith("varro.inputDraft:") && value.endsWith(":session")
    }
}
