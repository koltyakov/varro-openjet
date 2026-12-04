package varro.server

import com.google.gson.JsonObject
import varro.protocol.*

internal data class SessionPlacement(val directory: String, val project: String?, val subpath: String?) {
    val checkout: String get() {
        val base = directory.replace('\\', '/')
        val suffix = subpath?.replace('\\', '/')?.trim('/')?.takeIf(String::isNotBlank) ?: return base
        if (!base.endsWith("/$suffix", ignoreCase = base.startsWith("//") || base.getOrNull(1) == ':')) return base
        val root = base.dropLast(suffix.length + 1)
        return when { root.isEmpty() -> "/"; root.endsWith(':') -> "$root/"; else -> root }
    }

    companion object {
        val copied = Regex("""^(msg_[^_]+)_(\d+)$""")
        fun parse(value: JsonObject?): SessionPlacement? =
            value.obj("location").text("directory")?.let { SessionPlacement(it, value.text("projectID"), value.str("subpath")) }

        fun beforeMove(records: List<JsonObject>, at: Long): SessionPlacement? {
            if (records.size >= 100 && (records.last().obj("time").long("created") ?: Long.MAX_VALUE) >= at) return null
            return parse(records.lastOrNull { it.str("type") == "location-switched" && (it.obj("time").long("created") ?: 0) >= at }.obj("previous"))
        }

        /** Newest first. A fork's copied moves belong to its source rather than its later work. */
        fun locate(records: List<JsonObject>, latest: SessionPlacement?, source: SessionPlacement?): Map<String, SessionPlacement?> {
            val moves = records.filter { it.str("type") == "location-switched" }
            fun isCopy(message: JsonObject?) = copied.matches(message.str("id").orEmpty())
            var current = parse(moves.firstOrNull()?.takeUnless(::isCopy)) ?: latest
            var index = 0
            var inCopy = false
            return buildMap {
                for (message in records) {
                    if (!inCopy && isCopy(message)) {
                        inCopy = true
                        current = source ?: parse(moves.getOrNull(index)) ?: current
                    }
                    message.text("id")?.let { put(it, current) }
                    if (message.str("type") == "location-switched") {
                        val older = moves.getOrNull(++index)?.takeIf { isCopy(it) == isCopy(message) }
                        current = parse(message.obj("previous")) ?: parse(older)
                    }
                }
            }
        }
    }
}
