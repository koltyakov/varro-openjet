package varro.server

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*
import java.nio.file.Files
import java.nio.file.Path

class AskAgentConfigTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun config(environment: Map<String, String> = emptyMap(), workspace: Path? = null) = AskAgentConfig(
        environment, { workspace?.toString() }, temporary.root.toPath(), temporary.root.toPath(),
    )

    private fun read(path: Path) = Json.parseOrNull(Files.readString(path)).asObjectOrNull()!!

    @Test fun `missing owned config is recreated even when its content is unchanged`() {
        config().use { config ->
            val path = Path.of(config.prepare(true).getValue("OPENCODE_CONFIG"))
            val original = Files.readString(path)
            Files.delete(path)
            assertTrue(config.rewrite(true))
            assertEquals(original, Files.readString(path))
            assertFalse(config.rewrite(true))
        }
    }

    @Test fun `symlink replacement is not followed while restoring a runtime config`() {
        config().use { config ->
            val path = Path.of(config.prepare(true).getValue("OPENCODE_CONFIG"))
            val other = temporary.newFile("other.json").toPath()
            Files.writeString(other, "{}")
            Files.delete(path)
            Files.createSymbolicLink(path, other)
            assertThrows(IllegalStateException::class.java) { config.rewrite(true) }
            assertEquals("{}", Files.readString(other))
        }
    }

    @Test fun `Ask is injected as read only and can be toggled without changing its config path`() {
        val config = config()
        val path = Path.of(config.prepare(true).getValue("OPENCODE_CONFIG"))
        val ask = read(path).obj("agent").obj("ask")!!
        assertEquals("primary", ask.str("mode"))
        assertEquals("deny", ask.obj("permission").str("*"))
        assertEquals("allow", ask.obj("permission").str("read"))
        assertFalse(ask.obj("permission")!!.has("bash"))
        // Code Mode carries fetch() in OpenCode 2.7.0, while what a script calls stays denied.
        assertEquals("allow", ask.obj("permission").str("execute"))
        // Without one permitted Code Mode tool, OpenCode tells the model not to call execute at all.
        assertEquals(setOf("opencode_models"), ask.obj("permission")!!.keySet().filterTo(mutableSetOf()) { it.startsWith("opencode_") })
        assertFalse(ask.obj("permission")!!.keySet().any { it in setOf("edit", "shell", "handoff") })
        assertTrue(ask.str("prompt")!!.contains("fetch() inside the execute tool"))
        assertFalse(config.rewrite(true))
        assertTrue(config.rewrite(false))
        assertFalse(read(path).has("agent"))
        assertTrue(config.rewrite(true))
        assertNotNull(read(path).obj("agent").obj("ask"))
        config.close()
        assertFalse(Files.exists(path.parent))
    }

    @Test fun `initially disabled Ask can be enabled and a new launch cleans the old file`() {
        config().use { config ->
            val old = Path.of(config.prepare(false).getValue("OPENCODE_CONFIG"))
            assertFalse(read(old).has("agent"))
            assertTrue(config.rewrite(true))
            val next = Path.of(config.prepare(true).getValue("OPENCODE_CONFIG"))
            assertNotEquals(old, next)
            assertFalse(Files.exists(old.parent))
        }
    }

    @Test fun `caller supplied config is not replaced or rewritten`() {
        val path = temporary.newFile("custom.json").toPath()
        Files.writeString(path, "{}")
        config(mapOf("OPENCODE_CONFIG" to path.toString())).use {
            assertTrue(it.prepare(true).isEmpty())
            assertFalse(it.rewrite(false))
        }
        assertEquals("{}", Files.readString(path))
    }

    @Test fun `V1 supplies a default for continuing after rejection independently of the Ask agent`() {
        config().use {
            val v1 = Path.of(it.prepare(false).getValue("OPENCODE_CONFIG"))
            assertEquals(true, read(v1).obj("experimental")?.get("continue_loop_on_deny")?.asBoolean)
            val v2 = Path.of(it.prepare(false, v2 = true).getValue("OPENCODE_CONFIG"))
            assertFalse(read(v2).has("experimental"))
        }
    }

    @Test fun `runtime config leaves automatic compaction to OpenCode`() {
        val compaction = """{"compaction":{"auto":false,"reserved":8192}}"""
        val root = temporary.newFolder("compaction").toPath()
        val file = root.resolve("opencode.json")
        Files.writeString(file, compaction)
        config(mapOf("OPENCODE_CONFIG_CONTENT" to compaction), root).use {
            val path = Path.of(it.prepare(true).getValue("OPENCODE_CONFIG"))
            assertFalse(read(path).has("compaction"))
            assertTrue(it.rewrite(false))
            assertFalse(read(path).has("compaction"))
            assertEquals(compaction, Files.readString(file))
        }
    }

    @Test fun `inline Ask including disabled or differently cased agents is preserved`() {
        listOf("""{"agent":{"Ask":{"disable":true}}}""", "not json").forEach { inline ->
            config(mapOf("OPENCODE_CONFIG_CONTENT" to inline)).use {
                val path = Path.of(it.prepare(true).getValue("OPENCODE_CONFIG"))
                assertFalse(read(path).has("agent"))
            }
        }
    }

    @Test fun `global JSONC and markdown Ask definitions prevent injection`() {
        val root = temporary.newFolder("global").toPath()
        val directory = Files.createDirectory(root.resolve("opencode"))
        val file = directory.resolve("opencode.jsonc")
        val original = """{ // user config
          "agent": { "ask": { "prompt": "Custom Ask", }, },
        }"""
        Files.writeString(file, original)
        config(mapOf("XDG_CONFIG_HOME" to root.toString())).use {
            val injected = Path.of(it.prepare(true).getValue("OPENCODE_CONFIG"))
            assertFalse(read(injected).has("agent"))
            assertEquals(original, Files.readString(file))
            Files.delete(file)
            Files.createDirectory(directory.resolve("agents"))
            Files.writeString(directory.resolve("agents/ask.md"), "Custom Ask")
            assertFalse(it.rewrite(true))
        }
    }

    @Test fun `project Ask is discovered up to the git root but not outside it`() {
        val root = temporary.newFolder("repo").toPath()
        Files.createDirectory(root.resolve(".git"))
        val child = Files.createDirectory(root.resolve("child"))
        Files.writeString(temporary.root.toPath().resolve("opencode.json"), """{"agent":{"ask":{}}}""")
        config(workspace = child).use {
            val path = Path.of(it.prepare(true).getValue("OPENCODE_CONFIG"))
            assertNotNull(read(path).obj("agent"))
            Files.writeString(root.resolve("opencode.json"), """{"agent":{"ask":{"disable":true}}}""")
            assertTrue(it.rewrite(true))
            assertFalse(read(path).has("agent"))
        }
    }

    @Test fun `only OpenCode agent directories and config names suppress the runtime agent`() {
        val root = temporary.newFolder("workspace").toPath()
        Files.createDirectory(root.resolve(".git"))
        Files.writeString(root.resolve("config.json"), "[]")
        Files.createDirectory(root.resolve("agents"))
        Files.writeString(root.resolve("agents/ask.md"), "Not an OpenCode agent")
        config(workspace = root).use {
            val path = Path.of(it.prepare(true).getValue("OPENCODE_CONFIG"))
            assertNotNull(read(path).obj("agent"))
            val directory = Files.createDirectories(root.resolve(".opencode/agent"))
            Files.writeString(directory.resolve("Ask.md"), "User's OpenCode agent")
            assertTrue(it.rewrite(true))
            assertFalse(read(path).has("agent"))
        }
    }
}
