package varro.host.quota

import com.google.gson.JsonObject
import com.intellij.util.io.HttpRequests
import com.intellij.util.io.RequestBuilder
import varro.host.VarroBuild
import varro.protocol.Json
import varro.protocol.asObjectOrNull
import java.net.HttpURLConnection
import java.net.URI

data class QuotaRequest(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null,
    val contentType: String = "application/json",
    val timeoutMs: Int? = null,
)

data class QuotaResponse(val code: Int, val bytes: ByteArray, val headers: Map<String, String> = emptyMap()) {
    fun json(): JsonObject = Json.parseOrNull(bytes.toString(Charsets.UTF_8)).asObjectOrNull()
        ?: throw QuotaFailure("Provider returned an invalid JSON response")
}

class QuotaFailure(message: String, val code: Int? = null) : RuntimeException(message)

fun interface QuotaHttp {
    fun send(request: QuotaRequest): QuotaResponse
}

/** Uses the IDE's proxy and certificate configuration, not a child process's networking. */
class IdeQuotaHttp : QuotaHttp {
    override fun send(request: QuotaRequest): QuotaResponse {
        val timeout = request.timeoutMs ?: return send(request) {}
        val active = java.util.concurrent.atomic.AtomicReference<HttpURLConnection?>()
        val work = java.util.concurrent.FutureTask { send(request) { active.set(it) } }
        Thread.ofVirtual().start(work)
        return try {
            work.get(timeout.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (failure: java.util.concurrent.ExecutionException) {
            throw failure.cause ?: failure
        } catch (_: java.util.concurrent.TimeoutException) {
            throw java.net.SocketTimeoutException("Provider quota request timed out")
        } finally {
            if (work.cancel(true)) Thread.ofVirtual().start { active.get()?.disconnect() }
        }
    }

    private fun send(request: QuotaRequest, opened: (HttpURLConnection) -> Unit): QuotaResponse {
        val uri = URI(request.url)
        require(uri.scheme == "https" || isLoopbackUrl(request.url)) { "Invalid provider quota URL" }
        require(uri.userInfo == null) { "Provider quota URLs cannot contain credentials" }
        require(request.headers.values.none { value -> value.any { it == '\r' || it == '\n' || it == '\u0000' } }) { "Invalid provider quota header" }
        val builder = if (request.body == null) HttpRequests.request(request.url)
            else HttpRequests.post(request.url, request.contentType)
        // 252 has no followRedirects switch. redirectLimit(1) below allows only
        // the initial request and fails on redirects without forwarding auth.
        // Newer IDEs can return the redirect response instead of throwing.
        followRedirects?.invoke(builder, false)
        return builder.connectTimeout(request.timeoutMs ?: 10_000).readTimeout(request.timeoutMs ?: 15_000).redirectLimit(1)
            .throwStatusCodeException(false).gzip(false)
            .tuner { connection ->
                (connection as HttpURLConnection).instanceFollowRedirects = false
                opened(connection)
                connection.setRequestProperty("Accept", "application/json")
                connection.setRequestProperty("User-Agent", "Varro-OpenJet/${VarroBuild.version}")
                request.headers.forEach(connection::setRequestProperty)
            }.connect { connection ->
                request.body?.let { connection.write(it) }
                val http = connection.connection as HttpURLConnection
                val code = http.responseCode
                val stream = if (code >= 400) http.errorStream else http.inputStream
                val bytes = stream?.use { it.readNBytes(MAX_RESPONSE_BYTES + 1) } ?: byteArrayOf()
                if (bytes.size > MAX_RESPONSE_BYTES) throw QuotaFailure("Provider quota response exceeded 1 MiB")
                QuotaResponse(code, bytes, http.headerFields.entries.filter { it.key != null }
                    .associate { it.key.lowercase() to it.value.joinToString(",") })
            }
    }

    companion object {
        private const val MAX_RESPONSE_BYTES = 1024 * 1024
        private val followRedirects = try {
            RequestBuilder::class.java.getMethod("followRedirects", Boolean::class.javaPrimitiveType)
        } catch (_: NoSuchMethodException) {
            null
        }
    }
}

internal fun isLoopbackUrl(value: String): Boolean = runCatching {
    val uri = URI(value)
    uri.scheme == "http" && uri.host in setOf("127.0.0.1", "[::1]", "::1") &&
        uri.userInfo == null && uri.fragment == null && uri.rawAuthority.matches(Regex("(?:127\\.0\\.0\\.1|\\[::1])(?::[0-9]+)?"))
}.getOrDefault(false)
