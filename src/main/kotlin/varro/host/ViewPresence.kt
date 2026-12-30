package varro.host

import java.util.concurrent.atomic.AtomicLong

/**
 * Tells whether a page is still the one that the user saw when it sent a message. Messages wait in
 * a queue, and the view can be hidden or reloaded before they run.
 */
internal class ViewPresence(private val isOnScreen: () -> Boolean) {
    private val absences = AtomicLong()

    /** The view was hidden, or its page was replaced. Call before anything that belongs to it is released. */
    fun left() { absences.incrementAndGet() }

    /** Take this when a message arrives. The result turns false for good once the view has left. */
    fun current(): () -> Boolean {
        val arrived = absences.get()
        return { absences.get() == arrived && isOnScreen() }
    }
}
