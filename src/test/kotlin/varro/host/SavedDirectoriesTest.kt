package varro.host

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*
import varro.server.*
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** `/home` links to `/var/home`, and OpenCode matches directories by exact text (upstream issue #92). */
class SavedDirectoriesTest {
    @JvmField @Rule val temporary = TemporaryFolder()
    private lateinit var temp: Path
    private lateinit var home: String
    private lateinit var varHome: String
    private lateinit var database: Path
    private lateinit var server: HttpServer
    private val executor = Executors.newCachedThreadPool()
    private val requests = CopyOnWriteArrayList<String>()
    private val transports = mutableListOf<OpenCodeTransport>()
    @Volatile private var loaded = emptyList<String>()
    @Volatile private var shells = emptyList<String>()
    @Volatile private var pendingFails = false
    @Volatile private var locations: Pair<Int, JsonElement>? = null
    @Volatile private var version = "2.6.7"
    private var lookupFails = false

    @Before fun start() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows", true))
        temp = temporary.newFolder().toPath().toRealPath()
        varHome = Files.createDirectories(temp.resolve("var/home/app")).toString()
        Files.createSymbolicLink(temp.resolve("home"), temp.resolve("var/home"))
        home = temp.resolve("home/app").toString()
        database = temp.resolve("opencode.db")
        HistoryDatabase.open(database, writable = true).use { db ->
            for (table in listOf("session", "session_v2")) {
                HistoryDatabase.execute(db, "CREATE TABLE $table(id TEXT, directory TEXT, project_id TEXT, parent_id TEXT, metadata TEXT)")
                HistoryDatabase.execute(db, "INSERT INTO $table VALUES('ses_old', ?, 'global', NULL, NULL)", home)
                HistoryDatabase.execute(db, "INSERT INTO $table VALUES('ses_new', ?, 'global', NULL, NULL)", varHome)
            }
        }
        loaded = listOf(home, varHome)
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            this.executor = this@SavedDirectoriesTest.executor
            createContext("/") { exchange ->
                val query = exchange.requestURI.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.associate {
                    URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
                }
                val route = exchange.requestURI.path
                requests.add("$route ${(query["location[directory]"] ?: query["directory"])?.removePrefix(temp.toString()) ?: "*"}")
                val (status, body, cursor) = if (version.startsWith("1.")) respondV1(route, query) else respond(exchange.requestMethod, route, query)
                cursor?.let { exchange.responseHeaders.add("x-next-cursor", it) }
                val bytes = body.toString().toByteArray()
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
    }

    @After fun stop() {
        transports.forEach(OpenCodeTransport::dispose)
        if (::server.isInitialized) server.stop(0)
        executor.shutdownNow()
    }

    private fun session(id: String, directory: String, updated: Int) = Json.obj("id" to id, "title" to id, "projectID" to "global",
        "location" to Json.obj("directory" to directory), "time" to Json.obj("created" to updated, "updated" to updated), "cost" to 0,
        "tokens" to Json.obj("input" to 0, "output" to 0, "reasoning" to 0, "cache" to Json.obj("read" to 0, "write" to 0)))
    private fun permission(id: String, session: String) = Json.obj("id" to id, "sessionID" to session, "action" to "shell",
        "resources" to listOf("ls"), "save" to listOf("ls *"))
    private fun shell(id: String) = Json.obj("id" to id, "status" to "running", "command" to "npm run dev", "cwd" to home,
        "shell" to "/bin/sh", "metadata" to Json.obj("sessionID" to "ses_old"), "time" to Json.obj("started" to 1))

    /** Answers like OpenCode V2: directories match exactly and pending requests live per location. */
    private fun respond(method: String, route: String, query: Map<String, String>): Triple<Int, JsonElement, String?> {
        val location = query["location[directory]"]
        val old = location == home
        fun ok(value: JsonElement, cursor: String? = null) = Triple(200, value, cursor)
        fun data(vararg values: JsonObject) = ok(Json.obj("location" to Json.obj("directory" to location), "data" to values.toList()))
        return when (route) {
            "/api/info" -> ok(Json.obj("version" to version, "pid" to 123))
            "/api/location" -> ok(Json.obj("directory" to varHome, "project" to Json.obj("id" to "global", "directory" to "/", "vcs" to "none")))
            "/api/session" -> {
                val nested = if ("$home/sub" in loaded) listOf(session("ses_sub", "$home/sub", 3)) else emptyList()
                val rows = (nested + session("ses_old", home, 2) + session("ses_new", varHome, 1))
                    .filter { query["directory"] == null || it.obj("location").str("directory") == query["directory"] }
                    .take(query["limit"]?.toInt() ?: 100)
                ok(Json.obj("data" to rows))
            }
            "/api/debug/location" -> locations?.let { Triple(it.first, it.second, null) }
                ?: ok(Json.array(loaded.map { Json.obj("directory" to it) }))
            "/api/permission/request" -> when {
                old && pendingFails -> Triple(500, Json.obj("message" to "Database is busy"), null)
                old -> data(permission("per_old", "ses_old"))
                location == "$home/sub" -> data(permission("per_sub", "ses_sub"))
                location == varHome -> data(permission("per_new", "ses_new"))
                else -> data()
            }
            "/api/form" -> if (!old) data() else data(Json.obj("id" to "frm_old", "sessionID" to "ses_old", "title" to "Continue?",
                "fields" to listOf(Json.obj("key" to "answer", "type" to "string", "title" to "Continue?",
                    "options" to listOf(Json.obj("value" to "y", "label" to "Yes"))))))
            // A prompt blocks its session, which therefore stays active.
            "/api/session/active" -> ok(Json.obj("data" to if ("$home/sub" in loaded) Json.obj("ses_sub" to Json.obj("type" to "running")) else Json.obj()))
            "/api/session/ses_sub" -> ok(Json.obj("data" to session("ses_sub", "$home/sub", 3)))
            "/api/experimental/job" -> data()
            "/api/shell" -> if (old) data(*shells.map(::shell).toTypedArray()) else data()
            "/api/shell/sh_old" -> when {
                !old -> Triple(404, Json.obj("message" to "Shell not found"), null)
                method == "DELETE" -> { shells = emptyList(); ok(Json.obj()) }
                else -> ok(Json.obj("data" to shell("sh_old")))
            }
            "/api/config" -> ok(Json.array(emptyList<Any>()))
            "/api/session/ses_old" -> ok(Json.obj("data" to session("ses_old", home, 2)))
            "/api/session/ses_old/permission/per_old/reply" -> ok(Json.obj())
            "/openapi.json" -> ok(Json.obj("paths" to Json.obj()))
            else -> Triple(500, Json.obj("message" to "Unexpected $method $route"), null)
        }
    }

    /** V1 resolves symlinks before filtering, so `directory` only ever matches real paths. */
    private fun respondV1(route: String, query: Map<String, String>): Triple<Int, JsonElement, String?> {
        fun row(id: String, directory: String, updated: Int) = Json.obj("id" to id, "title" to id, "directory" to directory,
            "time" to Json.obj("created" to updated, "updated" to updated))
        // The first two share a time that falls on a page boundary.
        val rows = listOf(row("ses_other", "/elsewhere", 2), row("ses_old", home, 2), row("ses_new", varHome, 1))
        return when (route) {
            "/global/health" -> Triple(200, Json.obj("healthy" to true, "version" to version), null)
            "/session" -> Triple(200, Json.array(rows.filter { it.str("directory") == varHome }), null)
            "/experimental/session" -> {
                assertNull(query["directory"])
                val cursor = query["cursor"]?.toInt() ?: return Triple(200, Json.array(rows.take(1)), "2")
                Triple(200, Json.array(rows.filter { it.obj("time").int("updated")!! < cursor }), null)
            }
            else -> Triple(500, Json.obj("message" to "Unexpected $route"), null)
        }
    }

    /** A fresh project window: no cached rows, permission IDs or observed directories. */
    private inner class Window(val root: String, scope: String = "directory") {
        private val url = "http://127.0.0.1:${server.address.port}"
        val transport = OpenCodeTransport({ url }, { root }, { ServerStatus.Running(url) }, { false }, {}, {},
            sessionStateDirectory = temporary.newFolder().toPath(), isWorkspaceFolder = { it == root },
            readSymlinkedDirectories = { if (lookupFails) error("database is locked") else LocalSessionDirectories.symlinked(database, it) })
            .also { transports += it; assertTrue(it.checkHealth()); requests.clear() }
        private val responses = mutableListOf<JsonObject>()
        private val store = varro.store.VarroStore().apply { sessionHistoryScope = scope }
        private val transfers = SessionTransfers(com.google.gson.JsonArray(), {}, { url }, { listOf(root) }, { null }, {})
        private val grants = SessionGrants({ listOf(root) }, { transfers.list() }, { false },
            { transport.observedSessionDirectory(it) }, { null }, { 1 }, { it.run() })
        private val catalog = SessionCatalog(root, { listOf(root) }, { scope }, { Json.obj("id" to "global") }, { null }, { 1 },
            { it.run() }, grants::lineage, CatalogOwners())
        private val backend = object : RestProxy.Backend {
            override val apiVersion get() = transport.apiVersion
            override fun request(method: String, path: String, body: JsonElement?, options: RequestOptions) = transport.request(method, path, body, options)
            override fun workspaceDirectory() = root
            override fun url() = url
            override fun requestGeneration() = 1
            override fun isRunning() = true
            override fun isAttachOnly() = false
            override fun localDirectories(root: String, projectID: String?, hidden: Set<String>, checkCancelled: () -> Unit) =
                LocalSessionDirectories.read(database, transport.storedDirectory(root), projectID, apiVersion, hidden, checkCancelled)
                    .map { (directory, id) -> transport.workspaceDirectory(directory) to id }
            override fun savedDirectories(directory: String, options: RequestOptions) = transport.savedDirectories(directory, options)
            override fun learnLoadedDirectories(options: RequestOptions) { transport.learnLoadedDirectories(options) }
            override fun reportedDirectory(directory: String) = transport.workspaceDirectory(directory)
            override fun observedSessionDirectories() = transport.observedSessionDirectories()
            override fun pendingAttentionSessionId(requestId: String): String? = null
            override fun pendingAttentionSessionIds(): Collection<String> = emptySet()
            override fun savedPermissions(method: String, sessionID: String?, body: JsonElement?, options: RequestOptions) = error("Unexpected saved permissions")
            override fun activateDirectory(directory: String?) = error("Unexpected activation")
        }
        private val workspace = object : RestProxy.Workspace {
            override val basePath = root
            override fun folders() = emptyList<String>()
            override fun trashJournal(): Path = temp.resolve("trash.json")
            override fun citationSymbols(body: JsonElement?, directory: String?, authorize: (String?, String) -> Boolean, isCancelled: () -> Boolean) = error("Unexpected citations")
            override fun matchCopiedSelection(text: String, plainTextOnly: Boolean) = error("Unexpected selection")
            override fun problems() = error("Unexpected problems")
        }
        private val services = java.lang.reflect.Proxy.newProxyInstance(RestProxy.HostServices::class.java.classLoader,
            arrayOf(RestProxy.HostServices::class.java)) { _, method, _ -> error("Unexpected host service ${method.name}") } as RestProxy.HostServices
        private val proxy = RestProxy(backend, workspace, store, services,
            varro.store.SharedSessionMarks(temporary.newFolder().toPath().resolve("marks"), { 5_000 }), { responses += it },
            transfers = transfers, grants = grants, catalog = catalog)

        fun get(path: String): JsonElement? {
            responses.clear()
            proxy.handleRequest(Json.obj("id" to 1, "method" to "GET", "path" to path))
            val payload = responses.single().obj("payload")!!
            payload.str("error")?.let { error(it) }
            return payload.get("data")
        }
        fun ids(path: String) = get(path).asArrayOrNull()!!.map { it.asObjectOrNull().str("id") }
        fun page(path: String) = get(path).asObjectOrNull()!!.let { page ->
            page.arr("items")!!.map { it.asObjectOrNull().str("id") to it.asObjectOrNull().str("directory") } to page.bool("hasMore")
        }
    }

    @Test fun `both sessions are listed whichever path opened the folder`() {
        for (root in listOf(home, varHome)) {
            val window = Window(root)
            // The limit applies after merging, so the newest session wins whichever path it has.
            assertEquals(listOf("ses_old" to root) to true, window.page("/session?limit=1"))
            assertEquals(listOf("ses_old" to root, "ses_new" to root) to false, window.page("/session?limit=30"))
            assertEquals(listOf("ses_old" to root, "ses_new" to root) to false, Window(root, "descendants").page("/session?limit=30"))
        }
    }

    @Test fun `recycle bin reads and v1 lists include sessions saved under the other spelling`() {
        for (release in listOf("2.6.7", "1.19.6")) for (root in listOf(home, varHome)) {
            version = release
            val rows = Window(root).transport.request("GET", "/session?limit=1000000", options = RequestOptions(directory = root)).data.asArrayOrNull()!!
            assertEquals(listOf("ses_old" to root, "ses_new" to root), rows.map { it.asObjectOrNull().str("id") to it.asObjectOrNull().str("directory") })
        }
    }

    @Test fun `pending requests of both spellings are restored before any list has loaded`() {
        for (root in listOf(home, varHome)) {
            val window = Window(root)
            assertEquals(listOf("per_new", "per_old"), window.ids("/permission"))
            assertEquals(listOf("frm_old"), window.ids("/question"))
        }
        // The first snapshot of a wider scope must already recognize a loaded subfolder.
        lookupFails = true
        Files.createDirectory(Path.of(varHome, "sub"))
        loaded = listOf(varHome, "$home/sub")
        assertEquals(listOf("per_new", "per_sub"), Window(varHome, "descendants").ids("/permission"))
    }

    @Test fun `a prompt is answered without a snapshot or a database lookup`() {
        for (fails in listOf(false, true)) {
            lookupFails = fails
            Window(varHome).transport.request("POST", "/permission/per_old/reply", Json.obj("reply" to "once"), RequestOptions(directory = varHome))
            assertTrue("/api/session/ses_old/permission/per_old/reply *" in requests)
        }
    }

    @Test fun `an incomplete snapshot is rejected instead of dropping prompts`() {
        pendingFails = true
        assertTrue(assertThrows(IllegalStateException::class.java) { Window(varHome).get("/permission") }.message!!.contains("Database is busy"))
        pendingFails = false
        for (reply in listOf(500 to Json.obj("message" to "Unavailable"), 200 to Json.array(listOf(Json.obj())))) {
            locations = reply
            assertThrows(IllegalStateException::class.java) { Window(varHome).get("/permission") }
            assertFalse("/api/permission/request /home/app" in requests)
        }
    }

    @Test fun `an unloaded spelling is never started`() {
        loaded = listOf(varHome)
        assertEquals(listOf("per_new"), Window(varHome).ids("/permission"))
        assertFalse("/api/permission/request /home/app" in requests)
    }

    @Test fun `a background shell of the other spelling is listed and stopped`() {
        shells = listOf("sh_old")
        val options = RequestOptions(directory = varHome)
        val window = Window(varHome)
        val listed = window.transport.request("GET", "/session/ses_old/background-process", options = options).data.asArrayOrNull()!!
        assertEquals("sh_old", listed.single().asObjectOrNull().str("id"))
        // Another folder must not depend on this folder's loaded locations.
        locations = 500 to Json.obj("message" to "Unavailable")
        assertTrue(window.transport.request("GET", "/session/ses_old/background-process",
            options = RequestOptions(directory = temp.resolve("unrelated").toString())).data.asArrayOrNull()!!.isEmpty)
        locations = null
        Window(varHome).transport.request("DELETE", "/session/ses_old/background-process/sh_old", options = options)
        assertEquals(emptyList<String>(), shells)
    }

    @Test fun `configuration comes from the location that owns the session`() {
        Window(varHome).transport.request("GET", "/config", options = RequestOptions(directory = varHome, sessionLocation = "ses_old"))
        assertTrue("/api/config /home/app" in requests)
        assertFalse("/api/config /var/home/app" in requests)
    }

    @Test fun `loaded locations keep their spelling so activity checks reach each one`() {
        val transport = Window(varHome).transport
        transport.savedDirectories(varHome)
        assertEquals(listOf(home, varHome), transport.request("GET", "/api/debug/location").data.asArrayOrNull()!!.map { it.asObjectOrNull().str("directory") })
        requests.clear()
        transport.request("GET", "/session/status?directory=${OpenCodeV2Adapter.encode(home)}", options = RequestOptions(unscoped = true, exactDirectory = true))
        assertTrue("/api/shell /home/app" in requests)
        assertFalse("/api/shell /var/home/app" in requests)
    }

    @Test fun `local directory lookup finds a subfolder that was only saved through a symlink`() {
        Files.createDirectory(Path.of(varHome, "sub"))
        Files.createDirectories(temp.resolve("var/home/app-other"))
        HistoryDatabase.open(database, writable = true).use { db ->
            for ((id, directory) in listOf("ses_sub" to "$home/sub", "ses_other" to "$home-other", "ses_gone" to "$home/gone"))
                HistoryDatabase.execute(db, "INSERT INTO session_v2 VALUES(?, ?, 'global', NULL, NULL)", id, directory)
        }
        // The other spelling of the root itself is not a subfolder.
        assertEquals(listOf("$home/sub" to "global"), LocalSessionDirectories.read(database, varHome, null, 2, emptySet()) {})
        assertEquals(mapOf(home to varHome, "$home/sub" to "$varHome/sub", "$home-other" to "$varHome-other"), LocalSessionDirectories.symlinked(database, 2))
    }
}
