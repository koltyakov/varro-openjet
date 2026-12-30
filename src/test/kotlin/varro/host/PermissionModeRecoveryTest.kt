package varro.host

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.str
import varro.store.JsonJournal
import varro.store.PermissionModeFallbacks
import varro.store.VarroStore

class PermissionModeRecoveryTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `failed recoveries back off and a new connection retries at once`() {
        val pending = mutableSetOf<String>()
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val attempts = mutableListOf<String>()
        var ready = true
        var fail = true
        val recovery = PermissionModeRecovery({ pending.toSet() }, { ready }, { id ->
            attempts += id
            if (fail) error("offline") else pending.remove(id)
        }) { delay, task -> scheduled += delay to task }
        fun next(): Long = scheduled.removeAt(0).let { (delay, task) -> task(); delay }

        recovery.connected(); recovery.failed()
        assertTrue("Nothing is pending", scheduled.isEmpty())

        pending += "one"
        recovery.failed(); recovery.failed()
        assertEquals("One run at a time", 1, scheduled.size)
        assertEquals(listOf(5_000L, 10_000L, 20_000L), List(3) { next() })
        repeat(5) { next() }
        assertEquals(PermissionModeRecovery.MAX_MS, scheduled.single().first)

        // The server went away: wait for the next connection instead of polling.
        ready = false
        attempts.clear()
        next()
        assertTrue(attempts.isEmpty()); assertTrue(scheduled.isEmpty())
        ready = true
        pending += "two"
        fail = false
        recovery.connected()
        assertEquals(0L, next())
        assertEquals(listOf("one", "two"), attempts)
        assertTrue(pending.isEmpty()); assertTrue(scheduled.isEmpty())

        // A reconnect replaces the long wait of an earlier failure.
        pending += "three"
        recovery.failed(); recovery.connected()
        attempts.clear()
        assertEquals(5_000L, next())
        assertTrue(attempts.isEmpty())
        assertEquals(0L, next())
        assertEquals(listOf("three"), attempts)
    }

    @Test fun `an unconfirmed mode survives a restart as default`() {
        val journal = JsonJournal(temporary.root.toPath().resolve("modes.json"))
        PermissionModeFallbacks(journal).stage("ses_one")
        val store = VarroStore().apply { permissionModeFallbacks = PermissionModeFallbacks(journal) }
        store.updateSessionPermissionMode("ses_one", com.google.gson.JsonPrimitive("full"))
        store.updateSessionPermissionMode("ses_two", com.google.gson.JsonPrimitive("auto"))
        assertEquals("default", store.sessionPermissionModes.str("ses_one"))
        assertEquals("full", store.confirmedPermissionMode("ses_one"))
        assertEquals("auto", store.sessionPermissionModes.str("ses_two"))
        store.settlePermissionModeFallback("ses_one")
        assertEquals("full", store.sessionPermissionModes.str("ses_one"))
        assertTrue(PermissionModeFallbacks(journal).pending().isEmpty())

        val broken = temporary.newFile("broken.json").toPath()
        java.nio.file.Files.writeString(broken, "not json")
        assertTrue(PermissionModeFallbacks(JsonJournal(broken)).pending().isEmpty())
    }
}
