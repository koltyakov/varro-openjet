package varro.server

import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*

/** OpenCode saves each sign-in beside the earlier ones and lists the active one first. */
class OpenCodeV2ReauthenticationTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun credential(id: String, identity: String? = null) = Json.obj("type" to "credential", "id" to id, "label" to id).apply {
        identity?.let { add("experimental", Json.obj("identity" to it)) }
    }

    private inner class Server(vararg saved: JsonObject = arrayOf(credential("cred-stale"), credential("cred-other"))) {
        val connections = saved.toMutableList()
        val removed = mutableListOf<String>()
        val attempts = mutableListOf<String>()
        var outcome = "complete"
        var savesNew = true
        var removalFails = false
        var cancelled = false
        var closesOnSave = false
        private fun save() {
            if (savesNew) connections.add(0, credential("cred-new"))
            if (closesOnSave) cancelled = true
        }
        private val adapter = OpenCodeV2Adapter({ method, path, _, options ->
            options.checkCancelled()
            val route = path.substringBefore('?')
            OpenCodeResponse(when {
                route == "/api/provider/openai" -> Json.obj("data" to Json.obj("integrationID" to "openai"))
                route == "/api/integration/openai" -> Json.obj("data" to Json.obj("connections" to connections.toList(), "methods" to listOf(
                    Json.obj("id" to "browser", "type" to "oauth"), Json.obj("id" to "key", "type" to "key"), Json.obj("id" to "cli", "type" to "external"))))
                method == "POST" && route.endsWith("/connect/oauth") -> Json.obj("data" to Json.obj("attemptID" to "attempt", "mode" to "auto", "url" to "https://example.com/auth"))
                method == "POST" && (route.endsWith("/connect/key") || route.endsWith("/connect/external")) -> { save(); Json.obj() }
                method == "GET" && route.endsWith("/connect/oauth/attempt") -> {
                    if (outcome == "complete") save()
                    Json.obj("data" to Json.obj("status" to outcome, "message" to "Sign-in failed"))
                }
                method == "DELETE" && route.endsWith("/connect/oauth/attempt") -> { attempts += "attempt"; Json.obj() }
                method == "DELETE" && route.startsWith("/api/credential/") -> {
                    if (removalFails) error("500 Could not remove")
                    assertTrue(path.endsWith("?location%5Bdirectory%5D=%2Frepo"))
                    removed += route.substringAfterLast('/')
                    Json.obj()
                }
                else -> error("Unexpected request $method $path")
            })
        }, OpenCodeV2SessionState(temporary.newFolder().toPath()))
        private val options = RequestOptions(directory = "/repo", isCancelled = { cancelled })

        fun authorize(method: Int = 0, again: Boolean = true) = adapter.request("POST", "/provider/openai/oauth/authorize",
            Json.obj("method" to method).apply { if (again) addProperty("reauthenticate", true) }, options).data.asObjectOrNull()!!
        fun callback() = adapter.request("POST", "/provider/openai/oauth/callback", Json.obj("method" to 0, "attemptID" to "attempt"), options).data
        fun key(again: Boolean = true) = adapter.request("PUT", "/auth/openai",
            Json.obj("type" to "api", "key" to "secret").apply { if (again) addProperty("reauthenticate", true) }, options).data
    }

    @Test fun `signing in again replaces only the sign-in that was active`() {
        val oauth = Server()
        oauth.authorize()
        assertTrue(oauth.removed.isEmpty())
        assertTrue(oauth.callback()!!.asBoolean)
        assertEquals(listOf("cred-stale"), oauth.removed)

        val key = Server()
        assertTrue(key.key()!!.asBoolean)
        assertEquals(listOf("cred-stale"), key.removed)

        val external = Server()
        assertEquals("complete", external.authorize(method = 2).str("method"))
        assertEquals(listOf("cred-stale"), external.removed)
    }

    @Test fun `an additional sign-in keeps the earlier ones`() {
        val server = Server()
        server.authorize(again = false); server.callback()
        server.key(again = false)
        server.authorize(method = 2, again = false)
        assertTrue(server.removed.isEmpty())
    }

    @Test fun `a sign-in that failed or did not become active keeps the earlier one`() {
        val failed = Server().apply { outcome = "failed" }
        failed.authorize()
        assertThrows(IllegalArgumentException::class.java) { failed.callback() }
        assertEquals(listOf("attempt"), failed.attempts)
        assertTrue(failed.removed.isEmpty())

        val unchanged = Server().apply { savesNew = false }
        unchanged.authorize(); unchanged.callback(); unchanged.key()
        assertTrue(unchanged.removed.isEmpty())
    }

    @Test fun `OpenCode replaces shared identities itself and environment keys are not sign-ins`() {
        for (first in listOf(credential("cred-shared", identity = "user"), Json.obj("type" to "env", "name" to "OPENAI_API_KEY"))) {
            val server = Server(first, credential("cred-other"))
            server.authorize(); server.callback(); server.key()
            assertTrue(server.removed.none { it != "cred-new" })
            assertFalse("cred-other" in server.removed)
        }
    }

    @Test fun `closing the dialog after the sign-in was saved does not stop the cleanup`() {
        val server = Server().apply { closesOnSave = true }
        assertTrue(server.key()!!.asBoolean)
        assertEquals(listOf("cred-stale"), server.removed)
    }

    @Test fun `a failed cleanup does not fail the saved sign-in`() {
        val server = Server().apply { removalFails = true }
        server.authorize()
        assertTrue(server.callback()!!.asBoolean)
        assertTrue(server.key()!!.asBoolean)
    }
}
