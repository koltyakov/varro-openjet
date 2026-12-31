package varro.host

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import varro.host.quota.elements
import varro.protocol.*
import varro.server.OpenCodeResponse
import varro.server.RequestOptions

/**
 * Picks the model for short text tasks: explicit configuration, the newest small model of the
 * chat's own provider, then of a connected OpenAI or Claude subscription, then the chat model.
 * An explicit model is never replaced, because that could send the text to another provider.
 *
 * Port of `resolveTextModel` in `src/extension/helper-model-selection.ts`. The permission judge
 * uses [ChatReviewerModel].
 */
internal class TextModelSelection(
    private val request: (String, String, JsonElement?, RequestOptions) -> OpenCodeResponse,
    private val isOpenAIPro: (directory: String?) -> Boolean = { false },
) {
    /**
     * @param reasoning `none` for titles, `low` for longer text.
     * @param configured the task's own setting, when it has one.
     */
    fun resolve(chatModel: JsonObject?, reasoning: String, options: RequestOptions, configured: String? = null): JsonObject? {
        fun read(path: String) = try { request("GET", path, null, options).data.asObjectOrNull() }
            catch (_: Exception) { options.checkCancelled(); null }
        val explicit = configuredModel(configured) ?: configuredModel(read("/config").str("small_model"))
        if (explicit?.has("variant") == true) return explicit

        val catalog = read("/config/providers")
        fun reduced(model: JsonObject) = route(model.str("providerID")!!, model.str("modelID")!!,
            findModel(catalog, model)?.let { ChatReviewerModel.reducedVariant(it, reasoning) })
        if (explicit != null) return reduced(explicit)

        // Providers without a known small model are skipped.
        for (providerID in listOfNotNull(chatModel.str("providerID"), "openai", "claude-agent").distinct()) {
            newestSmallModel(catalog, providerID, options)?.let { return reduced(it) }
        }
        // A loaded catalog without the chat model means that the provider was disconnected.
        if (chatModel == null || catalog.arr("providers") != null && findModel(catalog, chatModel) == null) return null
        return reduced(chatModel)
    }

    private class SmallModel(val route: JsonObject, val version: List<Int>, val released: String, val fast: Boolean)

    private fun newestSmallModel(catalog: JsonObject?, providerID: String, options: RequestOptions): JsonObject? {
        val family = FAMILIES[providerID] ?: return null
        val candidates = models(catalog, providerID).mapNotNull { (key, model) ->
            if (model.bool("enabled") == false || model.text("status")?.trim().equals("deprecated", true)) return@mapNotNull null
            val id = model.text("id")?.trim() ?: key
            val name = model.text("name")?.trim().orEmpty()
            val words = "$id $name".lowercase().split(Regex("[^a-z0-9]+"))
            if (family !in words || "pro" in words) return@mapNotNull null
            // The name can be customised, so it only counts when the ID does not name the family.
            if (isSpecialised(if (id.contains(family, true)) id else name, family)) return@mapNotNull null
            SmallModel(route(providerID, id), version(id) ?: version(name) ?: listOf(Int.MAX_VALUE),
                RELEASE_DATE.find(model.str("release_date").orEmpty())?.value.orEmpty(),
                "fast" in words || model.obj("options").str("serviceTier") == "priority")
        }.sortedWith { left, right -> compareVersions(right, left).takeIf { it != 0 } ?: right.released.compareTo(left.released) }

        val standard = candidates.firstOrNull { !it.fast }
        val fast = candidates.firstOrNull { it.fast }
        // Fast costs more of the plan's allowance, and speed is no reason to use an older model.
        if (fast != null && (standard == null || compareVersions(fast, standard) >= 0)) {
            options.checkCancelled()
            if (runCatching { isOpenAIPro(options.directory) }.getOrDefault(false)) return fast.route
        }
        return standard?.route
    }

    companion object {
        /** The small model used with each subscription. */
        private val FAMILIES = mapOf("claude-agent" to "haiku", "openai" to "luna", "github-copilot" to "haiku")
        private val GENERAL_WORDS = setOf("gpt", "claude", "fast", "latest", "preview")
        private val VERSION = Regex("""\b(?:gpt|haiku|claude)[-\s]v?(\d{1,2}(?:[.-]\d{1,2}\b)*)(?!\d)""", RegexOption.IGNORE_CASE)
        private val RELEASE_DATE = Regex("""^\d{4}(?:-\d\d){0,2}""")
        private const val MAX_FIELD_LENGTH = 4_096

        /** The model of the chat a request came from. Null when that chat has none yet. */
        fun parseRequestChatModel(body: JsonElement?): JsonObject? {
            val value = body.asObjectOrNull()?.get("chatModel")?.takeUnless { it.isJsonNull } ?: return null
            val model = value.asObjectOrNull()
            fun field(name: String) = model?.get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                ?.asString?.takeIf { it.length <= MAX_FIELD_LENGTH }
            val providerID = field("providerID")
            val modelID = field("modelID")
            val variant = field("variant")
            require(!providerID.isNullOrEmpty() && !modelID.isNullOrEmpty() && (variant != null || model?.has("variant") != true)) {
                "Invalid chat model"
            }
            return route(providerID, modelID, variant)
        }

        private fun route(providerID: String, modelID: String, variant: String? = null) =
            Json.obj("providerID" to providerID, "modelID" to modelID).apply {
                if (!variant.isNullOrEmpty()) addProperty("variant", variant)
            }

        private fun configuredModel(value: String?): JsonObject? = ChatReviewerModel.route(value)?.apply {
            value!!.split('#').getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { addProperty("variant", it) }
        }

        private fun models(catalog: JsonObject?, providerID: String): List<Pair<String, JsonObject>> =
            catalog.elements("providers").mapNotNull { it.asObjectOrNull() }.firstOrNull { it.str("id")?.trim() == providerID }
                .obj("models")?.entrySet().orEmpty().mapNotNull { (key, value) -> value.asObjectOrNull()?.let { key to it } }

        private fun findModel(catalog: JsonObject?, selected: JsonObject): JsonObject? {
            val id = selected.str("modelID")
            val models = models(catalog, selected.str("providerID").orEmpty())
            return (models.firstOrNull { it.first == id } ?: models.firstOrNull { it.second.str("id")?.trim() == id })?.second
        }

        /** True for a qualifier other than a version, date or speed, such as `gpt-6-luna-healthcare`. */
        private fun isSpecialised(label: String, family: String): Boolean = label.lowercase().split(Regex("[^a-z0-9]+")).any {
            it.isNotEmpty() && it != family && it !in GENERAL_WORDS && !Regex("v?\\d+[km]?").matches(it)
        }

        /** Null for an alias like `haiku`, which follows the newest version. */
        private fun version(value: String): List<Int>? =
            VERSION.find(value)?.groupValues?.get(1)?.split('.', '-')?.map(String::toInt)

        private fun compareVersions(left: SmallModel, right: SmallModel): Int {
            for (index in 0 until maxOf(left.version.size, right.version.size)) {
                val order = (left.version.getOrNull(index) ?: 0).compareTo(right.version.getOrNull(index) ?: 0)
                if (order != 0) return order
            }
            return 0
        }
    }
}
