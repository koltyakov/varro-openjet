package varro.server

import varro.protocol.*
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.TimeUnit

/** Discovery does not adopt a service or grant normal server lifecycle rights. */
internal class OutdatedServiceMonitor(
    private val environment: Map<String, String>,
    private val installed: () -> String?,
    private val connected: () -> Pair<String, Long?>,
    private val attachOnly: () -> Boolean,
    private val alive: (Long) -> Boolean = { ProcessHandle.of(it).orElse(null)?.isAlive == true },
    private val read: (Registration, String) -> com.google.gson.JsonObject = ::readService,
    private val birth: (Long) -> String? = { ProcessHandle.of(it).orElse(null)?.info()?.startInstant()?.orElse(null)?.toString() },
    private val terminate: (Long, String) -> Unit = { pid, expectedBirth ->
        ProcessHandle.of(pid).orElse(null)?.let { process ->
            check(process.info().startInstant().orElse(null)?.toString() == expectedBirth) { "The OpenCode process changed. Nothing was stopped." }
            check(process.destroy()) { "Could not stop OpenCode server $pid" }
            process.onExit().get(5, TimeUnit.SECONDS)
        }
    },
    private val processes: ProcessIdentity = ProcessIdentity(),
    private val disposed: () -> Boolean = { false },
) {
    // Deliberately not a data class: default toString must never expose credentials.
    class Registration(val file: Path, val url: String, val pid: Long, val password: String?, val key: String, bytes: String) {
        val fingerprint = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()))
    }
    data class Observation(val state: String, val reason: String? = null, val version: String? = null,
        val installed: String? = null, val pid: Long? = null, val key: String? = null, val birth: String? = null,
        val fingerprint: String? = null) {
        fun describe(): String = when (state) {
            "none" -> "None detected"
            "outdated" -> "OpenCode $version, PID $pid, outdated. Installed OpenCode is $installed. Different server versions on one database can conflict."
            "current" -> "OpenCode $version, PID $pid, up to date"
            else -> "Not checked: ${reason ?: "not checked yet"}"
        }
    }
    val file = OpenCodeConnection.serviceFile(environment)
    private val localNotices = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile var snapshot = Observation("unchecked")
        private set

    @Synchronized fun refresh(): Observation {
        snapshot = inspect()
        return snapshot
    }

    private fun inspect(): Observation {
        if (environment.containsKey("OPENCODE_DB")) return Observation("unchecked", "Varro uses a custom OpenCode database")
        if (attachOnly()) return Observation("unchecked", "Varro is attached to an external server")
        val version = installed()?.let { Regex("\\d+\\.\\d+\\.\\d+").find(it)?.value }
            ?: return Observation("unchecked", "OpenCode CLI version is unknown")
        if (!Files.exists(file, NOFOLLOW_LINKS)) return Observation("none")
        val registration = registration() ?: return Observation("unchecked", "The service registration is malformed or not private to this user")
        val (url, pid) = connected()
        if (registration.url == url || registration.pid == pid || !alive(registration.pid)) return Observation("none")
        val info = runCatching { read(registration, "/api/info") }.getOrNull()
            ?: return Observation("unchecked", "The registered OpenCode server did not respond")
        if (info.long("pid") != registration.pid) return Observation("none")
        val running = info.str("version")?.takeIf { Regex("^2\\.\\d+\\.\\d+(?:[-+].*)?$").matches(it) }
            ?: return Observation("unchecked", "The registered OpenCode server returned an invalid version")
        return Observation(if (OpenCodeCli.compareVersions(running, version) < 0) "outdated" else "current",
            version = running, installed = version, pid = registration.pid, key = registration.key, birth = birth(registration.pid),
            fingerprint = registration.fingerprint)
    }

    /** Caller must have received an explicit user action for this exact observation. */
    @Synchronized fun stop(expected: Observation): String {
        if (disposed() || expected.state != "outdated" || expected.birth == null) return "changed"
        val current = refresh()
        if (current.state != "outdated" || expected.version != current.version ||
            current.fingerprint != expected.fingerprint || current.birth != expected.birth) return "changed"
        val registration = registration() ?: return "changed"
        if (registration.fingerprint != expected.fingerprint || registration.pid != expected.pid) return "changed"
        val port = URI(registration.url).port
        if (processes.listeners(port) != setOf(registration.pid)) return "changed"
        val account = processes.account(registration.pid)
        check(account.sameUser == true && account.identity != null) { "Cannot verify the OpenCode server account. Nothing was stopped." }
        val active = runCatching { read(registration, "/api/session/active").obj("data") }
            .getOrElse { error("Could not confirm the server is idle. Nothing was stopped.") }
            ?: error("Could not confirm the server is idle. Nothing was stopped.")
        if (active.size() > 0) return "busy"
        // Revalidate immediately before SIGTERM. Never stop a replacement or clean up its registration.
        val info = read(registration, "/api/info")
        if (info.long("pid") != registration.pid || info.str("version") != expected.version ||
            connected().let { it.first == registration.url || it.second == registration.pid } ||
            processes.listeners(port) != setOf(registration.pid) || registration()?.fingerprint != expected.fingerprint ||
            birth(registration.pid) != expected.birth || attachOnly() || disposed()) return "changed"
        terminate(registration.pid, expected.birth)
        check(!alive(registration.pid)) { "OpenCode server ${registration.pid} is still running" }
        // Let the service remove its own registration; never unlink a replacement.
        snapshot = Observation("none")
        return "stopped"
    }

    fun claimNotice(observation: Observation, directory: Path, now: Long = System.currentTimeMillis()): Boolean {
        val key = observation.key?.takeIf { Regex("^[A-Za-z0-9-]{1,100}$").matches(it) } ?: return false
        val marker = directory.resolve("$key.json")
        return try {
            Files.createDirectories(directory)
            Files.list(directory).use { paths -> paths.filter { it.fileName.toString().endsWith(".json") }.forEach {
                if (Files.isRegularFile(it, NOFOLLOW_LINKS) && Files.getLastModifiedTime(it).toMillis() < now - TimeUnit.DAYS.toMillis(30))
                    Files.deleteIfExists(it)
            } }
            Files.writeString(marker, Json.stringify(Json.obj("notifiedAt" to now)),
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            true
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            if (Files.isRegularFile(marker, NOFOLLOW_LINKS)) false else localNotices.add(key)
        }
        catch (_: Exception) {
            // A read-only/unavailable marker store must not suppress the warning altogether.
            localNotices.add(key)
        }
    }

    private fun registration(): Registration? = runCatching {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) > 16384) return null
        if (!System.getProperty("os.name").startsWith("Windows")) {
            val permissions = Files.getPosixFilePermissions(file, NOFOLLOW_LINKS)
            if (permissions.any { it in setOf(PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE,
                    PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE) } ||
                (Files.getAttribute(file, "unix:uid", NOFOLLOW_LINKS) as Number).toLong() !=
                (Files.getAttribute(Path.of(environment["HOME"] ?: System.getProperty("user.home")), "unix:uid") as Number).toLong()) return null
        }
        val bytes = Files.readString(file)
        val value = Json.parseOrNull(bytes).asObjectOrNull() ?: return null
        val url = value.str("url") ?: return null
        val uri = URI(url)
        if (uri.scheme != "http" || uri.host !in setOf("127.0.0.1", "localhost", "[::1]") || uri.port !in 1..65535 ||
            uri.userInfo != null || uri.path !in listOf("", "/") || uri.query != null || uri.fragment != null) return null
        val pid = value.num("pid")?.takeIf { it.isFinite() && it % 1 == 0.0 && it > 0 }?.toLong() ?: return null
        val password = if (value.has("password")) value.str("password")?.takeIf { it.length <= 4096 } ?: return null else null
        val key = value.str("id")?.takeIf { Regex("^[A-Za-z0-9-]{1,64}$").matches(it) } ?: "pid-$pid-port-${uri.port}"
        Registration(file, url.removeSuffix("/"), pid, password, key, bytes)
    }.getOrNull()

    companion object {
        private fun readService(registration: Registration, path: String): com.google.gson.JsonObject {
            val transport = OpenCodeTransport({ registration.url }, { null },
                { ServerStatus.Running(registration.url) }, { false }, {}, {},
                { registration.password?.let(OpenCodeConnection::authorization) })
            try {
                return transport.request("GET", path, options = RequestOptions(unscoped = true,
                    timeoutMs = 2_000, maxResponseBytes = 64 * 1024)).data.asObjectOrNull()
                    ?: error("Invalid OpenCode response")
            } finally { transport.dispose() }
        }
    }
}
