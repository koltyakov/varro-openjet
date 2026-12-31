package varro.server

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class ProcessIdentityTest {
    private val pid = ProcessHandle.current().pid()

    /** The JDK's default Windows quoting: wrap arguments containing whitespace, leave inner quotes alone. */
    private fun javaCommandLine(arguments: List<String>) = arguments.joinToString(" ") {
        if (it.any(Char::isWhitespace)) "\"$it\"" else it
    }

    /** What the started program receives; none of these arguments contain backslashes. */
    private fun windowsArguments(commandLine: String): List<String> {
        val arguments = mutableListOf<String>()
        val current = StringBuilder()
        var quoted = false
        for (char in commandLine) when {
            char == '"' -> quoted = !quoted
            char.isWhitespace() && !quoted -> { if (current.isNotEmpty()) arguments.add(current.toString()); current.clear() }
            else -> current.append(char)
        }
        if (current.isNotEmpty()) arguments.add(current.toString())
        return arguments
    }

    private inner class Windows(val reply: (String) -> String) : ProcessIdentity("Windows 11") {
        val scripts = mutableListOf<String>()
        override fun command(vararg arguments: String): String {
            assertEquals(listOf("powershell.exe", "-NoProfile", "-Command"), arguments.take(3))
            // PowerShell joins everything after -Command, so a script split at an inner quote loses that quote.
            val received = windowsArguments(javaCommandLine(arguments.toList())).drop(3).joinToString(" ")
            assertEquals("PowerShell must receive the script unchanged", arguments[3], received)
            scripts.add(received)
            return reply(received)
        }
    }

    @Test fun `quoting model loses the double quotes reported in issue 4`() {
        val script = "Get-CimInstance Win32_Process -Filter \"ProcessId = 42\""
        val received = windowsArguments(javaCommandLine(listOf("powershell.exe", "-Command", script))).drop(2).joinToString(" ")
        assertEquals("Get-CimInstance Win32_Process -Filter ProcessId = 42", received)
    }

    @Test fun `Windows probes reach PowerShell intact and return process identity`() {
        val identity = Windows { script ->
            when {
                "GetOwnerSid" in script -> "639335881915854690\r\n639335881915854690\r\nS-1-5-21-1\r\nS-1-5-21-1"
                "ExecutablePath" in script -> "C:\\Program Files\\OpenCode\\opencode2.exe"
                "CreationDate" in script -> "639335881915854690"
                else -> error("Unexpected script: $script")
            }
        }
        assertEquals("win32:639335881915854690", identity.birth(pid))
        assertEquals("C:\\Program Files\\OpenCode\\opencode2.exe", identity.executable(pid))
        assertEquals(ProcessIdentity.Account(true, "$pid:win32:639335881915854690:S-1-5-21-1"), identity.account(pid))
        assertTrue(identity.scripts.all { "-Filter 'ProcessId = $pid'" in it })
    }

    @Test fun `missing Windows evidence never becomes an identity`() {
        val identity = Windows { "" }
        assertThrows(IllegalStateException::class.java) { identity.birth(pid) }
        assertThrows(IllegalStateException::class.java) { identity.executable(pid) }
        assertEquals(ProcessIdentity.Account(null), identity.account(pid))
    }

    @Test fun `only this process start is remembered and failures are retried`() {
        val other = pid + 1
        var reply = ""
        val identity = Windows { reply }
        assertThrows(IllegalStateException::class.java) { identity.birth(pid) }
        reply = "100"
        assertEquals("win32:100", identity.birth(pid))
        assertEquals("win32:100", identity.birth(other))
        reply = "200"
        assertEquals("win32:100", identity.birth(pid))
        assertEquals("win32:200", identity.birth(other))
        assertEquals(4, identity.scripts.size)
    }

    private class Shell(osName: String) : ProcessIdentity(osName) {
        fun run(script: String) = command("/bin/sh", "-c", script)
    }

    @Test fun `failed Windows probes report the underlying error`() {
        assumeTrue(!System.getProperty("os.name").startsWith("Windows"))
        val shell = Shell("Windows 11")
        val failure = assertThrows(IllegalStateException::class.java) { shell.run("echo 'cannot be   found' >&2; exit 1") }
        assertEquals("Process inspection failed: /bin/sh exited with code 1: cannot be found", failure.message)
        // More than a pipe buffer of diagnostics neither blocks the probe nor floods the log.
        val flood = assertThrows(IllegalStateException::class.java) { shell.run("head -c 300000 /dev/zero | tr '\\0' x >&2; exit 1") }
        assertTrue(flood.message!!.length < 600)
        // Get-NetTCPConnection exits 1 without diagnostics when nothing listens.
        assertEquals("", shell.run("exit 1"))
        assertEquals("ok", shell.run("echo warning >&2; echo ok"))
    }

    @Test fun `Unix probes keep treating exit 1 as no match`() {
        assumeTrue(!System.getProperty("os.name").startsWith("Windows"))
        assertEquals("", Shell("Linux").run("echo note >&2; exit 1"))
        assertThrows(IllegalStateException::class.java) { Shell("Linux").run("exit 2") }
    }

    @Test fun `real Windows PowerShell identifies this process`() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val identity = ProcessIdentity()
        val birth = identity.birth(pid)
        assertTrue(birth, birth.matches(Regex("win32:\\d+")))
        // .NET ticks count 100 ns units from year 1; Java reports the same start time in milliseconds.
        val started = (birth.removePrefix("win32:").toLong() - 621_355_968_000_000_000) / 10_000
        assertEquals(ProcessHandle.current().info().startInstant().get().toEpochMilli().toDouble(), started.toDouble(), 1.0)
        assertTrue(java.nio.file.Files.isSameFile(java.nio.file.Path.of(ProcessHandle.current().info().command().get()),
            java.nio.file.Path.of(identity.executable(pid))))
        val account = identity.account(pid)
        assertEquals(true, account.sameUser)
        assertTrue(account.identity!!.startsWith("$pid:$birth:S-1-"))
    }
}
