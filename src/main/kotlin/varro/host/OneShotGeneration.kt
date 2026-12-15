package varro.host

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import varro.protocol.*
import varro.server.OpenCodeRequestException
import varro.server.OpenCodeResponse
import varro.server.RequestOptions

/** Null allows a helper-session fallback only when no generation was admitted. */
internal class OneShotGeneration(
    private val request: (String, String, JsonElement?, RequestOptions) -> OpenCodeResponse,
) {
    fun generate(apiVersion: Int, prompt: String, model: JsonObject?, options: RequestOptions,
                 purpose: String? = null, sessionID: String? = null, requestID: String? = null,
                 retryDirectory: String? = null, isCurrent: () -> Boolean = { false }): String? {
        if (apiVersion != 2) return null
        options.checkCancelled()
        val specification = try {
            request("GET", "/openapi.json", null, options.copy(unscoped = true, maxResponseBytes = 4 * 1024 * 1024)).data
        } catch (failure: OpenCodeRequestException) {
            if (failure.message?.startsWith("404 ") == true) return null
            throw failure
        }
        val paths = specification.asObjectOrNull().obj("paths")
        val generatePath = GENERATE_PATHS.firstOrNull { paths.obj(it).obj("post") != null } ?: return null
        options.checkCancelled()
        val traced = if (purpose == null) prompt else PromptTrace(request).prompt(purpose, prompt, options, sessionID, requestID)
        val body = Json.obj("prompt" to traced, "model" to model?.let {
            Json.obj("providerID" to it.get("providerID"), "id" to it.get("modelID")).apply {
                if (it.has("variant")) add("variant", it.get("variant"))
            }
        })
        var retry = retryDirectory
        while (true) {
            options.checkCancelled()
            try {
                val response = request("POST", generatePath, body, options).data
                options.checkCancelled()
                return response.asObjectOrNull().obj("data").str("text")
                    ?: error("OpenCode returned an invalid one-shot generation response")
            } catch (failure: OpenCodeRequestException) {
                options.checkCancelled()
                // Only these exact lookup errors prove the provider never received the request.
                val route = "${model.str("providerID")}/${model.str("modelID")}"
                if (model == null || failure.message !in listOf("400 Model unavailable: $route", "404 Model not found: $route")) throw failure
                if (retry == null || !waitForModel(retry, model, options) || !isCurrent()) return null
                retry = null
            }
        }
    }

    private fun waitForModel(directory: String, model: JsonObject, options: RequestOptions): Boolean {
        val deadline = minOf(options.deadlineNanos ?: Long.MAX_VALUE, System.nanoTime() + 5_000_000_000L)
        val probe = options.copy(directory = directory, deadlineNanos = deadline, maxResponseBytes = 4 * 1024 * 1024)
        var delay = 100L
        while (true) {
            options.checkCancelled()
            val remaining = (deadline - System.nanoTime()) / 1_000_000L
            if (remaining <= 0) return false
            Thread.sleep(minOf(delay, remaining))
            options.checkCancelled()
            if (System.nanoTime() >= deadline) return false
            val catalog = request("GET", "/api/model?types=chat", null, probe).data.asObjectOrNull().arr("data") ?: return false
            probe.checkCancelled()
            if (catalog.any {
                val item = it.asObjectOrNull()
                item.str("providerID") == model.str("providerID") && item.str("id") == model.str("modelID") && item.bool("enabled") != false
            }) return true
            delay = minOf(delay * 2, 1000L)
        }
    }

    companion object {
        private val GENERATE_PATHS = listOf("/api/experimental/generate/text", "/api/experimental/generate")

        /** Models sometimes wrap the requested JSON object in a Markdown code fence. */
        fun parseJsonObject(text: String): JsonObject? {
            val trimmed = text.trim()
                .replaceFirst(Regex("""^```(?:json)?\s*""", RegexOption.IGNORE_CASE), "")
                .removeSuffix("```").trim()
            return Json.parseOrNull(trimmed).asObjectOrNull()
        }
    }
}
