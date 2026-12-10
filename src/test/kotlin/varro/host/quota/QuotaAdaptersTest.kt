package varro.host.quota

import varro.protocol.*
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class QuotaAdaptersTest {
    @Test fun `Zai distinguishes invalid quotas authentication and reset-credit outages from confirmed zero`() {
        val creds = QuotaCredentials(temporary.newFolder().toPath(), emptyMap())
        val auth = Json.obj("zai" to Json.obj("type" to "api", "key" to "fixture"))
        val provider = Json.obj("id" to "zai")
        val good = """{"code":200,"data":{"limits":[{"type":"TOKENS_LIMIT","usage":100,"percentage":25}]}}"""
        for (quota in listOf("{}", """{"code":500}""", """{"code":200,"data":{"limits":[]}}""", """{"code":403}""")) {
            val adapter = QuotaAdapters(QuotaHttp { QuotaResponse(200, quota.toByteArray()) }, creds, null)
            val failure = assertThrows(Exception::class.java) { adapter.poll(provider, auth, "model", now) }
            if (quota.contains("403")) assertEquals(403, (failure as QuotaFailure).code)
        }
        for (scenario in listOf("http-denied", "payload-denied", "http-error", "malformed", "zero", "credits")) {
            val adapter = QuotaAdapters(QuotaHttp {
                if (it.url.contains("quota/limit")) QuotaResponse(200, good.toByteArray()) else when (scenario) {
                    "http-denied" -> QuotaResponse(401, "{}".toByteArray())
                    "payload-denied" -> QuotaResponse(200, """{"code":403}""".toByteArray())
                    "http-error" -> QuotaResponse(503, "{}".toByteArray())
                    "malformed" -> QuotaResponse(200, """{"code":200,"data":{"weekResets":[{"available":"yes"}],"fiveHourResets":[]}}""".toByteArray())
                    "zero" -> QuotaResponse(200, """{"code":200,"data":{"weekResets":[],"fiveHourResets":[]}}""".toByteArray())
                    else -> QuotaResponse(200, """{"code":200,"data":{"weekResets":[{"available":true,"expireTime":1800086400000}],"fiveHourResets":[]}}""".toByteArray())
                }
            }, creds, null)
            val result = adapter.poll(provider, auth, "model", now)!!
            assertEquals("available", result.str("status"))
            assertEquals(scenario, scenario in listOf("http-error", "malformed"), result.bool("usageLimitResetsUnavailable") == true)
            assertEquals(scenario, scenario == "credits", result.has("usageLimitResets"))
            if (scenario == "credits") assertEquals(now, result.obj("usageLimitResets").long("checkedAt"))
        }
    }
    @Test fun `token sharing never calls Codex usage or falls back to local credentials`() {
        val credentials = QuotaCredentials(temporary.newFolder().toPath(), emptyMap())
        val adapters = QuotaAdapters(QuotaHttp { error("Token sharing must not make quota requests") }, credentials, null)
        val auth = Json.obj("openai" to Json.obj("type" to "oauth", "methodID" to "chatgpt-token-sharing", "access" to "fixture"))
        val result = adapters.poll(Json.obj("id" to "openai"), auth, "model", now)!!
        assertEquals("unsupported", result.str("status")); assertTrue(result.str("note")!!.contains("ChatGPT via Codex"))
        assertEquals("chatgpt-token-sharing", result.obj("codexLoginRequired").str("connectionID"))
        assertFalse(result.has("windows")); assertFalse(result.has("usageLimitResets"))
    }
    @get:Rule val temporary = TemporaryFolder()
    private val now = 1_800_000_000_000L
    private data class Fixture(val id: String, val endpoint: String, val payload: String, val remaining: Int, val quotaId: String)

    @Test fun `Claude reset grants alone retain the available quota event contract`() {
        val credentials = QuotaCredentials(temporary.newFolder().toPath(), mapOf("CLAUDE_CODE_OAUTH_TOKEN" to "fixture")) { null }
        val payload = Json.obj("cedar_ember" to Json.obj("eligible" to true,
            "grants" to listOf(Json.obj("type" to "weekly", "resets_left" to 2, "ends_at" to null))))
        val adapters = QuotaAdapters(QuotaHttp { request ->
            assertTrue(request.url.endsWith("?cedar_ember=1"))
            QuotaResponse(200, payload.toString().toByteArray())
        }, credentials, null)
        val result = adapters.poll(Json.obj("id" to "claude-agent"), JsonObject(), null, now)!!
        assertEquals("available", result.str("status"))
        assertEquals(Json.array(emptyList<JsonObject>()), result.arr("windows"))
        assertEquals(2, result.obj("usageLimitResets").int("availableCount"))
        assertEquals("Weekly reset", result.obj("usageLimitResets").arr("credits")!!.first().asObjectOrNull().str("title"))
    }

    @Test fun `provider-wide Claude Agent poll ignores stale idle statusline and reads quotas without inference or credential writes`() {
        val home = temporary.newFolder().toPath()
        val creds = QuotaCredentials(home, mapOf("CLAUDE_CODE_OAUTH_TOKEN" to "idle-token")) { error("Explicit token must bypass Keychain") }
        val statusline = home.resolve(".onwatch/data/anthropic-statusline.json")
        Files.createDirectories(statusline.parent)
        val stale = """{"rate_limits":{"five_hour":{"used_percentage":99}}}"""
        Files.writeString(statusline, stale)
        Files.setLastModifiedTime(statusline, java.nio.file.attribute.FileTime.fromMillis(now - 600_000))
        var requests = 0
        val adapters = QuotaAdapters(QuotaHttp { request ->
            requests++
            assertEquals("https://api.anthropic.com/api/oauth/usage?cedar_ember=1", request.url)
            assertEquals("claude-cli/2.1.334 (external, cli)", request.headers["User-Agent"])
            assertEquals("Bearer idle-token", request.headers["Authorization"])
            QuotaResponse(200, """{"five_hour":{"utilization":20},"seven_day":{"utilization":30}}""".toByteArray())
        }, creds) { _, _ -> fail("Quota polling cannot write Claude Code credentials") }
        val result = adapters.poll(Json.obj("id" to "claude-agent", "models" to Json.obj()), JsonObject(), null, now)!!
        assertEquals("available", result.str("status"))
        assertNull(result.str("modelID"))
        assertEquals(listOf(80, 70), result.arr("windows")!!.map { it.asJsonObject.int("remaining") })
        assertEquals(1, requests)
        assertEquals(stale, Files.readString(statusline))
    }

    @Test fun `Claude Agent credentials prefer environment then Keychain then file without using Anthropic auth`() {
        for (source in listOf("env", "keychain", "file", "missing", "invalid-keychain", "unavailable-keychain")) {
            val home = temporary.newFolder().toPath()
            var keychainReads = 0
            val creds = QuotaCredentials(home, if (source == "env") mapOf("CLAUDE_CODE_OAUTH_TOKEN" to "env-token") else emptyMap()) {
                keychainReads++
                when (source) {
                    "env" -> error("Environment token must bypass Keychain")
                    "keychain" -> """{"claudeAiOauth":{"accessToken":"keychain-token"}}"""
                    "invalid-keychain" -> "not JSON"
                    "unavailable-keychain" -> throw IllegalStateException("Keychain unavailable")
                    else -> null
                }
            }
            Files.createDirectories(creds.claudePath.parent)
            val contents = if (source == "missing") "not JSON" else """{"claudeAiOauth":{"accessToken":"file-token","refreshToken":"claude-owned"}}"""
            Files.writeString(creds.claudePath, contents)
            var requests = 0
            val adapters = QuotaAdapters(QuotaHttp { request ->
                requests++
                assertEquals("https://api.anthropic.com/api/oauth/usage?cedar_ember=1", request.url)
                val expected = if (source in setOf("env", "keychain")) "$source-token" else "file-token"
                assertEquals("Bearer $expected", request.headers["Authorization"])
                QuotaResponse(200, """{"five_hour":{"utilization":20},"seven_day":{"utilization":30}}""".toByteArray())
            }, creds) { _, _ -> fail("Claude Code owns credential rotation") }
            val provider = Json.obj("id" to "claude-agent")
            val auth = Json.obj("anthropic" to Json.obj("type" to "oauth", "access" to "separate-account"))
            if (source == "missing") {
                val failure = assertThrows(QuotaFailure::class.java) { adapters.poll(provider, auth, null, now) }
                assertEquals(401, failure.code)
                assertTrue(failure.message!!.contains("claude auth login"))
                assertEquals(0, requests)
            } else {
                val result = adapters.poll(provider, auth, "opus", now)!!
                assertEquals("claude-agent", result.str("providerID"))
                assertEquals("opus", result.str("modelID"))
                assertEquals(listOf(80, 70), result.arr("windows")!!.map { it.asJsonObject.int("remaining") })
                assertEquals(1, requests)
            }
            assertEquals(if (source == "env") 0 else 1, keychainReads)
            assertEquals(contents, Files.readString(creds.claudePath))
        }
    }

    @Test fun `Anthropic weekly Fable reads the limits list before the legacy key and stays with weekly windows`() {
        val creds = QuotaCredentials(temporary.newFolder().toPath(), mapOf("CLAUDE_CODE_OAUTH_TOKEN" to "token")) { null }
        fun poll(payload: String) = QuotaAdapters(QuotaHttp { QuotaResponse(200, payload.toByteArray()) }, creds, null)
            .poll(Json.obj("id" to "claude-agent", "models" to Json.obj()), JsonObject(), null, now)!!
            .arr("windows")!!.map { it.asJsonObject }
        val listed = poll("""{"five_hour":{"utilization":20},"seven_day":{"utilization":30},"seven_day_overage_included":{"utilization":99},
            "extra_usage":{"is_enabled":true,"utilization":5,"monthly_limit":100,"used_credits":5},
            "limits":[{"kind":"session","group":"session","percent":20},
            {"kind":"weekly_scoped","group":"weekly","percent":41.5,"resets_at":"2026-11-30T00:00:00Z","scope":{"model":{"display_name":"Fable"}}}]}""")
        assertEquals(listOf("five_hour", "seven_day", "seven_day_fable", "extra_usage"), listed.map { it.str("id") })
        val fable = listed[2]
        assertEquals("Weekly Fable", fable.str("label"))
        assertEquals(58.5, fable.num("remaining")!!, 0.0)
        assertEquals(100.0, fable.num("limit")!!, 0.0)
        assertEquals(41.5, fable.num("percent")!!, 0.0)
        assertEquals(java.time.Instant.parse("2026-11-30T00:00:00Z").toEpochMilli(), fable.long("resetAt"))

        val legacy = poll("""{"five_hour":{"utilization":20},"seven_day_overage_included":{"utilization":12}}""")
        assertEquals(listOf("five_hour", "seven_day_fable"), legacy.map { it.str("id") })
        assertEquals(88, legacy[1].int("remaining"))
        assertEquals("Weekly Fable", legacy[1].str("label"))

        val other = poll("""{"five_hour":{"utilization":20},"limits":[{"kind":"weekly_scoped","percent":10,"scope":{"model":{"display_name":"Sonnet"}}}]}""")
        assertEquals(listOf("five_hour"), other.map { it.str("id") })
    }

    @Test fun `Claude Code subscription and rate-limit tier name the plan`() {
        for ((subscription, tier, plan) in listOf(
            Triple("max", "default_claude_max_5x", "Max 5x"), Triple("max", "default_claude_max_20x", "Max 20x"),
            Triple("max", null, "Max"), Triple("pro", "default_claude_pro", "Pro"), Triple("constructor", null, null),
        )) {
            for (source in listOf("keychain", "file")) {
                val home = temporary.newFolder().toPath()
                val oauth = Json.obj("accessToken" to "claude-token", "subscriptionType" to subscription, "rateLimitTier" to tier)
                val file = Json.obj("claudeAiOauth" to oauth).toString()
                val creds = QuotaCredentials(home, emptyMap()) { if (source == "keychain") file else null }
                if (source == "file") { Files.createDirectories(creds.claudePath.parent); Files.writeString(creds.claudePath, file) }
                val result = QuotaAdapters(QuotaHttp { QuotaResponse(200, """{"five_hour":{"utilization":20}}""".toByteArray()) }, creds, null)
                    .poll(Json.obj("id" to "claude-agent", "models" to Json.obj()), JsonObject(), null, now)!!
                assertEquals("available", result.str("status"))
                assertEquals("$subscription/$tier/$source", plan, result.str("planName"))
            }
        }
        val environment = QuotaCredentials(temporary.newFolder().toPath(), mapOf("CLAUDE_CODE_OAUTH_TOKEN" to "token")) { error("Environment token bypasses Keychain") }
        val result = QuotaAdapters(QuotaHttp { QuotaResponse(200, """{"five_hour":{"utilization":20}}""".toByteArray()) }, environment, null)
            .poll(Json.obj("id" to "claude-agent", "models" to Json.obj()), JsonObject(), null, now)!!
        assertFalse(result.has("planName"))
    }

    @Test fun `expired Claude Agent credentials never refresh or write Claude-owned secrets`() {
        for (code in listOf(401, 403)) {
            val creds = QuotaCredentials(temporary.newFolder().toPath(), emptyMap()) { null }
            Files.createDirectories(creds.claudePath.parent)
            val contents = """{"claudeAiOauth":{"accessToken":"expired","refreshToken":"claude-owned"}}"""
            Files.writeString(creds.claudePath, contents)
            var requests = 0
            val adapters = QuotaAdapters(QuotaHttp { request ->
                requests++
                assertEquals("https://api.anthropic.com/api/oauth/usage?cedar_ember=1", request.url)
                QuotaResponse(code, byteArrayOf())
            }, creds) { _, _ -> fail("Must not write credentials") }
            val failure = assertThrows(QuotaFailure::class.java) {
                adapters.poll(Json.obj("id" to "claude-agent"), JsonObject(), null, now)
            }
            assertEquals(code, failure.code)
            assertTrue(failure.message!!.contains("claude auth login"))
            assertEquals(1, requests)
            assertEquals(contents, Files.readString(creds.claudePath))
        }
    }

    @Test fun `provider fixtures preserve provider-specific quota semantics`() {
        val fixtures = listOf(
            Fixture("anthropic", "https://api.anthropic.com/api/oauth/usage", """{"five_hour":{"utilization":17,"resets_at":"2027-01-01T00:00:00Z"}}""", 83, "five_hour"),
            Fixture("github-copilot", "https://api.github.com/copilot_internal/user", """{"quota_snapshots":{"premium_interactions":{"remaining":200,"entitlement":300,"percent_remaining":66.6667}},"quota_reset_date_utc":"2027-01-01T00:00:00Z"}""", 200, "premium_interactions"),
            Fixture("google", "https://cloudcode-pa.googleapis.com/v1internal:retrieveUserQuota", """{"buckets":[{"modelId":"gemini-pro","remainingFraction":0.8}]}""", 80, "gemini-pro"),
            Fixture("gemini", "https://cloudcode-pa.googleapis.com/v1internal:retrieveUserQuota", """{"buckets":[{"modelId":"gemini-flash","remainingFraction":0}]}""", 0, "gemini-flash"),
            Fixture("ollama-cloud", "https://ollama.com/api/usage", """{"limits":{"session":{"usage":0.25},"weekly":{"usage":0.5}}}""", 75, "five_hour"),
            Fixture("opencode-go", "https://opencode.ai/inference/go/v1/usage", """{"usage":{"rolling":{"percent":70,"resetsAt":"2027-01-01T00:00:00Z"}}}""", 30, "five_hour"),
            Fixture("openrouter", "https://openrouter.ai/api/v1/auth/key", """{"data":{"limit":100,"usage":35}}""", 65, "spend"),
            Fixture("zai-coding-plan", "https://api.z.ai/api/monitor/usage/quota/limit", """{"success":true,"data":{"limits":[{"type":"TOKENS_LIMIT","unit":3,"number":5,"percentage":45}]}}""", 55, "five_hour"),
            Fixture("minimax", "https://api.minimax.io/v1/api/openplatform/coding_plan/remains", """{"base_resp":{"status_code":0},"model_remains":[{"current_interval_total_count":100,"current_interval_usage_count":30,"remains_time":60000}]}""", 30, "requests"),
            Fixture("kimi-for-coding", "https://api.kimi.com/coding/v1/usages", """{"usage":{"limit":100,"used":60,"resetTime":"2027-01-01T00:00:00Z"}}""", 40, "seven_day"),
            Fixture("xai", "https://cli-chat-proxy.grok.com/v1/billing?format=credits", """{"config":{"creditUsagePercent":20,"currentPeriod":{"type":"WEEKLY","end":"2027-01-01T00:00:00Z"}}}""", 80, "credits"),
        )
        fixtures.forEach { fixture ->
            val credentials = QuotaCredentials(temporary.newFolder().toPath(), emptyMap())
            val adapters = QuotaAdapters(QuotaHttp { request ->
                if (request.url.contains("customer-package-reset") || request.url.endsWith("/GetRemainingResets")) {
                    return@QuotaHttp QuotaResponse(404, byteArrayOf())
                }
                assertEquals(fixture.id, fixture.endpoint, request.url)
                assertEquals(fixture.id, if (fixture.id.startsWith("zai")) "test-token" else "Bearer test-token", request.headers["Authorization"])
                if (fixture.id in setOf("google", "gemini")) assertEquals("{}", request.body?.toString(Charsets.UTF_8))
                QuotaResponse(200, fixture.payload.toByteArray())
            }, credentials) { _, _ -> fail("Unexpected OAuth refresh") }
            val provider = Json.obj("id" to fixture.id, "models" to JsonObject())
            val auth = Json.obj(fixture.id to Json.obj("type" to "oauth", "access" to "test-token"))
            val result = adapters.poll(provider, auth, "test-model", now)!!
            assertEquals(fixture.id, "available", result.str("status"))
            val window = result.arr("windows")!![0].asJsonObject
            assertEquals(fixture.id, fixture.quotaId, window.str("id"))
            assertEquals(fixture.id, fixture.remaining, window.int("remaining"))
            assertTrue(fixture.id, window.has("resetAt"))
        }
    }

    @Test fun `Codex free plan and Spark quotas are distinct`() {
        val free = Json.parse("""{"plan_type":"free","rate_limit":{"primary_window":{"used_percent":25,"limit_window_seconds":604800}},"spark_rate_limit":{"primary_window":{"used_percent":80},"secondary_window":{"used_percent":10}}}""").asJsonObject
        val windows = QuotaParsers.codex(free, now)
        assertEquals(listOf("seven_day", "spark_five_hour", "spark_seven_day"), windows.map { it.str("id") })
        assertEquals(listOf(75, 20, 90), windows.map { it.int("remaining") })
    }

    @Test fun `Copilot unlimited buckets are skipped and legacy usage is subtracted once`() {
        assertEquals(emptyList<JsonObject>(), QuotaParsers.copilot(Json.parse("""{"quota_snapshots":{"chat":{"unlimited":true,"remaining":100}}}""").asJsonObject, now))
        val legacy = QuotaParsers.copilot(Json.parse("""{"limited_user_quotas":{"chat":20},"monthly_quotas":{"chat":100}}""").asJsonObject, now)
        assertEquals(80, legacy.single().int("remaining"))
    }

    @Test fun `Codex credit balances are available with or without quota windows`() {
        val credentials = QuotaCredentials(temporary.newFolder().toPath(), emptyMap())
        val provider = Json.obj("id" to "openai", "models" to JsonObject())
        val auth = Json.obj("openai" to Json.obj("type" to "oauth", "access" to "test-token"))
        for (balance in listOf(62_500, "62500.50", 0, "0")) {
            for (withWindows in listOf(false, true)) {
                val payload = Json.obj("credits" to Json.obj("balance" to balance))
                if (withWindows) payload.add("rate_limit", Json.obj("primary_window" to Json.obj("used_percent" to 20)))
                var requests = 0
                val adapters = QuotaAdapters(QuotaHttp { request ->
                    requests++
                    assertEquals("https://chatgpt.com/backend-api/wham/usage", request.url)
                    assertEquals("Bearer test-token", request.headers["Authorization"])
                    QuotaResponse(200, Json.stringify(payload).toByteArray())
                }, credentials) { _, _ -> fail("Unexpected OAuth refresh") }
                val result = adapters.poll(provider, auth, "test-model", now)!!
                assertEquals("available", result.str("status"))
                assertEquals(balance.toString().toDouble(), result.number("creditBalance")!!, 0.0)
                assertEquals(if (withWindows) 1 else 0, result.arr("windows")!!.size())
                assertEquals(1, requests)
            }
        }
    }

    @Test fun `Codex invalid credit balances do not create available quotas`() {
        val credentials = QuotaCredentials(temporary.newFolder().toPath(), emptyMap())
        val provider = Json.obj("id" to "openai", "models" to JsonObject())
        val auth = Json.obj("openai" to Json.obj("type" to "oauth", "access" to "test-token"))
        for (credits in listOf(JsonObject(), Json.obj("balance" to null), Json.obj("balance" to ""),
            Json.obj("balance" to "unknown"), Json.obj("balance" to "NaN"), Json.obj("balance" to "Infinity"),
            Json.obj("balance" to -1), Json.obj("balance" to JsonObject()), Json.obj("balance" to true))) {
            for (withWindows in listOf(false, true)) {
                val payload = Json.obj("credits" to credits)
                if (withWindows) payload.add("rate_limit", Json.obj("primary_window" to Json.obj("used_percent" to 20)))
                val adapters = QuotaAdapters(QuotaHttp {
                    QuotaResponse(200, Json.stringify(payload).toByteArray())
                }, credentials) { _, _ -> fail("Unexpected OAuth refresh") }
                val result = adapters.poll(provider, auth, "test-model", now)!!
                assertEquals(if (withWindows) "available" else "unsupported", result.str("status"))
                assertFalse(result.has("creditBalance"))
            }
        }
    }

    @Test fun `credential fallback honors isolated XDG and provider home overrides`() {
        val home = temporary.newFolder().toPath()
        val data = temporary.newFolder().toPath()
        val codexHome = temporary.newFolder().toPath()
        val creds = QuotaCredentials(home, mapOf("XDG_DATA_HOME" to data.toString(), "CODEX_HOME" to codexHome.toString()))
        assertEquals(data.resolve("opencode/auth.json"), creds.authPath)
        Files.writeString(codexHome.resolve("auth.json"), """{"tokens":{"access_token":"fallback","account_id":"account"}}""")
        assertEquals("fallback", creds.codex(JsonObject()).str("access"))
        val preferred = Json.obj("openai" to Json.obj("type" to "oauth", "access" to "opencode", "accountId" to "current"))
        assertEquals("opencode", creds.codex(preferred).str("access"))
        assertEquals("current", creds.codex(preferred).str("accountId"))
    }

    @Test fun `malformed V2 keys cannot appear in credential errors`() {
        val creds = QuotaCredentials(temporary.newFolder().toPath(), emptyMap())
        val data = Json.array(listOf(Json.obj("active" to true, "integrationID" to "openai",
            "value" to Json.obj("type" to "key", "key" to Json.obj("secret" to "private-key")))))
        writeQuotaCredentials(creds.v2DatabasePath, data)
        val error = assertThrows(QuotaFailure::class.java) { creds.v2AuthStore(Json.obj("id" to "openai")) }
        assertEquals("OpenCode V2 returned an invalid provider API key", error.message)
    }

    @Test fun `Claude token refresh preserves unrelated fields and rejects changed credentials`() {
        val creds = QuotaCredentials(temporary.newFolder().toPath(), emptyMap())
        Files.createDirectories(creds.claudePath.parent)
        Files.writeString(creds.claudePath, """{"other":"keep","claudeAiOauth":{"accessToken":"old","refreshToken":"old-refresh","scopes":["usage"]}}""")
        creds.updateClaude("old-refresh", Json.obj("access_token" to "new", "refresh_token" to "new-refresh", "expires_in" to 60), now)
        val saved = creds.read(creds.claudePath)!!
        assertEquals("keep", saved.str("other"))
        assertEquals("new", saved.obj("claudeAiOauth").str("accessToken"))
        assertEquals(now + 60_000, saved.obj("claudeAiOauth").long("expiresAt"))
        assertEquals("usage", saved.obj("claudeAiOauth").arr("scopes")!![0].asString)
        assertThrows(QuotaFailure::class.java) { creds.updateClaude("old-refresh", Json.obj("access_token" to "stale"), now) }
        assertEquals("new", creds.read(creds.claudePath).obj("claudeAiOauth").str("accessToken"))
    }

    @Test fun `Antigravity quotas select the normalized model and hide thinking suffix`() {
        val payload = Json.parse("""{"userStatus":{"cascadeModelConfigData":{"clientModelConfigs":[{"modelOrAlias":{"model":"claude-sonnet"},"label":"Claude Sonnet (Thinking)","quotaInfo":{"remainingFraction":0.75}},{"modelOrAlias":{"model":"gemini-pro"},"quotaInfo":{"remainingFraction":0.5}}]}}}""").asJsonObject
        val result = AntigravityQuota.parse(payload, "Claude_Sonnet", now)
        assertEquals(1, result.size)
        assertEquals("Claude Sonnet", result.single().str("label"))
        assertEquals(75, result.single().int("remaining"))
    }

    @Test fun `reset parsing handles durations epoch seconds and ISO dates without inventing missing values`() {
        assertEquals(now + 3_723_500, resetAt(Json.toElement("1h2m3s500ms"), now))
        assertEquals(2_000_000_000_000L, resetAt(Json.toElement("2000000000"), now))
        assertEquals(2_000_000_000_000L, resetAt(Json.toElement(2_000_000_000_000L), now))
        assertEquals(1_798_761_600_000L, resetAt(Json.toElement("2027-01-01T00:00:00Z"), now))
        assertNull(resetAt(Json.toElement("unknown"), now))
        assertNull(resetAt(null, now))
    }

    @Test fun `Grok read-only RPC decodes quota resets and rejects malformed frames`() {
        fun frame(payload: ByteArray, flags: Byte = 0) = java.nio.ByteBuffer.allocate(payload.size + 5)
            .put(flags).putInt(payload.size).put(payload).array()
        val credits = java.util.HexFormat.of().parseHex("0a082a060880a8d6b907")
        val resets = java.util.HexFormat.of().parseHex("0a0c0a0269641a060880a8d6b907")
        val rpc = GrokQuotaRpc(QuotaHttp { request ->
            assertEquals("application/grpc-web+proto", request.contentType)
            assertArrayEquals(ByteArray(5), request.body)
            QuotaResponse(200, if (request.url.endsWith("GetRemainingResets"))
                frame(resets) + frame("grpc-status: 0\r\n".toByteArray(), 0x80.toByte()) else frame(credits))
        }, "fixture")
        assertEquals(2_000_000_000_000L, rpc.credits(now).long("resetAt"))
        for (days in listOf(1, 7, 13, 19, 46)) {
            assertEquals("Weekly Credits", rpc.credits(2_000_000_000_000L - days * 86_400_000L).str("label"))
        }
        for (days in listOf(20, 30, 45)) {
            assertEquals("Monthly Credits", rpc.credits(2_000_000_000_000L - days * 86_400_000L).str("label"))
        }
        val reset = rpc.resets(now)!!
        assertEquals(1, reset.int("availableCount"))
        assertEquals(2_000_000_000_000L, reset.arr("credits")!![0].asJsonObject.long("expiresAt"))
        assertThrows(QuotaFailure::class.java) { GrokQuotaRpc.frames(byteArrayOf(0, 0, 0, 0, 10, 1)) }
        assertThrows(QuotaFailure::class.java) { GrokQuotaRpc.frames(frame("grpc-status: 16\r\n".toByteArray(), 0x80.toByte())) }
        assertThrows(QuotaFailure::class.java) { GrokQuotaRpc.frames(frame(resets), requireTrailers = true) }
    }
}
