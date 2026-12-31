package varro.server

import org.junit.Assert.*
import org.junit.Test
import varro.server.ServerAccount.Kind
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ServerConnectionAdmissionTest {
    private val sameUser = ServerAccount(Kind.SAME_USER, "7:birth:501", 7, startedAt = 1)
    private val otherUser = ServerAccount(Kind.DIFFERENT_USER, "7:birth:502", 7, "502", 1)
    private val outsiders = listOf(otherUser, ServerAccount.UNKNOWN)

    private inner class Fixture(var account: ServerAccount, var consent: ConnectionConsent = ConnectionConsent.CANCEL) {
        var url = "http://127.0.0.1:4096"
        var time = 10_000L
        var running = true
        var registered: ServerAccount? = null
        var credentials = false
        var saved = emptyList<String>()
        var inspections = 0
        var inspect: () -> ServerAccount = { account }
        val asked = mutableListOf<ServerAccount>()
        var ask: (() -> Boolean) -> ConnectionConsent = { consent }
        val trusted = TrustedServers({ saved }, { saved = it })
        val admission = ServerConnectionAdmission({ url }, { inspections++; inspect() }, { running },
            { account, _, obsolete -> asked.add(account); ask(obsolete) }, { registered }, { credentials },
            trusted::has, trusted::remember, { time })

        /** What a new IDE session does. */
        fun reconnect() { admission.reset(); admission.admit() }
        fun isDisconnected() = assertEquals("OpenCode is not connected",
            assertThrows(IllegalStateException::class.java) { admission.verify(false) }.message)
        fun refuses(action: () -> Unit) = assertThrows(ConnectionNotApprovedException::class.java) { action() }
    }

    @Test fun `a server of the same user connects without a question`() {
        val fixture = Fixture(sameUser)
        fixture.isDisconnected()
        fixture.admission.admit()
        fixture.time += 60_000
        repeat(5) { fixture.admission.verify(false) }
        assertEquals("Requests must not inspect a running process again", 1, fixture.inspections)
        assertTrue(fixture.asked.isEmpty())
        assertFalse(fixture.admission.isExternal)
    }

    @Test fun `approval connects to a server of another or an unknown user`() {
        for (account in outsiders) {
            val fixture = Fixture(account, ConnectionConsent.CONNECT)
            fixture.admission.admit()
            assertEquals(listOf(account), fixture.asked)
            assertTrue("An approved server is never managed", fixture.admission.isExternal)
            fixture.admission.verify(true)
            fixture.time += 5_000
            fixture.admission.verify(false)
            assertEquals("Requests on the approved connection must not ask again", 1, fixture.asked.size)
            assertTrue("One approval is not remembered", fixture.saved.isEmpty())
            fixture.reconnect()
            assertEquals(2, fixture.asked.size)
        }
    }

    @Test fun `rejection blocks requests without asking again`() {
        for (account in outsiders) {
            val fixture = Fixture(account)
            fixture.refuses { fixture.admission.admit() }
            repeat(3) { fixture.refuses { fixture.admission.verify(it == 2) } }
            assertEquals(1, fixture.asked.size)
            assertFalse(fixture.admission.isExternal)
            assertTrue(fixture.saved.isEmpty())
            // A restart is a new question.
            fixture.consent = ConnectionConsent.CONNECT
            fixture.reconnect()
            assertEquals(2, fixture.asked.size)
        }
    }

    @Test fun `always connect survives server restarts until it is forgotten`() {
        for ((account, entry) in listOf(otherUser to "http://127.0.0.1:4096 account:502", ServerAccount.UNKNOWN to "http://127.0.0.1:4096 unknown")) {
            val fixture = Fixture(account, ConnectionConsent.TRUST)
            fixture.admission.admit()
            assertEquals(listOf(entry), fixture.saved)
            fixture.consent = ConnectionConsent.CANCEL
            if (account.pid != null) fixture.account = account.copy(identity = "8:later:502", pid = 8, startedAt = 2)
            fixture.reconnect()
            repeat(2) { fixture.admission.verify(true) }
            assertEquals(1, fixture.asked.size)
            assertTrue("Trust must not make the server managed", fixture.admission.isExternal)

            fixture.trusted.clear()
            fixture.admission.invalidateConsent()
            fixture.refuses { fixture.admission.verify(false) }
            assertEquals(2, fixture.asked.size)
        }
    }

    @Test fun `trust covers one owner at one address`() {
        val fixture = Fixture(otherUser, ConnectionConsent.TRUST)
        fixture.admission.admit()
        fixture.consent = ConnectionConsent.CANCEL
        for (other in listOf(otherUser.copy(identity = "9:birth:503", pid = 9, accountId = "503"), ServerAccount.UNKNOWN)) {
            fixture.account = other
            fixture.refuses { fixture.reconnect() }
        }
        fixture.account = otherUser
        fixture.url = "http://127.0.0.1:4097"
        fixture.refuses { fixture.reconnect() }
        assertEquals(4, fixture.asked.size)

        // Trust in an unknown owner does not cover one that turns out to be another user.
        val unknown = Fixture(ServerAccount.UNKNOWN, ConnectionConsent.TRUST)
        unknown.admission.admit()
        unknown.consent = ConnectionConsent.CANCEL
        unknown.account = otherUser
        unknown.refuses { unknown.admission.verify(true).also { unknown.admission.verify(true) } }
    }

    @Test fun `forgetting trust during a question approves that connection only`() {
        val fixture = Fixture(ServerAccount.UNKNOWN)
        fixture.ask = { fixture.trusted.clear(); fixture.admission.invalidateConsent(); ConnectionConsent.TRUST }
        fixture.admission.admit()
        assertTrue(fixture.saved.isEmpty())
        fixture.ask = { ConnectionConsent.CANCEL }
        fixture.refuses { fixture.admission.verify(false) }
        assertEquals(2, fixture.asked.size)
    }

    @Test fun `a lost connection to an unknown server is approved again but a folder switch is not`() {
        val fixture = Fixture(ServerAccount.UNKNOWN, ConnectionConsent.CONNECT)
        fixture.admission.admit()
        fixture.admission.verify(true)
        fixture.admission.expectStream()
        fixture.admission.verify(true)
        assertEquals(1, fixture.asked.size)
        fixture.admission.verify(true)
        assertEquals(2, fixture.asked.size)

        // The same process of a known user needs no second answer. A new one does.
        val known = Fixture(otherUser, ConnectionConsent.CONNECT)
        known.admission.admit()
        repeat(3) { known.admission.verify(true) }
        assertEquals(1, known.asked.size)
        known.account = otherUser.copy(identity = "8:later:502", pid = 8, startedAt = 2)
        known.admission.verify(true)
        assertEquals(2, known.asked.size)
    }

    @Test fun `a server that takes over the port needs approval before the next request`() {
        val fixture = Fixture(sameUser)
        fixture.admission.admit()
        fixture.running = false
        fixture.account = otherUser
        fixture.refuses { fixture.admission.verify(false) }
        assertEquals(listOf(otherUser), fixture.asked)
    }

    @Test fun `a server replaced during the question is not used`() {
        for (replacement in listOf(otherUser.copy(identity = "8:later:502", pid = 8), sameUser.copy(identity = "8:later:501"), ServerAccount.UNKNOWN)) {
            val fixture = Fixture(otherUser)
            fixture.ask = { fixture.account = replacement; ConnectionConsent.TRUST }
            fixture.refuses { fixture.admission.admit() }
            assertTrue(fixture.saved.isEmpty())
            fixture.refuses { fixture.admission.verify(false) }
        }
        // An owner that can be read by then settles the question.
        val recovered = Fixture(ServerAccount.UNKNOWN)
        recovered.ask = { recovered.account = sameUser; ConnectionConsent.CONNECT }
        recovered.admission.admit()
        assertFalse(recovered.admission.isExternal)
    }

    @Test fun `one failed inspection is retried before asking`() {
        val fixture = Fixture(sameUser)
        fixture.inspect = { if (fixture.inspections == 1) ServerAccount.UNKNOWN else sameUser }
        fixture.admission.admit()
        assertEquals(2, fixture.inspections)
        assertTrue(fixture.asked.isEmpty())
    }

    @Test fun `slow inspections and closed ports block requests but keep the approval`() {
        for (failure in listOf(ProcessInspectionTimeoutException(), ServerNotListeningException("closed"))) {
            val fixture = Fixture(otherUser, ConnectionConsent.CONNECT)
            fixture.admission.admit()
            fixture.time += 5_000
            fixture.inspect = { throw failure }
            repeat(2) { assertSame(failure, assertThrows(failure::class.java) { fixture.admission.verify(false) }) }
            fixture.inspect = { fixture.account }
            fixture.admission.verify(false)
            assertEquals(1, fixture.asked.size)
        }
        val first = Fixture(ServerAccount.UNKNOWN, ConnectionConsent.CONNECT).apply { inspect = { throw ProcessInspectionTimeoutException() } }
        assertThrows(ProcessInspectionTimeoutException::class.java) { first.admission.admit() }
        assertTrue(first.asked.isEmpty())
    }

    @Test fun `an owner lookup that times out is not an unknown owner`() {
        // It never uses or creates saved trust.
        val saved = Fixture(ServerAccount.TIMED_OUT, ConnectionConsent.TRUST).apply { saved = listOf("$url unknown") }
        saved.admission.admit()
        assertEquals(listOf(ServerAccount.TIMED_OUT), saved.asked)
        assertEquals(1, saved.saved.size)

        // Check again looks the owner up once more, and asks only if that does not settle it.
        val again = Fixture(ServerAccount.TIMED_OUT)
        again.ask = { if (again.asked.size == 2) again.account = sameUser; ConnectionConsent.CHECK_AGAIN }
        again.admission.admit()
        assertEquals(2, again.asked.size)
        assertFalse(again.admission.isExternal)

        // An owner that is found during the question is a new question.
        val found = Fixture(ServerAccount.TIMED_OUT)
        found.ask = { if (found.asked.size == 1) { found.account = otherUser; ConnectionConsent.CONNECT } else ConnectionConsent.CANCEL }
        found.refuses { found.admission.admit() }
        assertEquals(listOf(ServerAccount.TIMED_OUT, otherUser), found.asked)
    }

    @Test fun `a slow lookup does not question a connection that was verified before`() {
        for (account in listOf(sameUser, otherUser)) {
            val fixture = Fixture(account, ConnectionConsent.CONNECT)
            fixture.admission.admit()
            val asked = fixture.asked.size
            fixture.account = ServerAccount.TIMED_OUT
            fixture.running = false
            fixture.time += 5_000
            repeat(2) { assertThrows(ProcessInspectionTimeoutException::class.java) { fixture.admission.verify(false) } }
            fixture.account = account
            fixture.admission.verify(false)
            assertEquals(asked, fixture.asked.size)
        }
    }

    @Test fun `a new approval covers the first event stream after an earlier connection was refused`() {
        val fixture = Fixture(ServerAccount.UNKNOWN, ConnectionConsent.CONNECT)
        fixture.admission.admit()
        fixture.admission.verify(true)
        fixture.consent = ConnectionConsent.CANCEL
        fixture.refuses { fixture.admission.verify(true) }
        fixture.consent = ConnectionConsent.CONNECT
        fixture.admission.admit()
        fixture.admission.verify(true)
        assertEquals(3, fixture.asked.size)
        fixture.admission.verify(true)
        assertEquals(4, fixture.asked.size)
    }

    @Test fun `Varro's own servers connect without a question`() {
        val lease = Fixture(ServerAccount.UNKNOWN).apply { registered = sameUser }
        lease.admission.admit()
        lease.admission.verify(true)
        lease.admission.verify(true)
        assertEquals("A matched lease needs no account lookup", 0, lease.inspections)

        for (slow in listOf(false, true)) {
            val credentials = Fixture(ServerAccount.UNKNOWN).apply { credentials = true }
            if (slow) credentials.inspect = { throw ProcessInspectionTimeoutException() }
            credentials.admission.admit()
            repeat(2) { credentials.admission.verify(true) }
            assertTrue(credentials.asked.isEmpty())
            assertFalse(credentials.admission.isExternal)
        }
        // Saved credentials do not hide a server that is known to belong to someone else.
        val foreign = Fixture(otherUser).apply { credentials = true }
        foreign.refuses { foreign.admission.admit() }

        val launched = Fixture(otherUser)
        launched.admission.admitLaunched(null)
        launched.admission.verify(true)
        launched.admission.verify(false)
        assertEquals(0, launched.inspections)
    }

    @Test fun `concurrent requests wait for one answer`() {
        val fixture = Fixture(ServerAccount.UNKNOWN)
        val opened = CountDownLatch(1)
        val answer = CompletableFuture<ConnectionConsent>()
        fixture.ask = { opened.countDown(); answer.get(5, TimeUnit.SECONDS) }
        val first = CompletableFuture.runAsync { fixture.admission.admit() }
        assertTrue(opened.await(5, TimeUnit.SECONDS))
        val others = List(3) { CompletableFuture.runAsync { if (it == 0) fixture.admission.admit() else fixture.admission.verify(false) } }
        Thread.sleep(150)
        assertTrue(others.none { it.isDone })
        answer.complete(ConnectionConsent.CONNECT)
        (others + first).forEach { it.get(5, TimeUnit.SECONDS) }
        assertEquals(1, fixture.asked.size)
    }

    @Test fun `an answer after the connection was reset is ignored`() {
        val fixture = Fixture(ServerAccount.UNKNOWN)
        fixture.ask = { obsolete ->
            assertFalse(obsolete())
            fixture.admission.reset()
            assertTrue(obsolete())
            ConnectionConsent.TRUST
        }
        assertThrows(IllegalStateException::class.java) { fixture.admission.admit() }
        assertTrue(fixture.saved.isEmpty())
        fixture.isDisconnected()
    }

    private class Processes(var pids: () -> Set<Long>, var value: Account) : ProcessIdentity() {
        var lookups = 0
        var start: Long? = 1
        override fun listeners(port: Int) = pids()
        override fun startedAt(pid: Long) = start
        override fun account(pid: Long) = value.also { lookups++ }
    }

    @Test fun `inspection never guesses an owner`() {
        val other = ProcessIdentity.Account(false, "7:win32:1:S-1-5-21-2")
        val processes = Processes({ setOf(7) }, other)
        val inspector = ServerAccountInspector(processes) { false }
        val account = inspector.inspect(4096)
        assertEquals(ServerAccount(Kind.DIFFERENT_USER, "7:win32:1:S-1-5-21-2", 7, "S-1-5-21-2", 1), account)
        assertSame(account, inspector.inspect(4096, account))
        assertEquals("The same process is not looked up twice", 1, processes.lookups)
        processes.start = 2
        assertNotSame(account, inspector.inspect(4096, account))

        processes.value = ProcessIdentity.Account(true, "7:win32:1:S-1-5-21-1")
        assertEquals(Kind.SAME_USER, inspector.inspect(4096).kind)
        for (missing in listOf(ProcessIdentity.Account(null), ProcessIdentity.Account(true))) {
            processes.value = missing
            assertEquals(ServerAccount.UNKNOWN, inspector.inspect(4096))
        }
        processes.value = ProcessIdentity.Account(null, timedOut = true)
        assertEquals(ServerAccount.TIMED_OUT, inspector.inspect(4096))
        val slow = object : ProcessIdentity("Linux") {
            override fun alive(pid: Long) = true
            override fun birth(pid: Long) = "linux:boot:1"
            override fun command(vararg arguments: String): String = throw ProcessInspectionTimeoutException()
        }
        assertTrue(slow.account(7).timedOut)
        for (pids in listOf<() -> Set<Long>>({ setOf(7, 8) }, { emptySet() }, { error("lsof failed") })) {
            processes.pids = pids
            assertEquals(ServerAccount.UNKNOWN, inspector.inspect(4096))
        }
        // Another user's listener is invisible on macOS and Linux, so only a refused connection means a closed port.
        processes.pids = { emptySet() }
        assertThrows(ServerNotListeningException::class.java) { ServerAccountInspector(processes) { true }.inspect(4096) }
        processes.pids = { throw ProcessInspectionTimeoutException() }
        assertThrows(ProcessInspectionTimeoutException::class.java) { inspector.inspect(4096) }
    }

    @Test fun `a real listener of this user is recognized and a closed port is not a server`() {
        val port = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use {
            assertEquals(Kind.SAME_USER, ServerAccountInspector().inspect(it.localPort).kind)
            it.localPort
        }
        assertThrows(ServerNotListeningException::class.java) { ServerAccountInspector().inspect(port) }
    }
}
