package varro.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodeCliWindowsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `invalid configured Windows paths point to CLI path before lookup`() {
        for ((command, reason) in listOf(
            "C:\\100%\\opencode.cmd" to "^ or %",
            "open^code.exe" to "^ or %",
            "\"C:\\tools\\opencode.exe\"" to "without double quotes",
            "opencode\r\n.cmd" to "line break",
            "opencode.bat." to "dot or whitespace",
            "opencode.bat " to "dot or whitespace",
        )) {
            val cli = OpenCodeCli({ command }, { null }, emptyMap(), windows = true)
            val error = assertThrows(IllegalArgumentException::class.java) { cli.resolve() }
            val message = error.message.orEmpty()
            assertTrue(message, message.contains(reason))
            assertTrue(message, message.contains("Set CLI path in Varro settings"))
        }
    }

    @Test fun `both configured names and automatic discovery check the resolved path`() {
        val directory = temporary.newFolder("100% tools")
        val shim = directory.resolve("opencode.cmd").apply { createNewFile() }
        for (setting in listOf("opencode", "")) {
            val cli = OpenCodeCli({ setting }, { null }, mapOf("Path" to directory.path), windows = true)
            val error = assertThrows(IllegalArgumentException::class.java) { cli.resolve() }
            assertTrue(error.message.orEmpty().contains(shim.absolutePath))
        }
        val cli = OpenCodeCli({ shim.absolutePath }, { null }, emptyMap(), windows = false)
        assertEquals(shim.absolutePath, cli.resolve().command)
        assertEquals(listOf(shim.absolutePath, "--version"), cli.launchCommandLine(shim.absolutePath, listOf("--version")))
    }

    @Test fun `batch launch keeps allowed paths and distinguishes invalid arguments from invalid commands`() {
        val shim = temporary.newFolder("OpenCode !&()").resolve("opencode.cmd").apply { createNewFile() }
        val cli = OpenCodeCli({ shim.absolutePath }, { null }, emptyMap(), windows = true)
        val command = cli.resolve().command
        assertEquals(listOf("cmd.exe", "/d", "/q", "/v:off", "/s", "/c", "\"$command\" --version"),
            cli.launchCommandLine(command, listOf("--version")))
        val error = assertThrows(IllegalArgumentException::class.java) { cli.launchCommandLine(command, listOf("a\nb")) }
        assertFalse(error.message.orEmpty().contains("CLI path"))
    }
}
