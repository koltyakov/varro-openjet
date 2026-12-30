package varro.host

import com.google.gson.JsonObject

/** Remembers confirmed size failures across revisions, with the compact result when the whole summary is on hold. */
internal class SessionSummaryCooldowns(private val now: () -> Long = System::currentTimeMillis) {
    class Entry(val until: Long, val summary: JsonObject?)

    private val entries = linkedMapOf<String, Entry>()

    @Synchronized fun get(key: String): Entry? {
        val entry = entries[key] ?: return null
        if (entry.until > now()) return entry
        entries.remove(key)
        return null
    }

    @Synchronized fun remember(key: String, summary: JsonObject? = null) {
        entries.remove(key)
        entries[key] = Entry(now() + LIMIT_COOLDOWN_MS, summary)
        if (entries.size > 200) entries.remove(entries.keys.first())
    }

    companion object {
        /** Matches SESSION_SUMMARY_LIMIT_COOLDOWN_MS in the shared protocol. */
        const val LIMIT_COOLDOWN_MS = 5 * 60_000L
    }
}
