package varro.host

import com.intellij.openapi.diagnostic.logger
import varro.protocol.Json
import varro.server.WorkspacePaths
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executor

/**
 * A project listing a moved chat can also receive its events. Gives the project window at the actual
 * destination first choice, including when its focus keeps the alert silent. Markers contain no paths,
 * server addresses or chat data and never authorize access.
 *
 * Port of `notification-windows.ts`. Markers are shared by the JetBrains IDEs of one OS account.
 */
internal class NotificationWindows(
    private val directory: Path,
    /** Runs one task at a time, in order. */
    private val executor: Executor,
    pid: Long = ProcessHandle.current().pid(),
    private val isAlive: (Long) -> Boolean = { ProcessHandle.of(it).map(ProcessHandle::isAlive).orElse(false) },
) {
    private val log = logger<NotificationWindows>()
    private val suffix = ".$pid.${UUID.randomUUID()}"
    private var marker: String? = null

    /** Claims [folder] on [server], or withdraws the claim. */
    @Synchronized fun select(server: String? = null, folder: String? = null) {
        val next = if (server.isNullOrEmpty() || folder.isNullOrEmpty()) null else folderKey(server, folder) + suffix
        if (next == marker) return
        val previous = marker
        marker = next
        runCatching {
            executor.execute {
                previous?.let(::remove)
                if (next == null || !isCurrent(next)) return@execute
                runCatching { Files.createDirectories(directory.resolve(next)) }.onFailure {
                    synchronized(this) { if (marker == next) marker = null }
                    log.warn("Could not register the notification window", it)
                }
            }
        }.onFailure { log.warn("Could not update the notification window", it) }
    }

    @Synchronized private fun isCurrent(name: String) = marker == name

    /** Whether this window may announce a chat. One directory read covers a whole batch. */
    fun deliveryFilter(server: String): (destination: String?) -> Boolean {
        val claimed = HashSet<String>()
        try {
            Files.newDirectoryStream(directory).use { entries ->
                for (entry in entries) {
                    val name = entry.fileName.toString()
                    val match = NAME.matchEntire(name) ?: continue
                    if (name.endsWith(suffix)) continue
                    if (isAlive(match.groupValues[2].toLong())) claimed.add(match.groupValues[1])
                    // A crashed IDE could not withdraw its own unique marker.
                    else remove(name)
                }
            }
        } catch (_: NoSuchFileException) {
            // No window has registered yet.
        } catch (failure: Exception) {
            log.warn("Could not check notification windows", failure)
        }
        return { destination -> destination == null || folderKey(server, destination) !in claimed }
    }

    private fun remove(name: String) {
        runCatching { Files.deleteIfExists(directory.resolve(name)) }
            .onFailure { log.warn("Could not remove a notification window marker", it) }
    }

    private companion object {
        val NAME = Regex("([a-f0-9]{64})\\.([1-9]\\d{0,9})\\.[a-f0-9-]{36}")

        fun folderKey(server: String, folder: String): String = MessageDigest.getInstance("SHA-256")
            .digest(Json.stringify(Json.array(listOf(server, WorkspacePaths.normalizeIdentity(folder) ?: folder))).toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}
