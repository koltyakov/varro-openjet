package varro.host

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Orders everything that reads a session and then updates it. Shared across views and writers. */
class SessionLocks {
    private class Entry {
        val lock = ReentrantLock(true)
        var users = 0
    }
    // Entries are released after the last waiter.
    private val entries = ConcurrentHashMap<String, Entry>()
    private fun retain(id: String): Entry = entries.compute(id) { _, current ->
        (current ?: Entry()).apply { users++ }
    }!!
    private fun release(id: String) {
        entries.computeIfPresent(id) { _, entry -> if (--entry.users == 0) null else entry }
    }

    fun <T> write(id: String, action: () -> T): T {
        val entry = retain(id)
        try { return entry.lock.withLock(action) } finally { release(id) }
    }

    fun isBusy(id: String): Boolean = entries.containsKey(id)

    /** Runs [action] only when no write is in progress, including one on this thread. */
    fun ifIdle(id: String, action: () -> Unit) {
        val entry = retain(id)
        try {
            if (entry.lock.isHeldByCurrentThread || !entry.lock.tryLock()) return
            try { action() } finally { entry.lock.unlock() }
        } finally { release(id) }
    }
}
