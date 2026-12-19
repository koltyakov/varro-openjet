package varro.store

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.util.messages.Topic
import varro.protocol.Json
import varro.protocol.asObjectOrNull
import kotlin.math.ceil

/**
 * Monotonic read timestamps per conversation, shared by every project window of this IDE like
 * upstream's profile-wide read state. A chat shown in several windows, such as a worktree group,
 * clears its unread marker and suppresses its completion alert everywhere once it is read.
 */
@Service(Service.Level.APP)
@State(name = "VarroOpenJetSessionReads", storages = [Storage("varro-openjet-session-reads.xml", roamingType = RoamingType.DISABLED)])
class SessionReadStore : PersistentStateComponent<SessionReadStore.StoreState> {
    class StoreState {
        @JvmField var reads: String = "{}"
    }

    fun interface Listener {
        fun readsChanged(changes: Map<String, Long>)
    }

    private var state = StoreState()
    private var known: MutableMap<String, Long> = linkedMapOf()

    override fun getState(): StoreState = synchronized(this) {
        state.reads = Json.stringify(toJson(known))
        state
    }

    override fun loadState(state: StoreState) = synchronized(this) {
        this.state = state
        known = parse(Json.parseOrNull(state.reads)).toMutableMap()
        prune()
    }

    @Synchronized fun list(): Map<String, Long> = LinkedHashMap(known)

    @Synchronized fun seenAt(id: String): Long? = known[id]

    /** Records reads newer than the stored ones and announces only those. */
    fun merge(reads: Map<String, Long>): Map<String, Long> {
        val changes = synchronized(this) {
            val changes = linkedMapOf<String, Long>()
            for ((id, seenAt) in reads) {
                if (!isSessionId(id) || seenAt < 0 || (known[id] ?: -1) >= seenAt) continue
                known.remove(id)
                known[id] = seenAt
                changes[id] = seenAt
            }
            if (changes.isNotEmpty()) prune()
            changes
        }
        if (changes.isNotEmpty()) publish(changes)
        return changes
    }

    /** Bounded: a pruned chat falls back to the project's own read marker. */
    private fun prune() {
        if (known.size <= MAX_ENTRIES) return
        known.entries.sortedBy { it.value }.take(known.size - MAX_ENTRIES).map { it.key }.forEach(known::remove)
    }

    private fun publish(changes: Map<String, Long>) {
        val app = ApplicationManager.getApplication() ?: return
        if (!app.isDisposed) app.messageBus.syncPublisher(TOPIC).readsChanged(changes)
    }

    companion object {
        const val MAX_ENTRIES = 8192
        val TOPIC = Topic.create("Varro session reads changed", Listener::class.java)
        private val SESSION_ID = Regex("^[A-Za-z0-9_-]{1,512}$")

        fun getInstance(): SessionReadStore = service()

        fun isSessionId(id: String) = SESSION_ID.matches(id)

        /** A finite, non-negative millisecond time. Fractions round up, never marking less than was read. */
        fun timestamp(value: JsonElement?): Long? {
            val primitive = value?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive?.takeIf { it.isNumber } ?: return null
            val number = primitive.asDouble
            if (!number.isFinite() || number < 0 || number > Long.MAX_VALUE.toDouble()) return null
            return ceil(number).toLong()
        }

        /** Drops malformed entries instead of rejecting the whole record. */
        fun parse(value: JsonElement?): Map<String, Long> {
            val reads = linkedMapOf<String, Long>()
            for ((id, seenAt) in value.asObjectOrNull()?.entrySet().orEmpty()) {
                if (isSessionId(id)) timestamp(seenAt)?.let { reads[id] = it }
            }
            return reads
        }

        fun toJson(reads: Map<String, Long>): JsonObject = JsonObject().apply { reads.forEach { (id, seenAt) -> addProperty(id, seenAt) } }
    }
}
