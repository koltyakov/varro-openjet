package varro.server

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Orders only prompt admission and interrupt. Port of upstream `prompt-admissions.ts`.
 *
 * A Stop reaches the server after every admission already on the wire, and it withholds
 * sends that were still being prepared when it arrived. History refreshes and synchronous
 * `/wait` requests never hold an interrupt behind completion of the turn.
 */
internal class PromptAdmissions {
    private class Stop {
        val reservations = mutableSetOf<Reservation>()
        var result: CompletableFuture<Any?>? = null
        var whole = false
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var sequence = 0L
    private val stopped = mutableMapOf<String, Long>()
    private val stopping = mutableMapOf<String, Stop>()
    private val posting = mutableMapOf<String, Int>()

    /** The point a send started from. A Stop received later withholds it. */
    fun capture(): Long = lock.withLock { sequence }

    /** Waits for pending Stops, then runs [post] unless one of them followed [started]. */
    fun <T> admit(id: String, started: Long, checkCancelled: () -> Unit = {}, post: () -> T): T {
        lock.withLock {
            while (isStopping(id)) { checkCancelled(); await() }
            if (started < (stopped[id] ?: 0)) throw StoppedBeforeAdmissionException()
            posting.merge(id, 1, Int::plus)
        }
        try { return post() }
        finally {
            lock.withLock {
                posting.computeIfPresent(id) { _, count -> (count - 1).takeIf { it > 0 } }
                changed.signalAll()
            }
        }
    }

    /** Rejects a send that a Stop already withheld, before any of its side effects run. */
    fun check(id: String, started: Long, checkCancelled: () -> Unit = {}) = admit(id, started, checkCancelled) {}

    /**
     * Holds later sends as soon as a Stop is received. Earlier sends are withheld only once
     * [Reservation.run] starts, after the requesting view passed the workspace checks. A request
     * cancelled before then stops holding sends.
     */
    fun reserveStop(id: String, isCancelled: () -> Boolean = { false }): Reservation = lock.withLock {
        Reservation(id, ++sequence, isCancelled)
    }

    inner class Reservation internal constructor(
        private val id: String,
        private val cutoff: Long,
        private val isCancelled: () -> Boolean,
    ) : AutoCloseable {
        private val stop = stopping.getOrPut(id, ::Stop).also { it.reservations.add(this) }
        private var dispatched = false
        internal fun isAbandoned() = !dispatched && isCancelled()

        /** A holding Stop must follow a weaker interrupt, even when that interrupt failed. */
        fun <T> run(checkCancelled: () -> Unit = {}, whole: Boolean = false, interrupt: () -> T): T {
            try {
                checkCancelled()
                var owner = false
                var previous: CompletableFuture<Any?>? = null
                val result = lock.withLock {
                    // A cancelled reservation can already have been dropped by a waiting send.
                    stop.reservations.add(this)
                    stopping.putIfAbsent(id, stop)
                    dispatched = true
                    stopped[id] = maxOf(cutoff, stopped[id] ?: 0)
                    stop.result?.takeIf { stop.whole || !whole } ?: CompletableFuture<Any?>().also {
                        previous = stop.result
                        stop.result = it
                        stop.whole = whole
                        owner = true
                    }
                }
                if (owner) try {
                    previous?.handle { _, _ -> Unit }?.get()
                    lock.withLock { while (id in posting) { checkCancelled(); await() } }
                    checkCancelled()
                    result.complete(interrupt())
                } catch (failure: Throwable) {
                    result.completeExceptionally(failure)
                }
                @Suppress("UNCHECKED_CAST")
                return try { result.get() as T }
                catch (failure: java.util.concurrent.ExecutionException) { throw failure.cause ?: failure }
            } finally { close() }
        }

        override fun close() = lock.withLock {
            stop.reservations.remove(this)
            if (stop.reservations.isEmpty() && stopping[id] === stop) stopping.remove(id)
            changed.signalAll()
        }
    }

    private fun isStopping(id: String): Boolean {
        val stop = stopping[id] ?: return false
        stop.reservations.removeIf(Reservation::isAbandoned)
        if (stop.reservations.isNotEmpty()) return true
        stopping.remove(id)
        return false
    }

    /** Bounded, because cancellation is polled rather than signalled. */
    private fun await() { changed.await(50, TimeUnit.MILLISECONDS) }
}

/** A Stop arrived before the prompt reached OpenCode. The message is upstream's `STOPPED_BEFORE_ADMISSION`. */
internal class StoppedBeforeAdmissionException : IllegalStateException(MESSAGE) {
    companion object { const val MESSAGE = "Stopped before sending." }
}

/**
 * Never reached OpenCode. Another turn ran since its message ID was made, so it needs a new one. The view
 * recognizes the message, which is upstream's `HELD_BEFORE_ADMISSION`, and sends again under a new ID.
 */
internal class HeldBeforeAdmissionException : IllegalStateException(MESSAGE) {
    companion object { const val MESSAGE = "Another response finished first. Send the message again." }
}
