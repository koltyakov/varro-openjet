package varro.host

import com.google.gson.JsonObject
import varro.protocol.*

/** Decision-only permission providers cannot generate a free-form process review. */
internal object ChatReviewerModel {
    fun route(value: String?): JsonObject? {
        val provider = value?.trim()?.substringBefore('/', "").orEmpty()
        val model = value?.trim()?.substringAfter('/', "")?.substringBefore('#').orEmpty()
        return if (provider.isEmpty() || model.isEmpty()) null else Json.obj("providerID" to provider, "modelID" to model)
    }

    fun fromCatalog(config: JsonObject?, owning: JsonObject?, isPro: () -> Boolean): JsonObject? {
        var fast: JsonObject? = null
        var standard: JsonObject? = null
        var copilot: JsonObject? = null
        var fallback: JsonObject? = null
        for (item in config.arr("providers") ?: return null) {
            val provider = item.asObjectOrNull()
            val providerID = provider.text("id") ?: continue
            for ((key, value) in provider.obj("models")?.entrySet().orEmpty()) {
                val model = value.asObjectOrNull() ?: continue
                val id = model.text("id") ?: key
                val route = Json.obj("providerID" to providerID, "modelID" to id)
                if (providerID == owning.str("providerID") && owning.str("modelID") in listOf(key, id)) {
                    fallback = owning!!.deepCopy().apply {
                        remove("variant")
                        reducedVariant(model, "low")?.let { addProperty("variant", it) }
                    }
                }
                val words = listOf(id, model.str("name"), model.str("family")).filterNotNull()
                    .joinToString(" ").lowercase().split(Regex("[^a-z0-9]+"))
                if ("gpt" !in words || "luna" !in words || model.str("status") == "deprecated") continue
                val priority = "fast" in words || model.obj("options").str("serviceTier") == "priority"
                when {
                    providerID == "openai" && priority && fast == null -> fast = route
                    providerID == "openai" && !priority && "pro" !in words && standard == null -> standard = route
                    providerID == "github-copilot" && "pro" !in words && copilot == null -> copilot = route
                }
            }
        }
        return if (fast != null && runCatching(isPro).getOrDefault(false)) fast else standard ?: copilot ?: fallback
    }

    /** The variant with [preferred] reasoning, `low` or `none`, and otherwise the other of the two. */
    fun reducedVariant(model: JsonObject, preferred: String): String? {
        val entries = model.obj("variants")?.entrySet() ?: return null
        var low: String? = null
        var none: String? = null
        for ((name, value) in entries) {
            val normalized = name.lowercase().replace(Regex("[-_]+"), " ").trim()
            val config = value.asObjectOrNull()
            val effort = listOf(config, config.obj("options")).firstNotNullOfOrNull {
                it.text("reasoningEffort") ?: it.text("reasoning_effort")
            }?.lowercase()
            if (low == null && (Regex("\\b(minimal|low|light|fast)\\b").containsMatchIn(normalized) || effort == "low")) low = name
            if (none == null && (normalized in setOf("none", "off", "disabled", "no thinking", "no reasoning") ||
                    effort in setOf("none", "off", "disabled"))) none = name
        }
        return if (preferred == "low") low ?: none else none ?: low
    }
}
