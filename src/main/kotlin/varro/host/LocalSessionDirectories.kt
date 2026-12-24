package varro.host

import varro.protocol.Json
import varro.server.RealPaths
import java.nio.file.Path

/** Return only candidate directories, using the spelling stored by the local server. */
internal object LocalSessionDirectories {
    private fun table(version: Int) = if (version == 2) "session_v2" else "session"

    fun read(path: Path, root: String, projectID: String?, version: Int, hidden: Set<String>,
        checkCancelled: () -> Unit): List<Pair<String, String?>> {
        val args = mutableListOf(root, Json.stringify(hidden))
        val helpers = if (version == 2) {
            args.add(Json.stringify(InternalHelperSessions.kinds))
            "AND coalesce(json_extract(metadata, '$.varroInternal'), '') NOT IN (SELECT value FROM json_each(?))"
        } else ""
        val rows = HistoryDatabase.open(path, checkCancelled = checkCancelled, seconds = 2).use { db ->
            HistoryDatabase.query(db, """
                SELECT DISTINCT directory, project_id FROM ${table(version)}
                WHERE parent_id IS NULL AND directory <> ?
                  AND id NOT IN (SELECT value FROM json_each(?))
                  $helpers
            """.trimIndent(), *args.toTypedArray()) { it.getString(1) to it.getString(2) }
        }
        val base = root.replace('\\', '/').trimEnd('/').lowercase() + "/"
        fun isBelow(directory: String) = directory.replace('\\', '/').lowercase().startsWith(base)
        val (listed, others) = rows.partition { (directory, project) -> projectID != null && project == projectID || isBelow(directory) }
        // A folder below the root can be saved through a symlink.
        val resolved = RealPaths.resolve(others.map { it.first }, checkCancelled)
        return listed + others.filter { (directory, _) -> resolved[directory]?.let(::isBelow) == true }
    }

    /** Session directories that were saved through a symlink, mapped to their real paths. */
    fun symlinked(path: Path, version: Int): Map<String, String> {
        val directories = HistoryDatabase.open(path, seconds = 2).use { db ->
            HistoryDatabase.query(db, "SELECT DISTINCT directory FROM ${table(version)}") { it.getString(1) }
        }.filterNotNull().filter { it.startsWith("/") && !it.endsWith("/") }
        // A removed folder no longer resolves to any workspace.
        return RealPaths.resolve(directories).filter { (saved, physical) -> saved != physical }
    }
}
