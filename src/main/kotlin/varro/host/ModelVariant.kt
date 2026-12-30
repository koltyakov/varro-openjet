package varro.host

import com.google.gson.JsonObject
import varro.protocol.str

object ModelVariant {
    /** Must match `src/shared/model-variant.ts`: apps compare variants of the same shared entries. */
    fun normalize(modelId: String?, variant: String?): String? = when {
        variant == "default" -> null
        modelId == "gpt-5.5" && variant == "minimal" -> "low"
        else -> variant?.takeIf(String::isNotEmpty)
    }

    fun same(modelId: String?, first: JsonObject?, second: JsonObject?) =
        normalize(modelId, first.str("variant")) == normalize(modelId, second.str("variant"))
}
