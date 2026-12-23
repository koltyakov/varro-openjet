package varro.host

import java.util.PriorityQueue
import java.util.concurrent.CancellationException

/** Bounded fuzzy ranking over project VFS entries, including extensionless files and path matches. */
internal class FileSearch<T>(query: String, limit: Int, private val cancelled: () -> Boolean = { false }) {
    private val query = query.trim().replace('\\', '/').lowercase()
    private val limit = limit.coerceIn(1, 100)
    private data class Match<T>(val value: T, val path: String, val score: Double)
    private val order = compareByDescending<Match<T>> { it.score }.thenBy { it.path }
    private val matches = PriorityQueue(order.reversed())

    fun offer(value: T, relativePath: String) {
        if (cancelled()) throw CancellationException("File search superseded")
        val path = relativePath.replace('\\', '/')
        val lower = path.lowercase()
        // A filename match outranks the same tier of path match; scattered letters rank last.
        val pathScore = score(lower, query)
        if (pathScore == 0.0) return
        matches.add(Match(value, path, maxOf(pathScore, score(lower.substringAfterLast('/'), query) + 1)))
        if (matches.size > limit) matches.poll()
    }

    fun results(): List<T> = matches.sortedWith(order).map { it.value }

    companion object {
        /**
         * Port of upstream's `scoreCompletionMatch`; both arguments are lowercase. Exact, prefix,
         * contiguous and in-order matches score in that order, and `0` means no match. Within a tier,
         * short candidates, early matches and tightly grouped letters win.
         */
        fun score(candidate: String, query: String): Double {
            if (query.isEmpty() || query.length > candidate.length) return 0.0
            if (candidate == query) return 8.0
            val start = candidate.indexOf(query)
            if (start == 0) return 6 + 1.0 / candidate.length
            if (start > 0) return 4 + 1.0 / (candidate.length + start * 4)
            if (query.length == 1) return 0.0
            val first = candidate.indexOf(query[0])
            if (first < 0) return 0.0
            var last = first
            for (index in 1 until query.length) {
                last = candidate.indexOf(query[index], last + 1)
                if (last < 0) return 0.0
            }
            val gaps = last - first + 1 - query.length
            return 2 + 1.0 / (candidate.length + first * 4 + gaps * 8)
        }
    }
}
