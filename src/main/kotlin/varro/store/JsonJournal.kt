package varro.store

import com.google.gson.JsonObject
import varro.protocol.Json
import varro.protocol.asObjectOrNull
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

class JsonJournal(private val path: Path) {
    fun read(fallback: JsonObject): JsonObject = if (Files.exists(path)) {
        Json.parseOrNull(Files.readString(path)).asObjectOrNull() ?: error("Invalid journal: $path")
    } else fallback

    @Synchronized fun write(value: JsonObject) {
        Files.createDirectories(path.parent)
        val temporary = Files.createTempFile(path.parent, "journal-", ".tmp")
        try {
            FileChannel.open(temporary, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(value.toString().toByteArray(Charsets.UTF_8))
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            replace(temporary)
        } finally { Files.deleteIfExists(temporary) }
    }

    /** Windows readers and antivirus can briefly deny replacement. The committed file stays intact meanwhile. */
    private fun replace(temporary: Path) {
        var attempt = 0
        while (true) try {
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return
        } catch (failure: java.nio.file.FileSystemException) {
            if (!System.getProperty("os.name").lowercase().contains("windows") || attempt >= 7) throw failure
            Thread.sleep(minOf(10L shl attempt++, 200L))
        }
    }
}
