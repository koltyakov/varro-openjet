package varro.server

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/** A stand-in OpenCode V2 server in its own process. It registers itself like `opencode serve --service`. */
object FakeOpenCode {
    const val VERSION = "2.7.0"

    /** With [healthy] false it runs like a server that is still starting. */
    fun command(directory: Path, healthy: Boolean = true): Path {
        val java = Path.of(System.getProperty("java.home"), "bin", "java")
        val script = directory.resolve("opencode")
        // Linux limits one argument to 128 KB, and the test class path is longer. Java reads it from a file instead.
        val classPath = directory.resolve("classpath.args")
        Files.writeString(classPath, "-cp\n\"${System.getProperty("java.class.path")}\"\n")
        Files.writeString(script, """
            #!/bin/sh
            if [ "${'$'}1" != serve ]; then echo "$VERSION"; exit 0; fi
            ${if (healthy) "exec '$java' '@$classPath' ${FakeOpenCode::class.java.name} \"${'$'}@\"" else "exec sleep 60"}
        """.trimIndent() + "\n")
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
        return script
    }

    @JvmStatic fun main(arguments: Array<String>) {
        val port = arguments[arguments.indexOf("--port") + 1].toInt()
        val password = System.getenv("OPENCODE_SERVER_PASSWORD")
        val pid = ProcessHandle.current().pid()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
        server.createContext("/") { exchange ->
            val authorized = exchange.requestHeaders.getFirst("Authorization") == OpenCodeConnection.authorization(password)
            val body = """{"healthy":true,"version":"$VERSION","pid":$pid}""".toByteArray()
            val status = when { !authorized -> 401; exchange.requestURI.path == "/api/info" -> 200; else -> 404 }
            exchange.sendResponseHeaders(status, if (status == 200) body.size.toLong() else -1)
            if (status == 200) exchange.responseBody.use { it.write(body) } else exchange.close()
        }
        server.start()
        val file = Path.of(System.getenv("XDG_STATE_HOME"), "opencode", "service.json")
        Files.createDirectories(file.parent)
        Files.writeString(file, """{"url":"http://127.0.0.1:$port","password":"$password","pid":$pid,"version":"$VERSION"}""")
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
        Thread.sleep(120_000)
        System.exit(0)
    }
}
