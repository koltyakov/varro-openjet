package varro.host

import com.intellij.openapi.diagnostic.logger

/**
 * Retries the safe default rules of sessions whose permission mode could not be confirmed.
 *
 * Port of the fallback recovery of `sidebar-provider.ts`.
 */
internal class PermissionModeRecovery(
    private val pending: () -> Set<String>,
    private val isReady: () -> Boolean,
    private val recover: (String) -> Unit,
    private val schedule: (delayMs: Long, task: () -> Unit) -> Unit,
) {
    private val log = logger<PermissionModeRecovery>()
    private var delayMs = INITIAL_MS
    /** Only the newest scheduled run counts, so a reconnect replaces a long wait. */
    private var run = 0
    private var isWaiting = false

    /** A save failed. Waits first, because the server is likely still unavailable. */
    @Synchronized fun failed() { if (!isWaiting && pending().isNotEmpty()) plan(delayMs) }

    @Synchronized fun connected() {
        delayMs = INITIAL_MS
        if (pending().isNotEmpty()) plan(0)
    }

    private fun plan(delay: Long) {
        val current = ++run
        isWaiting = true
        schedule(delay) { attempt(current) }
    }

    private fun attempt(current: Int) {
        synchronized(this) { if (current != run) return }
        // Without a server the next connection starts the recovery again.
        if (isReady()) for (id in pending()) try { recover(id) } catch (failure: Exception) {
            log.warn("Could not restore safe permission rules for $id", failure)
        }
        synchronized(this) {
            if (current != run) return
            isWaiting = false
            if (pending().isEmpty()) delayMs = INITIAL_MS
            else if (isReady()) {
                delayMs = minOf(delayMs * 2, MAX_MS)
                plan(delayMs)
            }
        }
    }

    companion object {
        const val INITIAL_MS = 5_000L
        const val MAX_MS = 5 * 60_000L
    }
}
