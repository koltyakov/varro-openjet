package varro.store

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SharedSessionMarksTest {
    @get:Rule val temporary = TemporaryFolder()
    private val directory: Path by lazy { temporary.root.toPath().resolve("session-marks") }
    private var clock = 1_000L
    private fun marks() = SharedSessionMarks(directory, { clock })
    private fun file(name: String) = directory.resolve(name)
    private fun json(name: String) = Json.parse(Files.readString(file(name))).asJsonObject
    private fun write(name: String, text: String) { Files.createDirectories(directory); Files.writeString(file(name), text) }

    @Test fun `windows share pins in upstream's file format and hear about each other`() {
        val first = marks(); val second = marks()
        val heard = mutableListOf<Pair<SharedSessionMarks.Kind, Boolean>>()
        val remove = second.addListener { kind, external -> heard += kind to external }
        first.setPinned("ses_a", true); first.setPinned("ses_b", true)
        assertEquals(Json.obj("version" to 1, "pinned" to listOf("ses_b", "ses_a")), json("pins.json"))
        second.refresh(); second.refresh()
        assertEquals(listOf("ses_b", "ses_a"), second.pins())
        assertEquals(listOf(SharedSessionMarks.Kind.PINS to true), heard)
        assertEquals(listOf("ses_a", "ses_b"), second.reorderPin("ses_a", "ses_b"))
        first.setPinned("ses_c", true)
        assertEquals(listOf("ses_c", "ses_a", "ses_b"), first.pins())
        second.unpin(listOf("ses_a", "ses_unknown"))
        assertEquals(listOf("ses_c", "ses_b"), second.pins())
        assertEquals(1_000L, json("pins.json").obj("removed").long("ses_a"))
        remove()
        val count = heard.size
        second.setPinned("ses_d", true)
        assertEquals(count, heard.size)
    }

    @Test fun `concurrent windows keep every pin`() {
        val windows = List(4) { marks() }
        Executors.newFixedThreadPool(8).use { executor ->
            (1..40).map { id -> executor.submit { windows[id % 4].setPinned("ses_$id", true) } }.forEach { it.get(20, TimeUnit.SECONDS) }
        }
        assertEquals((1..40).map { "ses_$it" }.toSet(), marks().pins().toSet())
        assertTrue(Files.list(directory).use { files -> files.map { it.fileName.toString() }.toList() } == listOf("pins.json"))
    }

    @Test fun `old project marks move once and removed ones stay removed`() {
        val marks = marks()
        marks.setPinned("ses_gone", true); marks.setPinned("ses_gone", false)
        marks.setTodo("ses_done", true); clock = 2_000; marks.removeTodo("ses_done")
        val store = VarroStore().apply { loadState(VarroStore.StoreState().apply {
            pinnedSessionIds = Json.stringify(Json.array(listOf("ses_old", "ses_gone", "ses_old")))
            todoSessions = Json.stringify(Json.obj("ses_done" to 1_500, "ses_later" to 3_000, "ses_text" to "later", "" to 1))
        }) }
        assertThrows(IllegalStateException::class.java) { store.migrateMarks { _, _ -> error("locked") } }
        assertEquals(listOf("ses_old", "ses_gone"), store.legacyPinnedSessionIds)
        store.migrateMarks(marks::import)
        assertEquals(listOf("ses_old"), marks.pins())
        assertEquals(listOf("ses_later"), marks.todos())
        assertTrue(store.legacyPinnedSessionIds.isEmpty() && store.legacyTodoSessions.isEmpty())
        store.migrateMarks { _, _ -> fail("Nothing is left to migrate") }
    }

    @Test fun `ToDo marks last until a later prompt and survive older ones`() {
        val marks = marks()
        marks.setTodo("ses_a", true)
        marks.clearTodoForPrompt("ses_a", 999)
        assertEquals(listOf("ses_a"), marks.todos())
        clock = 1_100
        // A server clock running ahead counts as now, so a mark set afterwards stays.
        marks.clearTodoForPrompt("ses_a", 900_000)
        assertTrue(marks.todos().isEmpty())
        clock = 1_200
        assertEquals(listOf("ses_a"), marks.setTodo("ses_a", true))
        // Another window's mark arrives after this one already saw the later prompt.
        val other = marks()
        marks.clearTodoForPrompt("ses_b", 1_150)
        clock = 1_140
        other.setTodo("ses_b", true); other.setTodo("ses_c", true)
        marks.refresh()
        assertEquals(setOf("ses_a", "ses_c"), marks.todos().toSet())
    }

    @Test fun `unsupported or damaged files are never replaced`() {
        for (text in listOf("{\"version\":2,\"pinned\":[\"ses_new\"]}", "not json", "[]")) {
            write("pins.json", text)
            val marks = marks()
            assertTrue(marks.pins().isEmpty())
            assertThrows(IllegalStateException::class.java) { marks.setPinned("ses_a", true) }
            assertEquals(text, Files.readString(file("pins.json")))
        }
        // Fields added by a newer host of the same version survive an edit.
        write("pins.json", "{\"version\":1,\"pinned\":[\"ses_b\"],\"future\":true}")
        marks().setPinned("ses_a", true)
        assertEquals(true, json("pins.json").bool("future"))
    }

    @Test fun `old removals give way to one cutoff`() {
        val body = Json.obj()
        SharedMarksFile.recordRemovals(body, List(SharedMarksFile.MAX_REMOVALS) { "ses_$it" }, 5)
        assertFalse(body.has("forgottenUntil"))
        SharedMarksFile.recordRemovals(body, listOf("ses_last"), 9)
        assertEquals(SharedMarksFile.MAX_REMOVALS, body.obj("removed")!!.size())
        assertEquals(5L, body.long("forgottenUntil"))
        assertTrue(SharedMarksFile.wasRemovedSince(body, "ses_never_seen", 5))
        assertFalse(SharedMarksFile.wasRemovedSince(body, "ses_never_seen", 6))
        assertTrue(SharedMarksFile.wasRemovedSince(body, "ses_last", 9))
    }

    @Test fun `a failed deletion keeps the binned chat and another entry is not removed`() {
        val root = Json.obj("id" to "ses_a", "directory" to "/repo")
        write("trash.json", Json.obj("version" to 1, "entries" to listOf(
            Json.obj("rootID" to "ses_a", "root" to root, "sessions" to listOf(root), "deletedAt" to 10),
            Json.obj("rootID" to "damaged"))).toString())
        val marks = marks()
        assertTrue(marks.isTrashed("ses_a"))
        assertThrows(IllegalStateException::class.java) { marks.removeTrash("ses_a", 10) { error("offline") } }
        assertFalse(marks.removeTrash("ses_a", 11) { fail("Another entry") })
        assertTrue(marks.isTrashed("ses_a"))
        assertTrue(marks.removeTrash("ses_a", 10))
        assertFalse(marks.isTrashed("ses_a"))
        assertEquals(1, json("trash.json").arr("entries")!!.size())
        assertNotNull(json("trash.json").obj("removed").long("ses_a"))
    }
}
