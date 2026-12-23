package varro.server

import java.util.concurrent.atomic.AtomicLong

/**
 * Orders session reads against confirmed writes in this IDE process. The transport takes a value
 * before sending a request and keeps it with the response. Session timestamps cannot do this:
 * OpenCode V2 does not advance `updated` for metadata writes.
 */
object ReadOrder {
    private val last = AtomicLong()
    fun next(): Long = last.incrementAndGet()
}
