package varro.host.quota

import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.host.ProviderQuotaBackend
import varro.protocol.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ClaudeQuotaCoordinatorTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var home: Path
    private val start = 1_800_000_000_000L
    @Volatile private var now = start
    @Volatile private var polls = 0
    @Volatile private var reply: () -> QuotaResponse = { usage(20, 30) }
    private val http = QuotaHttp { polls++; reply() }
    private lateinit var shared: ClaudeQuotaCoordinator

    @Before fun setUp() {
        home = temporary.newFolder().toPath()
        shared = ClaudeQuotaCoordinator { now }
    }

    private fun signIn(token: String, account: String? = null) {
        Files.createDirectories(home.resolve(".claude"))
        Files.writeString(home.resolve(".claude/.credentials.json"),
            """{"claudeAiOauth":{"accessToken":"$token","subscriptionType":"max","rateLimitTier":"default_claude_max_5x"}}""")
        Files.writeString(home.resolve(".claude.json"), Json.stringify(Json.obj("projects" to Json.obj("/work" to Json.obj("history" to listOf("x")))).apply {
            account?.let { add("oauthAccount", Json.obj("accountUuid" to it, "organizationUuid" to "private-org")) }
        }))
    }
    private fun response(json: String, code: Int = 200) = QuotaResponse(code, json.toByteArray())
    private fun usage(fiveHour: Int, weekly: Int) = response("""{
        "five_hour":{"utilization":$fiveHour,"resets_at":"${Instant.ofEpochMilli(now + HOUR)}"},
        "seven_day":{"utilization":$weekly,"resets_at":"${Instant.ofEpochMilli(now + 72 * HOUR)}"}}""")
    private fun credentials(environment: Map<String, String> = emptyMap()) = QuotaCredentials(home, environment) { null }

    /** Each backend stands for another project window with no memory of earlier polls. */
    private fun window(environment: Map<String, String> = emptyMap(), timeout: Long = 12_000, onUpdate: (JsonObject) -> Unit = {}) =
        ProviderQuotaBackend(credentials(environment), { _, _, _, _ ->
            Json.obj("providers" to listOf(Json.obj("id" to "claude-agent", "models" to JsonObject())))
        }, http, onUpdate, clock = { now }, apiVersion = { 2 }, lookupTimeoutMs = timeout, claudeQuotas = shared)
    private fun fetch(model: String? = "opus") = window().use { it.get("claude-agent", model, "/work") }
    private fun ids(status: JsonObject) = status.elements("windows").map { it.asObjectOrNull().str("id") }
    private fun used(status: JsonObject) = status.elements("windows").map { it.asObjectOrNull().int("percent") }

    @Test fun `active sessions poll Claude every five minutes across projects and models`() {
        signIn("token-a", "account-a")
        window().use { first -> window().use { second ->
            repeat(10) {
                assertEquals("opus", first.get("claude-agent", "opus", "/one").str("modelID"))
                assertEquals("sonnet", second.get("claude-agent", "sonnet", "/two").str("modelID"))
                assertNull(second.get("claude-agent", null, "/two").str("modelID"))
                now += 30_000
            }
            assertEquals(1, polls)
            val next = second.get("claude-agent", "sonnet", "/two")
            assertEquals(2, polls)
            assertEquals(now, next.long("checkedAt"))
            assertEquals("Max 5x", next.str("planName"))
            assertFalse(next.has("stale"))
        } }
    }

    @Test fun `a limit reset is polled at once and a past reset does not cause rapid polling`() {
        signIn("token-a", "account-a")
        val resetsAt = now + 90_000
        reply = { response("""{"five_hour":{"utilization":95,"resets_at":"${Instant.ofEpochMilli(resetsAt)}"}}""") }
        window().use { backend ->
            backend.get("claude-agent", "opus", null)
            now = resetsAt - 1
            backend.get("claude-agent", "opus", null)
            assertEquals(1, polls)
            now = resetsAt
            backend.get("claude-agent", "opus", null)
            assertEquals(2, polls)
            now += 4 * 60_000
            backend.get("claude-agent", "opus", null)
            assertEquals(2, polls)
        }
    }

    @Test fun `rate limits keep the last quotas for a day and drop each one as it resets`() {
        signIn("token-a")
        assertFalse(fetch().has("stale"))
        reply = { response("{}", 429) }
        now = start + 30 * 60_000
        val stale = fetch()
        assertEquals("available", stale.str("status"))
        assertEquals(true, stale.bool("stale"))
        assertEquals(start, stale.long("checkedAt"))
        assertEquals(now + 60_000, stale.long("retryAt"))
        assertTrue(stale.str("note")!!.startsWith("Showing the last successful quota snapshot"))
        assertEquals("Max 5x", stale.str("planName"))
        assertEquals(listOf("five_hour", "seven_day"), ids(stale))

        now = start + HOUR
        assertEquals(listOf("seven_day"), ids(fetch()))
        // The second refusal waits two minutes, for every window and model.
        assertEquals(now + 120_000, fetch("sonnet").long("retryAt"))
        assertEquals(3, polls)
        now = start + 24 * HOUR - 1
        assertEquals(true, fetch().bool("stale"))
        now = start + 24 * HOUR
        assertEquals("error", fetch().str("status"))
    }

    @Test fun `quotas survive a renewed token and expose no credentials or account`() {
        signIn("token-a", "account-a")
        val updates = mutableListOf<JsonObject>()
        window(onUpdate = updates::add).use { backend ->
            backend.get("claude-agent", "opus", null)
            // The old token expires first, then its replacement is rate-limited immediately.
            reply = { response("{}", 401) }
            now += 10 * 60_000
            val expired = backend.get("claude-agent", "opus", null)
            assertEquals(listOf(20, 30), used(expired))
            assertEquals(true, expired.bool("stale"))
            assertTrue(expired.str("note")!!.contains("claude auth login"))
            assertEquals(now + 300_000, expired.long("retryAt"))

            signIn("token-b", "account-a")
            reply = { response("{}", 429) }
            val renewed = backend.get("claude-agent", "opus", null)
            assertEquals(3, polls)
            assertEquals(listOf(20, 30), used(renewed))
            assertEquals(start, renewed.long("checkedAt"))

            reply = { usage(40, 50) }
            now += 60_000
            val fresh = backend.get("claude-agent", "opus", null)
            assertEquals(listOf(40, 50), used(fresh))
            assertFalse(fresh.has("stale"))
        }
        assertEquals(4, updates.size)
        for (secret in listOf("token-", "account-a", "private-org")) assertFalse(updates.toString().contains(secret))
    }

    @Test fun `another account or signing out never shows the previous quotas`() {
        signIn("token-a", "account-a")
        window().use { backend ->
            backend.get("claude-agent", "opus", null)
            reply = { response("{}", 429) }
            for ((token, account) in listOf("token-b" to "account-b", "token-c" to null)) {
                signIn(token, account)
                val status = backend.get("claude-agent", "opus", null)
                assertEquals("error", status.str("status"))
                assertFalse(status.has("windows"))
            }
            Files.delete(home.resolve(".claude/.credentials.json"))
            val signedOut = backend.get("claude-agent", "opus", null)
            assertEquals("unsupported", signedOut.str("status"))
            assertFalse(signedOut.has("windows"))
            assertEquals(3, polls)
        }
    }

    @Test fun `quotas are not filed under an account that changed during the poll`() {
        signIn("token-a", "account-a")
        reply = { signIn("token-b", "account-b"); usage(20, 30) }
        fetch()
        reply = { response("{}", 429) }
        for (account in listOf("account-a", "account-b")) {
            signIn("later-$account", account)
            assertEquals(account, "error", fetch().str("status"))
        }
    }

    @Test fun `a lookup that times out returns the last quotas while its poll is stuck`() {
        signIn("token-a", "account-a")
        fetch()
        now += 10 * 60_000
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        reply = {
            entered.countDown()
            // A transport that ignores cancellation until its response arrives.
            while (release.count > 0) try { release.await() } catch (_: InterruptedException) { }
            usage(40, 50)
        }
        window(timeout = 200).use { backend ->
            try {
                val status = backend.get("claude-agent", "opus", null)
                assertTrue(entered.await(1, TimeUnit.SECONDS))
                assertEquals(true, status.bool("stale"))
                assertEquals(listOf(20, 30), used(status))
                assertEquals("opus", status.str("modelID"))
                assertEquals("Max 5x", status.str("planName"))
                assertEquals(now + 15_000, status.long("retryAt"))
            } finally { release.countDown() }
        }
    }

    @Test fun `fresh statusline limits completed from retained quotas stay marked stale`() {
        signIn("token-a", "account-a")
        fetch()
        reply = { response("{}", 429) }
        now += 10 * 60_000
        val statusline = home.resolve(".onwatch/data/anthropic-statusline.json")
        Files.createDirectories(statusline.parent)
        Files.writeString(statusline, """{"rate_limits":{"five_hour":{"used_percentage":25}}}""")
        Files.setLastModifiedTime(statusline, FileTime.fromMillis(now))
        val status = fetch()
        assertEquals(listOf("five_hour", "seven_day"), ids(status))
        assertEquals(listOf(25, 30), used(status))
        assertEquals(true, status.bool("stale"))
        assertEquals(start, status.long("checkedAt"))
        assertEquals(now + 60_000, status.long("retryAt"))
    }

    @Test fun `saved resets are kept with retained quotas and marked with their own check time`() {
        signIn("token-a", "account-a")
        reply = { response("""{"seven_day":{"utilization":30},"cedar_ember":{"eligible":true,"grants":[{"type":"weekly","resets_left":2,"ends_at":null}]}}""") }
        assertFalse(fetch().obj("usageLimitResets")!!.has("stale"))
        reply = { response("{}", 503) }
        now += HOUR
        val resets = fetch().obj("usageLimitResets")
        assertEquals(2, resets.int("availableCount"))
        assertEquals(start, resets.long("checkedAt"))
        assertEquals(true, resets.bool("stale"))
    }

    @Test fun `the account comes from Claude Code's file and never applies to an explicit token`() {
        signIn("token-a", "account-a")
        assertEquals("""["account-a","private-org"]""", credentials().claudeAccountId())
        assertNull(credentials(mapOf("CLAUDE_CODE_OAUTH_TOKEN" to "other")).claudeAccountId())
        // Project history makes this file larger than any credential file.
        Files.writeString(home.resolve(".claude.json"),
            """{"history":"${"x".repeat(3 * 1024 * 1024)}","oauthAccount":{"accountUuid":"account-a"}}""")
        assertEquals("""["account-a",""]""", credentials().claudeAccountId())
        for (contents in listOf("not JSON", "[]", "{}", """{"oauthAccount":null}""", """{"oauthAccount":{"accountUuid":7}}""")) {
            Files.writeString(home.resolve(".claude.json"), contents)
            assertNull(contents, credentials().claudeAccountId())
        }
        Files.delete(home.resolve(".claude.json"))
        assertNull(credentials().claudeAccountId())

        signIn("token-a", "account-a")
        fetch()
        reply = { response("{}", 429) }
        window(mapOf("CLAUDE_CODE_OAUTH_TOKEN" to "other")).use {
            assertEquals("error", it.get("claude-agent", "opus", null).str("status"))
        }
    }

    private companion object { const val HOUR = 3_600_000L }
}
