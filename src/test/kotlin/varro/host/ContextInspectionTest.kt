package varro.host

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.Json
import java.nio.file.Files

class ContextInspectionTest {
    @JvmField @Rule val temporary = TemporaryFolder()

    @Test fun `preview checks sequence and untruncated identity and never reveals message text`() {
        val title = "a".repeat(300)
        fun raw(seq: Long, source: String) = Json.obj("sessionID" to "s", "throughSeq" to seq, "parts" to listOf(
            Json.obj("slot" to "system", "index" to 0, "tokens" to 3, "title" to title,
                "ref" to Json.obj("source" to source), "text" to "system content\n"),
            Json.obj("slot" to "messages", "index" to 1, "tokens" to 2, "title" to "secret snippet", "text" to "secret message"),
            Json.obj("slot" to "tools", "index" to 2, "tokens" to 5, "text" to "secret tool"),
        ))
        val parts = ContextInspection.index(raw(4, "global"), "s", 4)
        assertNull(parts.preview)
        assertFalse(parts.toString().contains("secret"))
        val selected = ContextInspection.index(raw(5, "global"), "s", 4, parts.parts.first())
        assertEquals("system content\n", selected.preview)
        assertFalse(selected.toString().contains("secret"))
        assertThrows(IllegalArgumentException::class.java) { ContextInspection.index(raw(5, "project"), "s", 4, parts.parts.first()) }
        assertThrows(IllegalArgumentException::class.java) { ContextInspection.index(raw(3, "global"), "s", 4) }
        assertThrows(IllegalArgumentException::class.java) { ContextInspection.index(raw(4, "global"), "s", 4, parts.parts[1]) }
        assertThrows(IllegalArgumentException::class.java) { ContextInspection.index(raw(4, "global"), "other", 4) }
    }

    @Test fun `file actions reject traversal and links beyond the authorized directory`() {
        val root = temporary.newFolder().toPath()
        val inside = Files.createFile(root.resolve("inside"))
        val outside = temporary.newFile().toPath()
        assertEquals(inside.toRealPath(), ContextInspection.workspaceFile(root, "inside"))
        assertNull(ContextInspection.workspaceFile(root, "../${outside.fileName}"))
        assertNull(ContextInspection.workspaceFile(root, outside.toString()))
        if (runCatching { Files.createSymbolicLink(root.resolve("alias"), outside) }.isSuccess)
            assertNull(ContextInspection.workspaceFile(root, "alias"))
    }
}
