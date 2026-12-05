package varro.host

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*
import java.nio.file.Files
import java.security.MessageDigest
import java.util.HexFormat

class SessionStepFilesTest {
    @JvmField @Rule val temporary = TemporaryFolder()
    private fun session(directory: String) = Json.obj("id" to "ses_root", "projectID" to "project",
        "location" to Json.obj("directory" to directory))
    private fun step(id: String, at: Int, vararg files: String) = Json.obj("id" to id, "type" to "assistant",
        "time" to Json.obj("created" to at, "completed" to at + 1), "content" to listOf(Json.obj("type" to "tool", "name" to "shell")),
        "snapshot" to Json.obj("files" to files.toList()))

    @Test fun `rewound steps and their children stay out of moved history`() {
        val info = session("/new").apply { add("revert", Json.obj("messageID" to "msg_3")) }
        val move = Json.obj("id" to "msg_2", "type" to "location-switched", "time" to Json.obj("created" to 20),
            "location" to Json.obj("directory" to "/new"), "previous" to Json.obj("location" to Json.obj("directory" to "/old")))
        val root = SessionStepFiles.parse(info, listOf(step("msg_3", 30, "hidden"), move, step("msg_1", 10, "kept", "node_modules/pkg.js")), true, true)
        val child = SessionStepFiles.parse(Json.obj("id" to "ses_child", "parentID" to "ses_root", "time" to Json.obj("created" to 30)),
            listOf(step("msg_4", 31, "/new/child")), true, true)
        val result = SessionStepFiles.combine(root, listOf(child), null, false)
        assertEquals(true, result.bool("applies"))
        val file = result.arr("files")!!.single().asJsonObject
        assertEquals("/old/kept", file.str("path"))
        assertEquals(listOf(10L), file.arr("ownSteps")!!.map { it.asLong })
        assertEquals("/old", result.arr("placements")!!.single().asJsonObject.str("directory"))
        assertFalse(result.has("truncated"))
    }

    @Test fun `unknown fork origin keeps absolute evidence and omits guesses`() {
        val root = SessionStepFiles.parse(session("/fork"), listOf(step("msg_fork_9", 10, "/known", "maybe")), true, true, uncertainFork = true)
        val result = SessionStepFiles.combine(root, emptyList(), null, false)
        assertEquals("/known", result.arr("files")!!.single().asJsonObject.str("path"))
        assertTrue(result.get("truncated").asBoolean)
        assertFalse(result.arr("placements")!!.single().asJsonObject.has("directory"))
    }

    @Test fun `compares recorded trees without including other working tree changes`() {
        val checkout = temporary.newFolder("workspace").toPath().toRealPath()
        val data = temporary.newFolder("data").toPath()
        val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(checkout.toString().toByteArray()))
        val repository = Files.createDirectories(data.resolve("snapshot/project/$hash"))
        fun git(vararg args: String): String {
            val options = if (args.first() == "init") emptyList() else listOf("--git-dir=$repository", "--work-tree=$checkout")
            val process = ProcessBuilder(listOf("git") + options + args)
                .directory(checkout.toFile()).redirectErrorStream(true).start()
            val text = process.inputStream.bufferedReader().use { it.readText() }.trim()
            assertEquals(text, 0, process.waitFor())
            return text
        }
        git("init", "--bare", repository.toString())
        val first = git("write-tree")
        Files.writeString(checkout.resolve("saved.txt"), "recorded\n")
        git("add", "--", "saved.txt")
        val last = git("write-tree")
        Files.writeString(checkout.resolve("saved.txt"), "later\nchanges\n")
        val row = step("msg_1", 10, "saved.txt", "unchanged").apply {
            obj("snapshot")!!.apply { addProperty("start", first); addProperty("end", last) }
        }
        val root = SessionStepFiles.parse(session(checkout.toString()), listOf(row), true, true)
        val result = SessionStepFiles.combine(root, emptyList(), data, false)
        val file = result.arr("files")!!.single().asJsonObject
        assertEquals("added", file.str("status"))
        assertEquals(1, file.int("additions"))
        assertEquals(checkout.toString(), result.obj("covered").arr("ranges")!!.single().asJsonObject.str("directory"))
        val matched = listOf(Json.obj("path" to "$checkout/saved.txt"))
        val others = listOf(Json.obj("path" to "$checkout/unchanged"))
        val part = Json.obj("state" to Json.obj("metadata" to Json.obj("stepFiles" to Json.obj("matched" to matched,
            "others" to others, "snapshot" to Json.obj("projectID" to "project", "checkout" to checkout.toString(),
                "start" to first, "end" to last)))))
        val details = StepSnapshots.details(part, data).obj("state").obj("metadata").obj("stepFiles")!!
        assertFalse(details.has("snapshot"))
        val saved = details.arr("matched")!!.single().asJsonObject
        assertEquals(1, saved.int("additions"))
        assertTrue(saved.str("patch")!!.contains("+recorded\n"))
        assertFalse(saved.str("patch")!!.contains("+later"))
        assertEquals(Json.array(others), details.arr("others"))
        val remote = StepSnapshots.details(part, null).obj("state").obj("metadata").obj("stepFiles")!!
        assertEquals(Json.array(matched), remote.arr("matched"))
        assertFalse(remote.has("snapshot"))
    }
}
