package varro.host

import org.junit.Assert.*
import org.junit.Test

class TerminalServiceTest {
    @Test fun `npm setup and upgrades permit only the selected CLI installer`() {
        for (name in listOf("opencode-ai", "@opencode/cli")) {
            assertTrue("npm i -g --allow-scripts=$name $name" in TerminalService.ALLOWED_COMMANDS)
            assertTrue("npm install -g --allow-scripts=$name $name@latest" in TerminalService.ALLOWED_COMMANDS)
            assertFalse("npm i -g --allow-scripts=* $name" in TerminalService.ALLOWED_COMMANDS)
        }
    }

    @Test fun `Claude Code login is allowlisted without allowing arbitrary shell commands`() {
        assertTrue("claude auth login" in TerminalService.ALLOWED_COMMANDS)
        for (command in listOf("claude auth login; whoami", "claude auth login && whoami", "claude auth login --token secret", "claude update")) {
            assertFalse(command in TerminalService.ALLOWED_COMMANDS)
        }
    }
}
