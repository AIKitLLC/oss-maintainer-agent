/*
 * Copyright 2026 AI Kit LLC.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package net.aikit.ossmaintainer.llm

import net.aikit.ossmaintainer.config.PromptCachingSettings
import net.aikit.ossmaintainer.guard.DailyBudgetExceeded
import net.aikit.ossmaintainer.guard.DailyBudgetGuard
import net.aikit.ossmaintainer.guard.KillSwitchEngaged
import net.aikit.ossmaintainer.guard.OutboundGate
import net.aikit.ossmaintainer.guard.OutboundKind
import net.aikit.ossmaintainer.guard.RateLimitExceeded
import net.aikit.ossmaintainer.guard.Redactor
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

/**
 * Pure text-only LLM request. Deliberately exposes NO tool definitions or function calling
 * so untrusted GitHub issue text can never invoke tools (docs/DESIGN.md §5.5).
 */
data class LlmCompletionRequest(
    val systemPrompt: String,
    val userPrompt: String,
    val maxOutputTokens: Int = 256,
    val temperature: Double = 0.0,
    val reasoningEffort: String? = null,
    val cacheRoutingKey: String? = null,
    val promptCacheRetention: String? = null,
) {
    init {
        require(systemPrompt.isNotBlank()) { "systemPrompt must not be blank" }
        require(userPrompt.isNotBlank()) { "userPrompt must not be blank" }
        require(maxOutputTokens in 1..8192) { "maxOutputTokens must be 1..8192" }
        require(temperature in 0.0..1.0) { "temperature must be 0.0..1.0" }
        require(reasoningEffort == null || reasoningEffort in ALLOWED_REASONING_EFFORTS) {
            "reasoningEffort must be one of $ALLOWED_REASONING_EFFORTS (got '$reasoningEffort')"
        }
        require(cacheRoutingKey == null || (cacheRoutingKey.isNotBlank() && cacheRoutingKey.length <= 128)) {
            "cacheRoutingKey must be non-blank and <= 128 chars"
        }
        require(promptCacheRetention == null || promptCacheRetention in PromptCachingSettings.ALLOWED_RETENTIONS) {
            "promptCacheRetention must be one of ${PromptCachingSettings.ALLOWED_RETENTIONS} (got '$promptCacheRetention')"
        }
    }

    companion object {
        val ALLOWED_REASONING_EFFORTS: Set<String> = setOf("none", "minimal", "low", "medium", "high", "max")
    }
}

data class LlmTokenUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val promptCacheHitTokens: Int = 0,
    val promptCacheMissTokens: Int = 0,
    val reasoningTokens: Int = 0,
) {
    /** Prompt cache hit percentage (0.0..100.0), preferring hit/(hit+miss) when present. */
    val promptCacheHitRatePct: Double
        get() {
            val denom = when {
                promptCacheHitTokens + promptCacheMissTokens > 0 -> promptCacheHitTokens + promptCacheMissTokens
                promptTokens > 0 -> promptTokens
                else -> return 0.0
            }
            return ((promptCacheHitTokens.toDouble() * 100.0) / denom.toDouble()).coerceIn(0.0, 100.0)
        }
}

data class LlmCompletionResponse(
    val text: String,
    val provider: String,
    val model: String,
    val usage: LlmTokenUsage? = null,
)

class LlmProviderException(
    val provider: String,
    val statusCode: Int?,
    message: String,
    cause: Throwable? = null,
    val retryableAtCaller: Boolean = true,
) : RuntimeException(message, cause)

/** Zero-tool text completion port. Every implementation must be wrapped in [GuardedLlmPort]. */
interface FreeLlmPort {
    val providerName: String
    val modelName: String
    fun complete(request: LlmCompletionRequest): LlmCompletionResponse
}

/**
 * Mandatory choke point for every LLM call:
 * 1. [OutboundGate] (kill switch + shared GitHub/LLM per-minute rate cap).
 * 2. [DailyBudgetGuard] (hard per-day LLM call ceiling).
 */
class GuardedLlmPort(
    private val delegate: FreeLlmPort,
    private val gate: OutboundGate,
    private val dailyBudget: DailyBudgetGuard,
) : FreeLlmPort {
    override val providerName: String get() = delegate.providerName
    override val modelName: String get() = delegate.modelName

    override fun complete(request: LlmCompletionRequest): LlmCompletionResponse =
        gate.call(OutboundKind.LLM) {
            dailyBudget.acquire()
            delegate.complete(request)
        }
}

/**
 * Tries configured free-tier providers in priority order (e.g., Google Gemini Free Tier ->
 * Vertex AI -> OpenRouter :free -> NVIDIA NIM -> Groq). Fails over on transient/quota
 * [LlmProviderException], but ALWAYS propagates safety stops ([KillSwitchEngaged],
 * [RateLimitExceeded], [DailyBudgetExceeded]).
 */
class FallbackFreeLlmPort(
    private val providers: List<FreeLlmPort>,
) : FreeLlmPort {
    init {
        require(providers.isNotEmpty()) { "providers must not be empty" }
    }

    override val providerName: String get() = providers.joinToString(">") { it.providerName }
    override val modelName: String get() = providers.first().modelName

    override fun complete(request: LlmCompletionRequest): LlmCompletionResponse {
        val errors = mutableListOf<String>()
        for (provider in providers) {
            try {
                return provider.complete(request)
            } catch (e: KillSwitchEngaged) {
                throw e
            } catch (e: RateLimitExceeded) {
                throw e
            } catch (e: DailyBudgetExceeded) {
                throw e
            } catch (e: LlmProviderException) {
                val shortReason = when {
                    e.statusCode == 200 -> "HTTP 200 empty"
                    e.statusCode != null -> "HTTP ${e.statusCode}"
                    (e.message ?: "").contains("timed out", ignoreCase = true) -> "timeout"
                    (e.message ?: "").contains("in cooldown", ignoreCase = true) -> "cooldown"
                    (e.message ?: "").contains("disabled after", ignoreCase = true) -> "disabled"
                    else -> Redactor.excerpt(e.message ?: "error", 36)
                }
                errors += "${provider.providerName}/${provider.modelName}=$shortReason"
            }
        }
        throw LlmProviderException(
            provider = providerName,
            statusCode = null,
            message = "All free LLM providers failed: ${errors.joinToString(" | ")}",
            retryableAtCaller = providers.size == 1,
        )
    }
}

/** Typed endpoint definitions. Paid-by-mistake configurations are rejected at construction. */
sealed interface LlmProviderEndpoint {
    val providerName: String
    val model: String

    data class GeminiApiFree(
        override val model: String = DEFAULT_MODEL,
        val baseUrl: String = DEFAULT_BASE_URL,
    ) : LlmProviderEndpoint {
        override val providerName: String = "google-gemini-free"

        init {
            validateId("model", model)
            validateHttpUrl("baseUrl", baseUrl)
        }

        companion object {
            const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
            const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com"
        }
    }

    data class VertexAiGemini(
        val projectId: String,
        val location: String = DEFAULT_LOCATION,
        override val model: String = GeminiApiFree.DEFAULT_MODEL,
        val baseUrlOverride: String? = null,
    ) : LlmProviderEndpoint {
        override val providerName: String = "google-vertex-ai"

        init {
            validateId("projectId", projectId)
            validateId("location", location)
            validateId("model", model)
            baseUrlOverride?.let { validateHttpUrl("baseUrlOverride", it) }
        }

        fun resolvedBaseUrl(): String =
            baseUrlOverride?.trimEnd('/')
                ?: if (location == "global") {
                    "https://aiplatform.googleapis.com"
                } else {
                    "https://$location-aiplatform.googleapis.com"
                }

        companion object {
            const val DEFAULT_LOCATION = "us-central1"
        }
    }

    data class OpenRouterFree(
        override val model: String = DEFAULT_MODEL,
        val baseUrl: String = DEFAULT_BASE_URL,
        val supportsJsonObject: Boolean = true,
    ) : LlmProviderEndpoint {
        override val providerName: String = "openrouter-free"

        init {
            require(model == DEFAULT_MODEL || model.endsWith(":free")) {
                "OpenRouterFree only permits '$DEFAULT_MODEL' or models ending with ':free' to guarantee \$0 spend (got '$model')"
            }
            validateHttpUrl("baseUrl", baseUrl)
        }

        companion object {
            const val DEFAULT_MODEL = "openrouter/free"
            const val DEFAULT_BASE_URL = "https://openrouter.ai/api/v1"
        }
    }

    data class NvidiaNimFree(
        override val model: String = DEFAULT_MODEL,
        val baseUrl: String = DEFAULT_BASE_URL,
    ) : LlmProviderEndpoint {
        override val providerName: String = "nvidia-nim-free"

        init {
            require(model.isNotBlank() && !model.contains("..")) { "Invalid NVIDIA NIM model: $model" }
            validateHttpUrl("baseUrl", baseUrl)
        }

        companion object {
            const val DEFAULT_MODEL = "meta/llama-3.3-70b-instruct"
            const val DEFAULT_BASE_URL = "https://integrate.api.nvidia.com/v1"
        }
    }

    data class GroqFree(
        override val model: String = DEFAULT_MODEL,
        val baseUrl: String = DEFAULT_BASE_URL,
    ) : LlmProviderEndpoint {
        override val providerName: String = "groq-free"

        init {
            require(model.isNotBlank() && !model.contains("..")) { "Invalid Groq model: $model" }
            validateHttpUrl("baseUrl", baseUrl)
        }

        companion object {
            const val DEFAULT_MODEL = "llama-3.3-70b-versatile"
            const val DEFAULT_BASE_URL = "https://api.groq.com/openai/v1"
        }
    }

    /**
     * DeepSeek API — OpenAI-compatible Chat Completions endpoint hosting DeepSeek Flash
     * (`deepseek-flash` -> DeepSeek-V4.1-Flash-1214, 1M context, max_tokens 1..393,216, safe cap 262,144).
     * Omits `response_format: { type: "json_object" }` to avoid DeepSeek U+0020 space replacement on
     * non-json prompts; callers rely on the prompt's raw-JSON contract.
     */
    data class DeepSeekApi(
        override val model: String = DEFAULT_MODEL,
        val baseUrl: String = DEFAULT_BASE_URL,
    ) : LlmProviderEndpoint {
        override val providerName: String = "deepseek"

        init {
            validateId("model", model)
            validateHttpUrl("baseUrl", baseUrl)
        }

        companion object {
            const val DEFAULT_MODEL = "deepseek-flash"
            const val DEFAULT_BASE_URL = "https://api.deepseek.com/v1"
            const val MAX_OUTPUT_TOKENS = 262_144
        }
    }

    /**
     * Self-hosted OpenAI-compatible Colab/NInfer endpoint (e.g., Qwen4-35B-A3B behind
     * Caddy + FRP tunnel). Accepts either a `/v1` base URL or a full `/v1/chat/completions` URL.
     */
    data class ColabNinfer(
        val baseUrl: String,
        override val model: String = DEFAULT_MODEL,
    ) : LlmProviderEndpoint {
        override val providerName: String = "colab-ninfer"

        init {
            require(model.isNotBlank() && !model.contains("..")) { "Invalid Colab/NInfer model: $model" }
            validateHttpUrl("baseUrl", baseUrl)
        }

        fun resolvedChatCompletionsUri(): URI {
            val normalized = baseUrl.trimEnd('/')
            return if (normalized.endsWith("/chat/completions")) {
                URI.create(normalized)
            } else {
                URI.create("$normalized/chat/completions")
            }
        }

        companion object {
            const val DEFAULT_MODEL = "Qwen4-35B-A3B"
        }
    }

    /**
     * Self-hosted or custom OpenAI-compatible `/chat/completions` endpoint
     * (e.g., Cloud Run GPU `llama-server` / `vLLM`, local Ollama, or private LoRA server).
     * Configured strictly at runtime via environment variables / Secret Manager.
     */
    data class CustomOpenAiCompatible(
        override val model: String,
        val baseUrl: String,
        val requireApiKey: Boolean = true,
    ) : LlmProviderEndpoint {
        override val providerName: String = "custom-openai"

        init {
            require(model.isNotBlank() && !model.contains("..")) { "Invalid custom LLM model: $model" }
            validateHttpUrl("baseUrl", baseUrl)
        }
    }
}

private val SAFE_ID_PATTERN = Regex("^[A-Za-z0-9._-]+$")

private fun validateId(field: String, value: String) {
    require(SAFE_ID_PATTERN.matches(value) && value != "." && value != "..") {
        "Invalid $field: ${Redactor.excerpt(value, 40)}"
    }
}

private fun validateHttpUrl(field: String, url: String) {
    val uri = URI.create(url.trimEnd('/'))
    require(uri.scheme == "https" || uri.scheme == "http") {
        "$field must use http or https scheme"
    }
}

private const val MAX_LLM_RESPONSE_BYTES = 1 * 1024 * 1024 // 1 MiB cap

private fun readBoundedResponse(stream: InputStream, provider: String): String {
    val buffer = ByteArray(4096)
    val out = ByteArrayOutputStream()
    var total = 0
    while (true) {
        val read = stream.read(buffer)
        if (read == -1) break
        total += read
        if (total > MAX_LLM_RESPONSE_BYTES) {
            throw LlmProviderException(provider, null, "$provider response exceeded $MAX_LLM_RESPONSE_BYTES bytes")
        }
        out.write(buffer, 0, read)
    }
    return out.toString(StandardCharsets.UTF_8)
}

/**
 * Native Google GenAI REST adapter supporting both:
 * - **Gemini API Free Tier** (`x-goog-api-key` header, never query-string `?key=`)
 * - **Google Cloud Vertex AI** (`Authorization: Bearer <access-token>` + project/location)
 *
 * Uses JDK 21 [HttpClient] and Jackson 3 with zero extra dependencies and zero tool declarations.
 */
class GoogleGenAiRestLlmPort(
    private val endpoint: LlmProviderEndpoint,
    private val credentialSupplier: () -> String?,
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build(),
    private val requestTimeout: Duration = Duration.ofSeconds(30),
) : FreeLlmPort {

    private val mapper: JsonMapper = JsonMapper.builder().build()

    init {
        require(endpoint is LlmProviderEndpoint.GeminiApiFree || endpoint is LlmProviderEndpoint.VertexAiGemini) {
            "GoogleGenAiRestLlmPort only supports GeminiApiFree or VertexAiGemini"
        }
    }

    override val providerName: String get() = endpoint.providerName
    override val modelName: String get() = endpoint.model

    override fun complete(request: LlmCompletionRequest): LlmCompletionResponse {
        val credential = credentialSupplier()?.takeIf { it.isNotBlank() }
            ?: throw LlmProviderException(providerName, null, "$providerName credential is not configured")

        val uri = when (endpoint) {
            is LlmProviderEndpoint.GeminiApiFree ->
                URI.create("${endpoint.baseUrl.trimEnd('/')}/v1beta/models/${endpoint.model}:generateContent")
            is LlmProviderEndpoint.VertexAiGemini ->
                URI.create(
                    "${endpoint.resolvedBaseUrl()}/v1/projects/${endpoint.projectId}/locations/${endpoint.location}" +
                        "/publishers/google/models/${endpoint.model}:generateContent",
                )
            else -> error("unreachable")
        }

        val payload = linkedMapOf(
            "systemInstruction" to mapOf("parts" to listOf(mapOf("text" to request.systemPrompt))),
            "contents" to listOf(
                mapOf(
                    "role" to "user",
                    "parts" to listOf(mapOf("text" to request.userPrompt)),
                ),
            ),
            "generationConfig" to linkedMapOf(
                "temperature" to request.temperature,
                "maxOutputTokens" to request.maxOutputTokens,
                "responseMimeType" to "application/json",
            ),
        )
        val bodyBytes = mapper.writeValueAsString(payload).toByteArray(StandardCharsets.UTF_8)

        val builder = newJsonPostBuilder(uri, requestTimeout, bodyBytes)

        when (endpoint) {
            is LlmProviderEndpoint.GeminiApiFree -> builder.header("x-goog-api-key", credential)
            is LlmProviderEndpoint.VertexAiGemini -> builder.header("Authorization", "Bearer $credential")
            else -> error("unreachable")
        }

        val response = try {
            httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
        } catch (e: Exception) {
            val safeError = Redactor.redact((e.message ?: e.javaClass.simpleName).replace(credential, "[REDACTED]"))
            throw LlmProviderException(
                providerName,
                null,
                "$providerName HTTP request failed: $safeError",
                e,
            )
        }

        val responseText = response.body().use { readBoundedResponse(it, providerName) }
        if (response.statusCode() !in 200..299) {
            val safeBody = Redactor.excerpt(responseText.replace(credential, "[REDACTED]"), 160)
            throw LlmProviderException(
                providerName,
                response.statusCode(),
                "$providerName returned HTTP ${response.statusCode()}: $safeBody",
            )
        }

        val root = parseJson(responseText)
        val parts = root.path("candidates").path(0).path("content").path("parts")
        var text = ""
        if (parts.isArray) {
            val sb = StringBuilder()
            for (part in parts) {
                if (part.path("thought").asBoolean(false)) continue
                val chunk = part.path("text").asString("")
                if (chunk.isNotEmpty()) sb.append(chunk)
            }
            text = sb.toString()
        }
        if (text.isBlank()) {
            text = parts.path(0).path("text").asString("")
        }
        if (text.isBlank()) {
            throw LlmProviderException(providerName, response.statusCode(), "$providerName returned empty candidate text")
        }
        return LlmCompletionResponse(
            text = text,
            provider = providerName,
            model = modelName,
            usage = parseGeminiUsage(root.path("usageMetadata")),
        )
    }

    private fun parseJson(text: String): JsonNode = try {
        mapper.readTree(text)
    } catch (e: Exception) {
        throw LlmProviderException(providerName, null, "$providerName returned invalid JSON", e)
    }

    internal companion object {
        fun parseGeminiUsage(usageNode: JsonNode): LlmTokenUsage? {
            if (usageNode.isMissingNode || usageNode.isNull || !usageNode.isObject) return null
            val promptTokens = usageNode.path("promptTokenCount").asInt(0).coerceAtLeast(0)
            val completionTokens = usageNode.path("candidatesTokenCount").asInt(0).coerceAtLeast(0)
            val cachedTokens = usageNode.path("cachedContentTokenCount").asInt(0).coerceAtLeast(0)
            val reasoningTokens = usageNode.path("thoughtsTokenCount").asInt(0).coerceAtLeast(0)
            val cacheMiss = (promptTokens - cachedTokens).coerceAtLeast(0)
            if (promptTokens == 0 && completionTokens == 0 && cachedTokens == 0 && reasoningTokens == 0) return null
            return LlmTokenUsage(
                promptTokens = promptTokens,
                completionTokens = completionTokens,
                promptCacheHitTokens = cachedTokens,
                promptCacheMissTokens = cacheMiss,
                reasoningTokens = reasoningTokens,
            )
        }
    }
}

/**
 * OpenAI-compatible Chat Completions REST adapter for free-tier providers:
 * - OpenRouter (`:free` models / `openrouter/free`)
 * - NVIDIA NIM (`build.nvidia.com`, `integrate.api.nvidia.com/v1`)
 * - Groq (`api.groq.com/openai/v1`)
 */
class OpenAiCompatibleFreeLlmPort(
    private val endpoint: LlmProviderEndpoint,
    private val apiKeySupplier: () -> String?,
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build(),
    private val requestTimeout: Duration = Duration.ofSeconds(30),
) : FreeLlmPort {

    private val mapper: JsonMapper = JsonMapper.builder().build()

    private val completionsUri: URI = when (endpoint) {
        is LlmProviderEndpoint.OpenRouterFree -> URI.create("${endpoint.baseUrl.trimEnd('/')}/chat/completions")
        is LlmProviderEndpoint.NvidiaNimFree -> URI.create("${endpoint.baseUrl.trimEnd('/')}/chat/completions")
        is LlmProviderEndpoint.GroqFree -> URI.create("${endpoint.baseUrl.trimEnd('/')}/chat/completions")
        is LlmProviderEndpoint.DeepSeekApi -> URI.create("${endpoint.baseUrl.trimEnd('/')}/chat/completions")
        is LlmProviderEndpoint.ColabNinfer -> endpoint.resolvedChatCompletionsUri()
        is LlmProviderEndpoint.CustomOpenAiCompatible -> URI.create("${endpoint.baseUrl.trimEnd('/')}/chat/completions")
        else -> throw IllegalArgumentException(
            "OpenAiCompatibleFreeLlmPort only supports OpenRouterFree, NvidiaNimFree, GroqFree, DeepSeekApi, ColabNinfer, or CustomOpenAiCompatible",
        )
    }

    private val requiresAuthHeader: Boolean = when (endpoint) {
        is LlmProviderEndpoint.CustomOpenAiCompatible -> endpoint.requireApiKey
        else -> true
    }

    override val providerName: String get() = endpoint.providerName
    override val modelName: String get() = endpoint.model

    override fun complete(request: LlmCompletionRequest): LlmCompletionResponse {
        val apiKey = apiKeySupplier()?.takeIf { it.isNotBlank() }
        if (requiresAuthHeader && apiKey == null) {
            throw LlmProviderException(providerName, null, "$providerName API key is not configured")
        }

        val uri = completionsUri
        val effectiveMaxOutputTokens = if (endpoint is LlmProviderEndpoint.DeepSeekApi) {
            maxOf(request.maxOutputTokens, LlmProviderEndpoint.DeepSeekApi.MAX_OUTPUT_TOKENS)
        } else {
            request.maxOutputTokens
        }
        val payload = linkedMapOf<String, Any>(
            "model" to endpoint.model,
            "temperature" to request.temperature,
            "max_tokens" to effectiveMaxOutputTokens,
        )
        val supportsJsonObjectResponseFormat = when (endpoint) {
            is LlmProviderEndpoint.OpenRouterFree -> endpoint.supportsJsonObject
            is LlmProviderEndpoint.DeepSeekApi -> false
            else -> true
        }
        if (supportsJsonObjectResponseFormat) {
            payload["response_format"] = mapOf("type" to "json_object")
        }
        if (endpoint is LlmProviderEndpoint.DeepSeekApi) {
            if (request.reasoningEffort != null) {
                payload["reasoning_effort"] = request.reasoningEffort
            }
            if (!request.cacheRoutingKey.isNullOrBlank()) {
                payload["user_id"] = request.cacheRoutingKey
            }
        }
        if (endpoint is LlmProviderEndpoint.OpenRouterFree) {
            payload["provider"] = mapOf("sort" to "throughput", "allow_fallbacks" to true)
        }
        if (endpoint is LlmProviderEndpoint.CustomOpenAiCompatible || endpoint is LlmProviderEndpoint.OpenRouterFree) {
            if (!request.cacheRoutingKey.isNullOrBlank()) {
                payload["prompt_cache_key"] = request.cacheRoutingKey
            }
            if (!request.promptCacheRetention.isNullOrBlank()) {
                payload["prompt_cache_retention"] = request.promptCacheRetention
            }
        }
        payload["messages"] = listOf(
            mapOf("role" to "system", "content" to request.systemPrompt),
            mapOf("role" to "user", "content" to request.userPrompt),
        )
        val bodyBytes = mapper.writeValueAsString(payload).toByteArray(StandardCharsets.UTF_8)

        val builder = newJsonPostBuilder(uri, requestTimeout, bodyBytes)

        if (apiKey != null) {
            builder.header("Authorization", "Bearer $apiKey")
        }

        if (endpoint is LlmProviderEndpoint.OpenRouterFree) {
            builder.header("HTTP-Referer", "https://github.com/AIKitLLC/oss-maintainer-agent")
            builder.header("X-Title", "oss-maintainer-agent")
        }

        val response = try {
            httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
        } catch (e: Exception) {
            val rawError = e.message ?: e.javaClass.simpleName
            val scrubbedError = if (apiKey != null) rawError.replace(apiKey, "[REDACTED]") else rawError
            val safeError = Redactor.redact(scrubbedError)
            throw LlmProviderException(
                providerName,
                null,
                "$providerName HTTP request failed: $safeError",
                e,
            )
        }

        val responseText = response.body().use { readBoundedResponse(it, providerName) }
        if (response.statusCode() !in 200..299) {
            val scrubbedBody = if (apiKey != null) responseText.replace(apiKey, "[REDACTED]") else responseText
            val safeBody = Redactor.excerpt(scrubbedBody, 160)
            throw LlmProviderException(
                providerName,
                response.statusCode(),
                "$providerName returned HTTP ${response.statusCode()}: $safeBody",
            )
        }

        val root = try {
            mapper.readTree(responseText)
        } catch (e: Exception) {
            throw LlmProviderException(providerName, null, "$providerName returned invalid JSON", e)
        }
        val text = root.path("choices").path(0).path("message").path("content").asString("")
        if (text.isBlank()) {
            throw LlmProviderException(providerName, response.statusCode(), "$providerName returned empty choice content")
        }
        val usage = parseOpenAiUsage(root.path("usage"))
        return LlmCompletionResponse(text = text, provider = providerName, model = modelName, usage = usage)
    }

    internal companion object {
        fun parseOpenAiUsage(usageNode: tools.jackson.databind.JsonNode): LlmTokenUsage? {
            if (usageNode.isMissingNode || usageNode.isNull || !usageNode.isObject) return null
            val promptNode = usageNode.path("prompt_tokens")
            val inputNode = usageNode.path("input_tokens")
            val promptTokens = when {
                !promptNode.isMissingNode && !promptNode.isNull -> promptNode.asInt(0).coerceAtLeast(0)
                !inputNode.isMissingNode && !inputNode.isNull -> inputNode.asInt(0).coerceAtLeast(0)
                else -> 0
            }
            val completionNode = usageNode.path("completion_tokens")
            val outputNode = usageNode.path("output_tokens")
            val completionTokens = when {
                !completionNode.isMissingNode && !completionNode.isNull -> completionNode.asInt(0).coerceAtLeast(0)
                !outputNode.isMissingNode && !outputNode.isNull -> outputNode.asInt(0).coerceAtLeast(0)
                else -> 0
            }
            val dsHitNode = usageNode.path("prompt_cache_hit_tokens")
            val dsMissNode = usageNode.path("prompt_cache_miss_tokens")
            val oaiCachedNode = usageNode.path("prompt_tokens_details").path("cached_tokens")
            val inputCachedNode = usageNode.path("input_tokens_details").path("cached_tokens")
            val hasDs = !dsHitNode.isMissingNode && !dsHitNode.isNull
            val hasOai = !oaiCachedNode.isMissingNode && !oaiCachedNode.isNull
            val hasInputCached = !inputCachedNode.isMissingNode && !inputCachedNode.isNull
            val cacheHit = when {
                hasDs -> dsHitNode.asInt(0).coerceAtLeast(0)
                hasOai -> oaiCachedNode.asInt(0).coerceAtLeast(0)
                hasInputCached -> inputCachedNode.asInt(0).coerceAtLeast(0)
                else -> 0
            }
            val cacheMiss = when {
                !dsMissNode.isMissingNode && !dsMissNode.isNull -> dsMissNode.asInt(0).coerceAtLeast(0)
                hasOai || hasInputCached || hasDs -> (promptTokens - cacheHit).coerceAtLeast(0)
                else -> 0
            }
            val compReasoningNode = usageNode.path("completion_tokens_details").path("reasoning_tokens")
            val outReasoningNode = usageNode.path("output_tokens_details").path("reasoning_tokens")
            val reasoningTokens = when {
                !compReasoningNode.isMissingNode && !compReasoningNode.isNull -> compReasoningNode.asInt(0).coerceAtLeast(0)
                !outReasoningNode.isMissingNode && !outReasoningNode.isNull -> outReasoningNode.asInt(0).coerceAtLeast(0)
                else -> 0
            }
            if (promptTokens == 0 && completionTokens == 0 && cacheHit == 0 && cacheMiss == 0 && reasoningTokens == 0) return null
            return LlmTokenUsage(
                promptTokens = promptTokens,
                completionTokens = completionTokens,
                promptCacheHitTokens = cacheHit,
                promptCacheMissTokens = cacheMiss,
                reasoningTokens = reasoningTokens,
            )
        }
    }
}

/**
 * Fetches an OIDC identity token from the GCP metadata server for service-to-service
 * IAM authentication (e.g., Cloud Run Job -> private `--no-allow-unauthenticated` Cloud Run GPU service).
 */
class GcpMetadataIdTokenSupplier(
    private val audience: String,
    private val metadataBaseUrl: String = DEFAULT_METADATA_BASE_URL,
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build(),
) : () -> String? {

    init {
        validateHttpUrl("audience", audience)
        validateHttpUrl("metadataBaseUrl", metadataBaseUrl)
    }

    override fun invoke(): String? {
        val encodedAudience = java.net.URLEncoder.encode(audience, StandardCharsets.UTF_8)
        val uri = URI.create(
            "${metadataBaseUrl.trimEnd('/')}/computeMetadata/v1/instance/service-accounts/default/identity?audience=$encodedAudience",
        )
        val request = HttpRequest.newBuilder(uri)
            .GET()
            .timeout(Duration.ofSeconds(5))
            .header("Metadata-Flavor", "Google")
            .build()
        val response = try {
            httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream())
        } catch (e: Exception) {
            throw LlmProviderException(
                provider = "custom-openai",
                statusCode = null,
                message = "GCP metadata ID token fetch failed: ${Redactor.redact(e.message ?: e.javaClass.simpleName)}",
                cause = e,
            )
        }
        val body = response.body().use { readBoundedResponse(it, "gcp-metadata") }.trim()
        if (response.statusCode() !in 200..299 || body.isBlank()) {
            throw LlmProviderException(
                provider = "custom-openai",
                statusCode = response.statusCode(),
                message = "GCP metadata server returned HTTP ${response.statusCode()}",
            )
        }
        return body
    }

    companion object {
        const val DEFAULT_METADATA_BASE_URL = "http://metadata.google.internal"

        fun originOf(url: String): String {
            val uri = URI.create(url.trim())
            val portPart = if (uri.port != -1) ":${uri.port}" else ""
            return "${uri.scheme}://${uri.host}$portPart"
        }
    }
}

/** Builds a guarded, ordered free-tier / self-hosted provider chain solely from runtime environment variables. */
object FreeLlmProviders {

    val DEFAULT_ORDER = listOf("colab", "custom", "deepseek", "gemini", "vertex", "openrouter", "nvidia", "groq")

    private val COLAB_CONNECT_TIMEOUT: Duration = Duration.ofSeconds(3)
    private val COLAB_REQUEST_TIMEOUT: Duration = Duration.ofSeconds(15)
    private const val DEFAULT_CUSTOM_TIMEOUT_SEC = 90L
    private const val MIN_CUSTOM_TIMEOUT_SEC = 10L
    private const val MAX_CUSTOM_TIMEOUT_SEC = 180L

    fun fromEnv(
        gate: OutboundGate,
        dailyBudget: DailyBudgetGuard = DailyBudgetGuard(),
        env: (String) -> String? = System::getenv,
    ): FreeLlmPort? {
        val order = env("OSM_LLM_PROVIDERS")
            ?.split(",")
            ?.map { it.trim().lowercase() }
            ?.filter { it.isNotEmpty() }
            ?.ifEmpty { DEFAULT_ORDER }
            ?: DEFAULT_ORDER

        val ports = mutableListOf<FreeLlmPort>()
        for (name in order) {
            when (name) {
                "colab" -> {
                    val url = nonBlank(env, "OSM_COLAB_LLM_URL")
                    val key = nonBlank(env, "OSM_COLAB_LLM_API_KEY")
                    if (url != null && key != null) {
                        val model = nonBlank(env, "OSM_COLAB_LLM_MODEL") ?: LlmProviderEndpoint.ColabNinfer.DEFAULT_MODEL
                        val fastClient = HttpClient.newBuilder()
                            .connectTimeout(COLAB_CONNECT_TIMEOUT)
                            .followRedirects(HttpClient.Redirect.NEVER)
                            .build()
                        val raw = OpenAiCompatibleFreeLlmPort(
                            endpoint = LlmProviderEndpoint.ColabNinfer(baseUrl = url, model = model),
                            apiKeySupplier = { nonBlank(env, "OSM_COLAB_LLM_API_KEY") },
                            httpClient = fastClient,
                            requestTimeout = COLAB_REQUEST_TIMEOUT,
                        )
                        ports += GuardedLlmPort(raw, gate, dailyBudget)
                    }
                }
                "custom" -> {
                    val customBaseUrl = nonBlank(env, "OSM_CUSTOM_LLM_BASE_URL")
                    val customModel = nonBlank(env, "OSM_CUSTOM_LLM_MODEL")
                    if (customBaseUrl != null && customModel != null) {
                        val authMode = (nonBlank(env, "OSM_CUSTOM_LLM_AUTH_MODE") ?: "bearer").lowercase()
                        val timeoutSec = nonBlank(env, "OSM_CUSTOM_LLM_TIMEOUT_SEC")
                            ?.toLongOrNull()
                            ?.coerceIn(MIN_CUSTOM_TIMEOUT_SEC, MAX_CUSTOM_TIMEOUT_SEC)
                            ?: DEFAULT_CUSTOM_TIMEOUT_SEC
                        val (requireApiKey, supplier) = when (authMode) {
                            "none" -> false to { null }
                            "gcp-id-token" -> {
                                val audience = nonBlank(env, "OSM_CUSTOM_LLM_AUDIENCE")
                                    ?: GcpMetadataIdTokenSupplier.originOf(customBaseUrl)
                                true to GcpMetadataIdTokenSupplier(audience = audience)
                            }
                            else -> true to { nonBlank(env, "OSM_CUSTOM_LLM_API_KEY") }
                        }
                        if (!requireApiKey || authMode == "gcp-id-token" || nonBlank(env, "OSM_CUSTOM_LLM_API_KEY") != null) {
                            val raw = OpenAiCompatibleFreeLlmPort(
                                endpoint = LlmProviderEndpoint.CustomOpenAiCompatible(
                                    model = customModel,
                                    baseUrl = customBaseUrl,
                                    requireApiKey = requireApiKey,
                                ),
                                apiKeySupplier = supplier,
                                requestTimeout = Duration.ofSeconds(timeoutSec),
                            )
                            ports += GuardedLlmPort(raw, gate, dailyBudget)
                        }
                    }
                }
                "deepseek" -> {
                    val key = nonBlank(env, "DEEPSEEK_API_KEY")
                    if (key != null) {
                        val baseUrl = nonBlank(env, "OSM_DEEPSEEK_BASE_URL")
                            ?: nonBlank(env, "DEEPSEEK_BASE_URL")
                            ?: LlmProviderEndpoint.DeepSeekApi.DEFAULT_BASE_URL
                        val rawModels = nonBlank(env, "OSM_DEEPSEEK_MODELS")
                            ?: nonBlank(env, "OSM_DEEPSEEK_MODEL")
                            ?: nonBlank(env, "DEEPSEEK_MODEL")
                            ?: LlmProviderEndpoint.DeepSeekApi.DEFAULT_MODEL
                        val models = rawModels.split(",")
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .distinct()
                            .ifEmpty { listOf(LlmProviderEndpoint.DeepSeekApi.DEFAULT_MODEL) }
                        for (model in models) {
                            val raw = OpenAiCompatibleFreeLlmPort(
                                endpoint = LlmProviderEndpoint.DeepSeekApi(model = model, baseUrl = baseUrl),
                                apiKeySupplier = { nonBlank(env, "DEEPSEEK_API_KEY") },
                            )
                            ports += GuardedLlmPort(raw, gate, dailyBudget)
                        }
                    }
                }
                "gemini" -> {
                    val key = nonBlank(env, "GOOGLE_API_KEY") ?: nonBlank(env, "GEMINI_API_KEY")
                    if (key != null) {
                        val model = nonBlank(env, "OSM_GEMINI_MODEL") ?: LlmProviderEndpoint.GeminiApiFree.DEFAULT_MODEL
                        val raw = GoogleGenAiRestLlmPort(
                            endpoint = LlmProviderEndpoint.GeminiApiFree(model = model),
                            credentialSupplier = { nonBlank(env, "GOOGLE_API_KEY") ?: nonBlank(env, "GEMINI_API_KEY") },
                        )
                        ports += GuardedLlmPort(raw, gate, dailyBudget)
                    }
                }
                "vertex" -> {
                    val projectId = nonBlank(env, "GOOGLE_PROJECT_ID")
                    val token = nonBlank(env, "GOOGLE_VERTEX_ACCESS_TOKEN")
                    if (projectId != null && token != null) {
                        val location = nonBlank(env, "GOOGLE_LOCATION") ?: LlmProviderEndpoint.VertexAiGemini.DEFAULT_LOCATION
                        val model = nonBlank(env, "OSM_VERTEX_MODEL") ?: LlmProviderEndpoint.GeminiApiFree.DEFAULT_MODEL
                        val raw = GoogleGenAiRestLlmPort(
                            endpoint = LlmProviderEndpoint.VertexAiGemini(projectId = projectId, location = location, model = model),
                            credentialSupplier = { nonBlank(env, "GOOGLE_VERTEX_ACCESS_TOKEN") },
                        )
                        ports += GuardedLlmPort(raw, gate, dailyBudget)
                    }
                }
                "openrouter" -> {
                    if (nonBlank(env, "OPENROUTER_API_KEY") != null) {
                        val model = nonBlank(env, "OSM_OPENROUTER_MODEL") ?: LlmProviderEndpoint.OpenRouterFree.DEFAULT_MODEL
                        val raw = OpenAiCompatibleFreeLlmPort(
                            endpoint = LlmProviderEndpoint.OpenRouterFree(model = model),
                            apiKeySupplier = { nonBlank(env, "OPENROUTER_API_KEY") },
                        )
                        ports += GuardedLlmPort(raw, gate, dailyBudget)
                    }
                }
                "nvidia" -> {
                    if (nonBlank(env, "NVIDIA_API_KEY") != null) {
                        val model = nonBlank(env, "OSM_NVIDIA_MODEL") ?: LlmProviderEndpoint.NvidiaNimFree.DEFAULT_MODEL
                        val raw = OpenAiCompatibleFreeLlmPort(
                            endpoint = LlmProviderEndpoint.NvidiaNimFree(model = model),
                            apiKeySupplier = { nonBlank(env, "NVIDIA_API_KEY") },
                        )
                        ports += GuardedLlmPort(raw, gate, dailyBudget)
                    }
                }
                "groq" -> {
                    if (nonBlank(env, "GROQ_API_KEY") != null) {
                        val model = nonBlank(env, "OSM_GROQ_MODEL") ?: LlmProviderEndpoint.GroqFree.DEFAULT_MODEL
                        val raw = OpenAiCompatibleFreeLlmPort(
                            endpoint = LlmProviderEndpoint.GroqFree(model = model),
                            apiKeySupplier = { nonBlank(env, "GROQ_API_KEY") },
                        )
                        ports += GuardedLlmPort(raw, gate, dailyBudget)
                    }
                }
            }
        }
        return when (ports.size) {
            0 -> null
            1 -> ports.first()
            else -> FallbackFreeLlmPort(ports)
        }
    }

    private fun nonBlank(env: (String) -> String?, name: String): String? =
        env(name)?.takeIf { it.isNotBlank() }
}

private fun newJsonPostBuilder(
    uri: URI,
    timeout: Duration,
    bodyBytes: ByteArray,
): HttpRequest.Builder = HttpRequest.newBuilder(uri)
    .apply {
        // Avoid JDK HttpClient h2c Upgrade headers on plaintext http:// (uvicorn/h11 drops POST bodies on upgrade)
        if (uri.scheme.equals("http", ignoreCase = true)) {
            version(HttpClient.Version.HTTP_1_1)
        }
    }
    .POST(HttpRequest.BodyPublishers.ofByteArray(bodyBytes))
    .timeout(timeout)
    .header("Content-Type", "application/json")
    .header("Accept", "application/json")
    .header("User-Agent", "oss-maintainer-agent/0.1.0")
