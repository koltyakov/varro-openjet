package varro.host

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import varro.protocol.*
import varro.server.SessionPlacement

/** Native usage without assistant messages has no prompt count or duration. Only completed compactions record a model. */
internal object AuxiliaryUsage {
    private val sources = setOf("generate", "title", "compaction", "unrecorded")
    /** Live events never identify a model. An [archived] compaction keeps the one it was matched to. */
    fun validate(info: JsonObject, archived: Boolean = false): JsonObject {
        val source = info.str("source")
        require(source in sources) { "Unsupported auxiliary usage source" }
        require(source == "unrecorded" || info.obj("time").num("created")?.let { it.isFinite() && it >= 0 && it == it.toLong().toDouble() } == true) { "Malformed auxiliary usage timestamp" }
        val tokens = info.obj("tokens")
        require(listOf(tokens.num("input"), tokens.num("output"), tokens.num("reasoning"), tokens.obj("cache").num("read"), tokens.obj("cache").num("write")).all {
            it != null && it.isFinite() && it >= 0
        }) { "Malformed auxiliary token usage" }
        val identified = archived && source == "compaction" && info.text("providerID") != null && info.text("modelID") != null
        return info.deepCopy().apply {
            remove("parentID"); remove("model")
            if (!identified) { remove("variant"); addProperty("providerID", "unknown"); addProperty("modelID", "unknown") }
            obj("time")?.remove("completed")
        }
    }

    /** The source of auxiliary usage without a recorded model. Null for assistants and attributed compactions. */
    fun unattributedSource(info: JsonObject): String? = info.str("source")?.takeUnless {
        it == "compaction" && (info.str("providerID") != "unknown" || info.str("modelID") != "unknown")
    }

    /** Usage of a completed V2 compaction message, or null when its record cannot identify a model. */
    fun compaction(message: JsonObject): JsonObject? {
        val model = message.obj("model")
        val provider = model.text("providerID") ?: return null
        val modelID = model.text("id") ?: model.text("modelID") ?: return null
        // Forks copy their parent's summaries without their usage.
        if (message.text("id")?.let(SessionPlacement.copied::matches) != false) return null
        val tokens = message.obj("tokens")?.deepCopy()?.apply { remove("total") } ?: return null
        val info = runCatching { validate(Json.obj("id" to message.get("id"), "source" to "compaction", "tokens" to tokens,
            "cost" to message.get("cost"), "time" to Json.obj("created" to message.obj("time")?.get("created")))) }.getOrNull() ?: return null
        if (buckets(info).all { it == 0.0 }) return null
        return info.apply {
            addProperty("providerID", provider); addProperty("modelID", modelID)
            model.text("variant")?.let { addProperty("variant", it) }
        }
    }

    private fun buckets(info: JsonObject): List<Double> = info.obj("tokens").let { tokens ->
        listOf(tokens.num("input"), tokens.num("output"), tokens.num("reasoning"), tokens.obj("cache").num("read"), tokens.obj("cache").num("write")).map { it ?: 0.0 }
    }

    /** Completed compactions of one session. Each identifies at most one usage record. */
    class Compactions {
        private val pending = linkedMapOf<List<Double>, ArrayDeque<JsonObject>>()
        fun add(info: JsonObject) { pending.getOrPut(buckets(info)) { ArrayDeque() }.addLast(info) }

        /** Keeps the event's date, cost and request, and adds the model of a message with the same token counts. */
        fun attribute(event: JsonObject): JsonObject {
            if (event.str("source") != "compaction") return event
            val match = pending[buckets(event)]?.removeLastOrNull() ?: return event
            return event.deepCopy().apply { for (key in listOf("providerID", "modelID", "variant")) match.get(key)?.let { add(key, it) } }
        }

        /** Default V2 servers keep only counters, which already include these summaries. */
        fun recover(remaining: Remainder, consume: (JsonObject) -> Unit) =
            pending.values.forEach { matches -> matches.forEach { info -> remaining.take(info)?.let(consume) } }
    }

    class Remainder(tokens: JsonObject, private val nativeCost: Double? = null) {
        private val remaining = UsageReport.Total().apply { add("", Json.obj("tokens" to tokens)) }
        private var cost = nativeCost ?: 0.0
        private var records = 0
        fun subtract(info: JsonObject) {
            val used = UsageReport.Total().apply { add("", info) }
            remaining.input -= used.input; remaining.output -= used.output; remaining.reasoning -= used.reasoning
            remaining.cacheRead -= used.cacheRead; remaining.cacheWrite -= used.cacheWrite
            cost -= info.num("cost")?.takeIf { it.isFinite() && it >= 0 } ?: 0.0
            records++
        }
        /** Subtracts [info] only if every token count fits. A cost that does not fit becomes unknown. */
        fun take(info: JsonObject): JsonObject? {
            val used = UsageReport.Total().apply { add("", info) }
            if (used.input > remaining.input.coerceAtLeast(0) || used.output > remaining.output.coerceAtLeast(0) || used.reasoning > remaining.reasoning.coerceAtLeast(0) ||
                used.cacheRead > remaining.cacheRead.coerceAtLeast(0) || used.cacheWrite > remaining.cacheWrite.coerceAtLeast(0)) return null
            val available = cost.coerceAtLeast(0.0) + Math.ulp(1.0) * (nativeCost ?: 0.0) * (records + 1)
            if ((info.num("cost") ?: 0.0) > available) info.add("cost", com.google.gson.JsonNull.INSTANCE)
            subtract(info)
            return info
        }
        fun info(): JsonObject? {
            val tokens = Json.obj("input" to remaining.input.coerceAtLeast(0), "output" to remaining.output.coerceAtLeast(0),
                "reasoning" to remaining.reasoning.coerceAtLeast(0), "cache" to Json.obj("read" to remaining.cacheRead.coerceAtLeast(0), "write" to remaining.cacheWrite.coerceAtLeast(0)))
            val total = UsageReport.Total().apply { add("", Json.obj("tokens" to tokens)) }.total
            val residualCost = cost.takeIf { it > Math.ulp(1.0) * (nativeCost ?: 0.0) * maxOf(1, records) } ?: 0.0
            if (total <= 0 && residualCost <= 0) return null
            return validate(Json.obj("id" to "native-total-residual", "source" to "unrecorded", "tokens" to tokens, "time" to Json.obj())).apply {
                if (nativeCost != null) addProperty("cost", residualCost)
            }
        }
    }

    fun log(value: JsonElement?, sessionID: String): List<JsonObject> {
        require(value?.isJsonPrimitive == true && value.asJsonPrimitive.isString) { "Invalid auxiliary usage log" }
        val seen = mutableSetOf<String>()
        var synced = false
        val usage = mutableListOf<JsonObject>()
        for (frame in value.asString.replace("\r\n", "\n").split("\n\n")) {
            val text = frame.lines().filter { it.startsWith("data:") }.joinToString("\n") { it.removePrefix("data:").trimStart() }
            if (text.isEmpty()) continue
            val event = Json.parse(text).asObjectOrNull() ?: error("Invalid auxiliary log frame")
            require(!synced) { "Unexpected frame after auxiliary log sync" }
            if (event.str("type") == "log.synced") {
                require(event.str("aggregateID") == sessionID) { "Auxiliary usage log session mismatch" }
                synced = true
            } else if (event.str("type") == "session.usage.recorded") {
                val data = event.obj("data") ?: error("Invalid auxiliary usage record")
                val id = event.text("id") ?: error("Missing auxiliary usage ID")
                require(data.str("sessionID") == sessionID && event.obj("durable").str("aggregateID") == sessionID && data.str("source") != "unrecorded") { "Auxiliary usage session mismatch" }
                val info = validate(data.deepCopy().apply { addProperty("id", id); add("time", Json.obj("created" to event.get("created"))) })
                if (seen.add(id)) usage.add(info)
                require(seen.size <= 100_000) { "Auxiliary usage exceeds record limit" }
            }
        }
        require(synced) { "Incomplete auxiliary usage log" }
        return usage
    }
}
