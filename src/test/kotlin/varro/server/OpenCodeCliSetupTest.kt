package varro.server

import org.junit.Assert.*
import org.junit.Test

class OpenCodeCliSetupTest {
    @org.junit.Rule @JvmField val temporary = org.junit.rules.TemporaryFolder()

    @Test fun `native setup accepts only executable OpenCode files`() {
        val file = temporary.newFile("opencode2")
        file.setExecutable(true)
        OpenCodeCli.validateSelection(file.toPath(), false)
        val other = temporary.newFile("another").apply { setExecutable(true) }
        assertThrows(IllegalArgumentException::class.java) { OpenCodeCli.validateSelection(other.toPath(), false) }
        assertThrows(IllegalArgumentException::class.java) { OpenCodeCli.validateSelection(temporary.newFolder("opencode").toPath(), false) }
        assertThrows(IllegalArgumentException::class.java) { OpenCodeCli.validateSelection(file.toPath().fileName, false) }
    }

    @Test fun `missing CLI notification points to host specific setup`() {
        val message = OpenCodeCli.MISSING_CLI_MESSAGE
        assertTrue(message.contains("set up OpenCode or choose an installed copy"))
        assertFalse(Regex("\\bv1\\b|restart", RegexOption.IGNORE_CASE).containsMatchIn(message))
        val info = OpenCodeCommandInfo("opencode", false, "", OpenCodeInstallMethod.UNKNOWN, emptyList())
        assertEquals(message, OpenCodeCliMissingException(info).message)
    }

    @Test fun `missing CLI classification accepts the notification and preserves spawn error markers`() {
        for (message in listOf(OpenCodeCli.MISSING_CLI_MESSAGE, "Startup failed: ${OpenCodeCli.MISSING_CLI_MESSAGE}",
            "spawn opencode ENOENT", "opencode: command not found")) {
            assertTrue(message, OpenCodeCli.isMissingCliFailure(message))
        }
        assertFalse(OpenCodeCli.isMissingCliFailure("OpenCode authentication failed"))
    }

    @Test fun `configured path failures retain their distinct repair message`() {
        val info = OpenCodeCommandInfo("/missing/opencode", false, "/missing/opencode", OpenCodeInstallMethod.CONFIGURED, emptyList())
        assertEquals("The configured OpenCode command was not found: /missing/opencode", OpenCodeCliMissingException(info).message)
    }
}
