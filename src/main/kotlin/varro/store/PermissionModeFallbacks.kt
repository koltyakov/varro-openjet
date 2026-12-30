package varro.store

import com.intellij.openapi.diagnostic.logger
import varro.protocol.Json
import varro.protocol.arr
import varro.protocol.strings

/**
 * Sessions whose permission mode was being saved and is not confirmed yet. Their rules on the server
 * can already be the new ones, so they count as `default` until a save or a recovery is confirmed.
 *
 * Kept on disk, because the IDE can close between the server's change and its confirmation.
 */
class PermissionModeFallbacks(private val journal: JsonJournal? = null) {
    @Volatile private var ids: Set<String> = try {
        journal?.read(Json.obj())?.arr(KEY)?.strings()?.toSet().orEmpty()
    } catch (failure: Exception) {
        logger<PermissionModeFallbacks>().warn("Could not read unconfirmed permission modes", failure)
        emptySet()
    }

    fun pending(): Set<String> = ids

    /** Throws when the record cannot be saved. The caller must then leave the session's rules alone. */
    @Synchronized fun stage(id: String) { if (id !in ids) save(ids + id) }

    /** The session stays pending when this throws. */
    @Synchronized fun settle(id: String) { if (id in ids) save(ids - id) }

    private fun save(next: Set<String>) {
        journal?.write(Json.obj(KEY to next.toList()))
        ids = next
    }

    private companion object { const val KEY = "sessionIds" }
}
