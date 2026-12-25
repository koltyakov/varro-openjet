package varro.host

import org.junit.Assert.*
import org.junit.Test

/** User approvals and denials of a session, which OpenCode resolves by the last matching rule. */
class SessionApprovalRulesTest {
    private fun bash(action: String, pattern: String) = PermissionRule("bash", pattern, action)
    private val allow = bash("allow", "npm test *")
    private fun missing(vararg rules: PermissionRule) =
        NativePermissionRules.missingAllowPatterns(rules.toList(), "bash", listOf("npm test *"))
    private fun approve(own: List<PermissionRule>, pattern: String) =
        NativePermissionRules.approvalRules(own, own, "bash", listOf(pattern))

    @Test fun `an approval is repeated only when a later ask can override it`() {
        assertTrue(missing(allow).isEmpty())
        for (later in listOf(PermissionRule("edit", "*", "ask"), bash("ask", "git push *"), PermissionRule("*", "*", "allow"),
            bash("deny", "npm test --publish *"))) assertTrue(missing(allow, later).isEmpty())
        for (later in listOf(PermissionRule("*", "*", "ask"), bash("ask", "*"), bash("ask", "npm test *"), bash("ask", "npm test --watch *"))) {
            assertEquals(listOf("npm test *"), missing(allow, later))
            assertTrue(missing(allow, later, allow).isEmpty())
        }
        assertEquals(listOf("git status *"),
            NativePermissionRules.missingAllowPatterns(listOf(allow), "bash", listOf("npm test *", "git status *")))
        assertEquals(listOf("npm test *"), NativePermissionRules.missingAllowPatterns(listOf(allow), "edit", listOf("npm test *")))
    }

    @Test fun `a broader approval keeps the narrower denials it reaches`() {
        val secret = bash("deny", "npm run multi secret *")
        assertEquals(listOf(bash("allow", "npm run multi *"), secret), approve(listOf(secret), "npm run multi *"))
        // A leading wildcard can match any command.
        assertEquals(listOf(bash("allow", "npm run *"), bash("deny", "* secret *")), approve(listOf(bash("deny", "* secret *")), "npm run *"))
        for (unrelated in listOf(bash("deny", "git push *"), PermissionRule("edit", "*", "deny")))
            assertEquals(listOf(bash("allow", "npm run *")), approve(listOf(unrelated), "npm run *"))
    }

    @Test fun `an approval does not bring back a denial that a later rule replaced`() {
        assertEquals(listOf(bash("allow", "npm run test *")),
            approve(listOf(bash("deny", "npm *"), bash("ask", "npm run *")), "npm run test *"))
        assertEquals(listOf(bash("allow", "npm run test *")),
            approve(listOf(bash("deny", "npm run *"), bash("ask", "npm run t?st *")), "npm run test *"))
        assertEquals(listOf(bash("allow", "npm run *"), bash("deny", "npm run db *"), bash("allow", "npm run db status *"), bash("allow", "npm run db seed *")),
            approve(listOf(bash("deny", "npm run db *"), bash("allow", "npm run db status *"), bash("ask", "npm run db seed *")), "npm run *"))
    }

    @Test fun `a mode change keeps denials in force with their exceptions`() {
        val everything = PermissionRule("*", "*", "deny")
        assertEquals(listOf(bash("deny", "git push *"), everything), NativePermissionRules.denials(listOf(
            bash("allow", "npm *"), bash("deny", "git push *"), bash("ask", "curl *"), everything)))
        assertTrue(NativePermissionRules.denials(listOf(bash("deny", "npm run a *"), bash("allow", "npm run *"))).isEmpty())
        assertTrue(NativePermissionRules.denials(listOf(bash("deny", "npm run *"), bash("ask", "npm run *"))).isEmpty())
        val exception = listOf(bash("deny", "npm run *"), bash("allow", "npm run test *"))
        assertEquals(exception, NativePermissionRules.denials(exception))
    }

    @Test fun `server approvals override a denial that any approved pattern reaches`() {
        val denials = listOf(bash("deny", "git push *"), bash("allow", "git push origin *"))
        assertTrue(NativePermissionRules.overridesDenial(denials, "bash", listOf("npm *", "git *")))
        assertTrue(NativePermissionRules.overridesDenial(denials, "bash", listOf("git push origin *")))
        assertFalse(NativePermissionRules.overridesDenial(denials, "bash", listOf("git status *")))
        assertFalse(NativePermissionRules.overridesDenial(denials, "edit", listOf("*")))
    }

    @Test fun `unrecorded agent rules are separated by their content`() {
        val build = listOf(PermissionRule("*", "*", "allow"), PermissionRule("edit", "*", "deny"))
        val plan = build + bash("deny", "*")
        val own = listOf(PermissionRule("edit", "*", "deny"))
        assertEquals(own, NativePermissionRules.withoutAgentRules(build + own, listOf(build, plan)))
        assertEquals(own, NativePermissionRules.withoutAgentRules(plan + own, listOf(build, plan)))
        assertEquals(own, NativePermissionRules.withoutAgentRules(plan + build + own, listOf(plan, build)))
        val push = listOf(bash("deny", "git push *"))
        assertEquals(push, NativePermissionRules.withoutAgentRules(build + push, listOf(build + bash("ask", "curl *"))))
        assertEquals(build, NativePermissionRules.withoutAgentRules(build, emptyList()))
        assertEquals(build, NativePermissionRules.withoutAgentRules(build, listOf(emptyList())))
    }
}
