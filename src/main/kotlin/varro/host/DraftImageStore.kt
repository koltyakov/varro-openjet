package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.logger
import varro.protocol.Json
import varro.protocol.arr
import varro.protocol.asArrayOrNull
import varro.protocol.asObjectOrNull
import varro.protocol.num
import varro.protocol.str
import varro.store.JsonJournal
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * Pasted images of unsent drafts. A page keeps its draft text and files in its own view state, but
 * leaves images to the host, which returns them after a reload or restart. Counterpart of upstream
 * `draft-image-store.ts`.
 *
 * Every draft has its own file, so an edit rewrites only that draft. Images stay when a chat tab
 * closes, because reopening the tab restores the rest of its draft too. [maxBytes] bounds what
 * tabs that never reopen leave behind.
 */
internal class DraftImageStore(private val directory: Path, private val maxBytes: Long = 512L * 1024 * 1024) {
    private val log = logger<DraftImageStore>()

    /** A draft that cannot be read must not keep its view from loading. */
    @Synchronized fun list(viewId: String, key: String?): JsonArray = try {
        parse(JsonJournal(file(viewId, key)).read(Json.obj()).get("images") ?: JsonArray()) ?: error("Invalid images")
    } catch (failure: Exception) {
        log.warn("Could not restore the pasted images of a draft in $viewId", failure)
        JsonArray()
    }

    /**
     * Saves a `composer/images-update` before returning. Without a `key` it belongs to the
     * [selected] draft. False when the message is malformed, which leaves the saved images alone.
     */
    @Synchronized fun update(viewId: String, payload: JsonObject?, selected: String?): Boolean {
        val images = parse(payload?.get("images")) ?: return false
        val requested = payload?.get("key")
        val key = when {
            requested == null -> selected
            requested.isJsonNull -> null
            else -> payload.str("key")?.takeIf(DraftAttachments::isKey) ?: return false
        }
        val file = file(viewId, key)
        if (images.isEmpty) {
            Files.deleteIfExists(file)
            return true
        }
        AttachmentStore.createPrivateDirectories(file.parent)
        JsonJournal(file).write(Json.obj("images" to images))
        prune(file)
        return true
    }

    /** Drops the drafts left alone the longest, never the one just saved. */
    private fun prune(saved: Path) = try {
        val files = Files.walk(directory).use { paths -> paths.filter { Files.isRegularFile(it) }.toList() }
        var total = files.sumOf(Files::size)
        for (file in files.filter { it != saved }.sortedBy { Files.getLastModifiedTime(it) }) {
            if (total <= maxBytes) break
            total -= Files.size(file)
            Files.deleteIfExists(file)
        }
    } catch (failure: java.io.IOException) { log.warn("Could not prune old draft images", failure) }

    private fun file(viewId: String, key: String?) = directory.resolve(hash(viewId)).resolve("${key?.let(::hash) ?: "shared"}.json")

    private fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        private const val MAX_IMAGES = 5
        private const val MAX_IMAGE_BYTES = 5L * 1024 * 1024
        private val BASE64 = Regex("[A-Za-z0-9+/]*+={0,2}")

        /**
         * The images when every one is valid, as in upstream's `sanitizeClipboardImages`, else null.
         * The attachment copy (`contextFile`) is left out: it can be cleaned up while the draft
         * waits, and the page stores a new one when a model needs it.
         */
        private fun parse(value: JsonElement?): JsonArray? {
            val images = value.asArrayOrNull()?.takeIf { it.size() <= MAX_IMAGES } ?: return null
            return Json.array(images.map { parseImage(it.asObjectOrNull()) ?: return null })
        }

        private fun parseImage(image: JsonObject?): JsonObject? {
            fun text(name: String, limit: Int) = image.str(name)?.takeIf { it.length in 1..limit }
            fun count(name: String) = image.num(name)?.takeIf { it >= 0 && it <= MAX_SAFE_INTEGER && it % 1 == 0.0 }?.toLong()
            val mime = text("mime", 256) ?: return null
            val size = count("size")?.takeIf { it <= MAX_IMAGE_BYTES } ?: return null
            val url = text("url", 8 * 1024 * 1024) ?: return null
            val prefix = "data:$mime;base64,"
            if (!url.startsWith(prefix) || decodedSize(url.substring(prefix.length)) != size) return null
            return Json.obj(
                "id" to (text("id", 512) ?: return null), "url" to url, "mime" to mime,
                "filename" to (text("filename", 512) ?: return null), "size" to size,
            ).apply {
                if (image!!.has("contentKey")) addProperty("contentKey", text("contentKey", 512) ?: return null)
                if (image.has("attachmentSequence")) addProperty("attachmentSequence", count("attachmentSequence") ?: return null)
            }
        }

        private fun decodedSize(value: String): Long? =
            if (value.length % 4 != 0 || !BASE64.matches(value)) null
            else value.length / 4L * 3 - value.takeLast(2).count { it == '=' }

        private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991.0
    }
}
