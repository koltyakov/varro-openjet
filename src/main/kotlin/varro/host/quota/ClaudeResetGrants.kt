package varro.host.quota

import com.google.gson.JsonObject
import varro.protocol.*
import java.time.Instant

/** Saved grants are display-only. OpenJet never redeems them. */
internal fun claudeResetGrants(payload: JsonObject, now: Long): JsonObject? {
    val program = payload.obj("cedar_ember")
    if (program.bool("eligible") != true) return null
    val grants = program.arr("grants") ?: return null
    var count = 0L
    val credits = mutableListOf<JsonObject>()
    fun instant(value: String?) = runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()
    for (value in grants) {
        val grant = value.asObjectOrNull() ?: continue
        if (grant.bool("paused") == true) continue
        val remaining = grant.num("resets_left")?.takeIf { it.isFinite() && it % 1 == 0.0 && it in 1.0..9_007_199_254_740_991.0 }?.toLong() ?: continue
        if (grant.has("starts_at") && !grant.get("starts_at").isJsonNull &&
            instant(grant.str("starts_at"))?.let { it <= now } != true) continue
        val expires = if (!grant.has("ends_at") || grant.get("ends_at").isJsonNull) null
            else instant(grant.str("ends_at"))?.takeIf { it > now } ?: continue
        count += remaining
        if (count > 9_007_199_254_740_991L) return null
        if (!grant.has("ends_at")) continue
        val title = if (grant.bool("gives_back_weekly") == true) "Fable reset" else when (grant.str("type")) {
            "full" -> "Full reset"
            "weekly" -> "Weekly reset"
            "session" -> "5-hour reset"
            else -> grant.text("label") ?: "Usage limit reset"
        }
        repeat(minOf(remaining, (32 - credits.size).toLong()).toInt()) {
            credits.add(Json.obj("title" to title, "expiresAt" to expires))
        }
    }
    return if (count > 0) Json.obj("availableCount" to count, "credits" to credits) else null
}
