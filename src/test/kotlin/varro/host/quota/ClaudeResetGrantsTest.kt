package varro.host.quota

import org.junit.Assert.*
import org.junit.Test
import varro.protocol.*

class ClaudeResetGrantsTest {
    private val now = java.time.Instant.parse("2026-12-10T12:00:00Z").toEpochMilli()
    private fun grant(type: String = "full", remaining: Int = 1) = Json.obj("type" to type,
        "resets_left" to remaining, "ends_at" to "2027-01-01T00:00:00Z")
    @Test fun `counts eligible unpaused current grants and preserves reset types`() {
        val grants = listOf(grant(), grant("full").apply { addProperty("gives_back_weekly", true) },
            grant("weekly"), grant("session"), grant().apply { addProperty("paused", true) },
            grant().apply { addProperty("starts_at", "2027-01-01T00:00:00Z") },
            grant().apply { addProperty("ends_at", "2026-01-01T00:00:00Z") }, grant(remaining = 0))
        val result = claudeResetGrants(Json.obj("cedar_ember" to Json.obj("eligible" to true, "grants" to grants)), now)!!
        assertEquals(4, result.int("availableCount"))
        assertEquals(listOf("Full reset", "Fable reset", "Weekly reset", "5-hour reset"),
            result.arr("credits")!!.map { it.asObjectOrNull().str("title") })
    }
    @Test fun `caps details preserves missing and null expirations and rejects overflow`() {
        val grants = listOf(grant(remaining = 40), grant().apply { remove("ends_at") }, grant().apply { add("ends_at", com.google.gson.JsonNull.INSTANCE) })
        val payload = Json.obj("cedar_ember" to Json.obj("eligible" to true, "grants" to grants))
        val result = claudeResetGrants(payload, now)!!
        assertEquals(42, result.int("availableCount"))
        assertEquals(32, result.arr("credits")!!.size())
        assertNull(claudeResetGrants(Json.obj("cedar_ember" to Json.obj("eligible" to false, "grants" to grants)), now))
        assertNull(claudeResetGrants(Json.obj("cedar_ember" to Json.obj("eligible" to true, "grants" to listOf(
            grant().apply { addProperty("resets_left", 9_007_199_254_740_991L) }, grant()))), now))
    }
}
