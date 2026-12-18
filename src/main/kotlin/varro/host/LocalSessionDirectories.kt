package varro.host

import varro.protocol.Json
import java.nio.file.Path

/** Return only candidate directories, using the spelling stored by the local server. */
internal object LocalSessionDirectories {
    fun read(path: Path, root: String, projectID: String?, version: Int, hidden: Set<String>,
        checkCancelled: () -> Unit): List<Pair<String, String?>> {
        val prefix = root.replace('\\', '/').trimEnd('/').replace("!", "!!").replace("%", "!%").replace("_", "!_") + "/%"
        val table = if (version == 2) "session_v2" else "session"
        val args = mutableListOf(root, projectID, prefix, Json.stringify(hidden))
        val helpers = if (version == 2) {
            args.add(Json.stringify(InternalHelperSessions.kinds))
            "AND coalesce(json_extract(metadata, '$.varroInternal'), '') NOT IN (SELECT value FROM json_each(?))"
        } else ""
        return HistoryDatabase.open(path, checkCancelled = checkCancelled, seconds = 2).use { db ->
            HistoryDatabase.query(db, """
                SELECT DISTINCT directory, project_id FROM $table
                WHERE parent_id IS NULL AND directory <> ?
                  AND (project_id = ? OR replace(directory, char(92), '/') LIKE ? ESCAPE '!')
                  AND id NOT IN (SELECT value FROM json_each(?))
                  $helpers
            """.trimIndent(), *args.toTypedArray()) { it.getString(1) to it.getString(2) }
        }
    }
}
