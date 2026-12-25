package varro.host

import org.junit.Assert.*
import org.junit.Test
import varro.protocol.*

class SessionPermissionRulesTest {
    private val auto = SessionPermissionRules.forMode("auto")
    private val full = SessionPermissionRules.forMode("full")
    private val fallback = SessionPermissionRules.FALLBACK
    private val allow = PermissionRule("bash", "npm test *", "allow")
    private val deny = PermissionRule("bash", "git push *", "deny")
    private val denyAll = PermissionRule("*", "*", "deny")
    private val agent = listOf(PermissionRule("*", "*", "allow"), PermissionRule("edit", "*", "deny"))

    private fun split(rules: List<PermissionRule>?, mode: String? = null, start: Pair<String, Int>? = null) =
        SessionPermissionRules.split(Json.obj("id" to "session-1").apply {
            rules?.let { add("permission", it.toJson()) }
            add("metadata", Json.obj("varro" to Json.obj().apply {
                mode?.let { addProperty("permissionMode", it) }
                start?.let { add("permissionRulesStart", Json.obj("sessionID" to it.first, "index" to it.second)) }
            }))
        })

    @Test fun `every rule is the user's own when Varro installed nothing`() {
        assertEquals(SessionPermissionRules.Layers(0, null, emptyList(), true), split(null))
        assertEquals(SessionPermissionRules.Layers(0, null, listOf(allow, deny), true), split(listOf(allow, deny)))
    }

    @Test fun `the last mode rules count because V1 keeps those of earlier modes`() {
        for ((rules, mode, own) in listOf(
            Triple(auto + allow + full + deny, "full", deny),
            Triple(full + auto + allow, "auto", allow),
            Triple(auto + fallback + deny, "default", deny),
            // V2 returns bash in place of shell.
            Triple(auto.map { if (it.permission == "shell") it.copy(permission = "bash") else it } + allow, "auto", allow),
        )) {
            val layers = split(rules)
            assertEquals(mode, layers.mode)
            assertEquals(listOf(own), layers.own)
        }
    }

    @Test fun `similar rules with another action are not mode rules`() {
        val rules = listOf(auto.first().copy(action = "allow")) + auto.drop(1)
        assertEquals(0, split(rules).start)
        assertNull(split(rules).mode)
        assertEquals(rules, split(rules).own)
    }

    @Test fun `a recorded boundary separates agent rules from the user's own`() {
        val layers = split(auto + agent + deny, "default", "session-1" to auto.size + agent.size)
        assertEquals(SessionPermissionRules.Layers(auto.size + agent.size, null, listOf(deny), true), layers)
        for (start in listOf("fork-source" to 1, "session-1" to 3, "session-1" to -1)) {
            val ignored = split(listOf(allow, deny), start = start)
            assertEquals(0, ignored.start)
            assertEquals(listOf(allow, deny), ignored.own)
        }
        // These rules look like the fallback, but a boundary excludes them.
        val own = split(fallback, start = "session-1" to 0)
        assertNull(own.mode)
        assertEquals(fallback, own.own)
    }

    @Test fun `agent rules without a boundary are not claimed as the user's own`() {
        assertEquals(SessionPermissionRules.Layers(auto.size, "auto", listOf(denyAll), true), split(auto + denyAll, "auto"))
        assertFalse(split(auto + agent, "default").exact)
        assertFalse(split(agent).exact)
    }

    @Test fun `malformed rules are dropped and the last rule of a scope keeps its latest position`() {
        assertEquals(listOf(allow), SessionPermissionRules.read(Json.array(listOf(allow.toJson(), null,
            deny.copy(action = "maybe").toJson(), Json.obj("action" to "ask")))))
        assertTrue(SessionPermissionRules.read(Json.obj("bash" to "allow")).isEmpty())
        val ask = allow.copy(action = "ask")
        assertEquals(listOf(deny, ask), SessionPermissionRules.mergeLatest(listOf(allow, deny, ask)))
    }
}
