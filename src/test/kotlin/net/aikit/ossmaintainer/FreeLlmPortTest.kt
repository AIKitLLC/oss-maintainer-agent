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
package net.aikit.ossmaintainer

import com.sun.net.httpserver.HttpServer
import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.guard.DailyBudgetExceeded
import net.aikit.ossmaintainer.guard.DailyBudgetGuard
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.KillSwitchEngaged
import net.aikit.ossmaintainer.guard.OutboundGate
import net.aikit.ossmaintainer.guard.RateLimitExceeded
import net.aikit.ossmaintainer.guard.RateLimiter
import net.aikit.ossmaintainer.guard.Redactor
import net.aikit.ossmaintainer.llm.FallbackFreeLlmPort
import net.aikit.ossmaintainer.llm.FreeLlmPort
import net.aikit.ossmaintainer.llm.FreeLlmProviders
import net.aikit.ossmaintainer.llm.GcpMetadataIdTokenSupplier
import net.aikit.ossmaintainer.llm.GoogleGenAiRestLlmPort
import net.aikit.ossmaintainer.llm.GuardedLlmPort
import net.aikit.ossmaintainer.llm.LlmCompletionRequest
import net.aikit.ossmaintainer.llm.LlmCompletionResponse
import net.aikit.ossmaintainer.llm.LlmProviderEndpoint
import net.aikit.ossmaintainer.llm.LlmProviderException
import net.aikit.ossmaintainer.llm.OpenAiCompatibleFreeLlmPort
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicReference

class FreeLlmPortTest {

    private class MutableClock(private var now: Instant = Instant.parse("2026-12-05T12:00:00Z")) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
        override fun instant(): Instant = now
        fun advance(d: Duration) { now = now.plus(d) }
    }

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private val sampleReq = LlmCompletionRequest(systemPrompt = "classify", userPrompt = "issue text")

    @BeforeEach
    fun startServer() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @AfterEach
    fun stopServer() {
        server.stop(0)
    }

    @Test
    fun `OpenRouterFree structurally rejects non-free models to prevent accidental paid spend`() {
        assertEquals("openrouter/free", LlmProviderEndpoint.OpenRouterFree().model)
        assertEquals("meta-llama/llama-3.3-70b-instruct:free", LlmProviderEndpoint.OpenRouterFree("meta-llama/llama-3.3-70b-instruct:free").model)
        assertThrows<IllegalArgumentException> { LlmProviderEndpoint.OpenRouterFree("openai/gpt-4o") }
        assertThrows<IllegalArgumentException> { LlmProviderEndpoint.OpenRouterFree("anthropic/claude-sonnet-4") }
    }

    @Test
    fun `GoogleGenAiRestLlmPort sends Gemini API key via header, never query string, and parses candidate JSON`() {
        val seenHeader = AtomicReference<String?>()
        val seenQuery = AtomicReference<String?>()
        server.createContext("/v1beta/models/gemini-3.5-flash-lite:generateContent") { ex ->
            seenHeader.set(ex.requestHeaders.getFirst("x-goog-api-key"))
            seenQuery.set(ex.requestURI.rawQuery)
            val body = """
                {
                  "candidates": [
                    { "content": { "parts": [ { "text": "{\"kind\":\"BUG\",\"confidence\":0.95,\"rationale\":\"crash\"}" } ] } }
                  ]
                }
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        val port = GoogleGenAiRestLlmPort(
            endpoint = LlmProviderEndpoint.GeminiApiFree(baseUrl = baseUrl),
            credentialSupplier = { "AIzaSyA12345678901234567890123456789012" },
        )
        val res = port.complete(sampleReq)
        assertEquals("AIzaSyA12345678901234567890123456789012", seenHeader.get())
        assertNull(seenQuery.get())
        assertEquals("google-gemini-free", res.provider)
        assertTrue(res.text.contains("\"BUG\""))
    }

    @Test
    fun `GoogleGenAiRestLlmPort supports Vertex AI endpoint with Bearer auth`() {
        val seenAuth = AtomicReference<String?>()
        server.createContext("/v1/projects/aikit-demo/locations/us-central1/publishers/google/models/gemini-3.5-flash-lite:generateContent") { ex ->
            seenAuth.set(ex.requestHeaders.getFirst("Authorization"))
            val body = """{"candidates":[{"content":{"parts":[{"text":"{\"kind\":\"BUG\",\"confidence\":0.9}"}]}}]}"""
                .toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        val port = GoogleGenAiRestLlmPort(
            endpoint = LlmProviderEndpoint.VertexAiGemini(
                projectId = "aikit-demo",
                location = "us-central1",
                baseUrlOverride = baseUrl,
            ),
            credentialSupplier = { "ya29.fake-vertex-token" },
        )
        val res = port.complete(sampleReq)
        assertEquals("Bearer ya29.fake-vertex-token", seenAuth.get())
        assertEquals("google-vertex-ai", res.provider)
        assertTrue(res.text.contains("BUG"))
    }

    @Test
    fun `OpenAiCompatibleFreeLlmPort works with OpenRouter, NVIDIA NIM, and Groq format`() {
        val seenAuth = AtomicReference<String?>()
        val seenTitle = AtomicReference<String?>()
        server.createContext("/chat/completions") { ex ->
            seenAuth.set(ex.requestHeaders.getFirst("Authorization"))
            seenTitle.set(ex.requestHeaders.getFirst("X-Title"))
            val body = """{"choices":[{"message":{"content":"{\"kind\":\"DOCS_TEST_GAP\",\"confidence\":0.85,\"rationale\":\"missing test\"}"}}]}"""
                .toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        val port = OpenAiCompatibleFreeLlmPort(
            endpoint = LlmProviderEndpoint.OpenRouterFree(baseUrl = baseUrl),
            apiKeySupplier = { "sk-or-v1-1234567890abcdef1234567890" },
        )
        val res = port.complete(sampleReq)
        assertEquals("Bearer sk-or-v1-1234567890abcdef1234567890", seenAuth.get())
        assertEquals("oss-maintainer-agent", seenTitle.get())
        assertEquals("openrouter-free", res.provider)
        assertTrue(res.text.contains("DOCS_TEST_GAP"))
    }

    @Test
    fun `FallbackFreeLlmPort fails over on HTTP 429 but never swallows kill-switch or budget stops`() {
        val failing = object : FreeLlmPort {
            override val providerName = "google-gemini-free"
            override val modelName = "gemini-3.5-flash-lite"
            override fun complete(request: LlmCompletionRequest): LlmCompletionResponse =
                throw LlmProviderException(providerName, 429, "quota exceeded")
        }
        val succeeding = object : FreeLlmPort {
            override val providerName = "nvidia-nim-free"
            override val modelName = "meta/llama-3.3-70b-instruct"
            override fun complete(request: LlmCompletionRequest) =
                LlmCompletionResponse("""{"kind":"BUG","confidence":0.9}""", providerName, modelName)
        }

        val fallback = FallbackFreeLlmPort(listOf(failing, succeeding))
        val res = fallback.complete(sampleReq)
        assertEquals("nvidia-nim-free", res.provider)

        val killStop = object : FreeLlmPort {
            override val providerName = "first"
            override val modelName = "m"
            override fun complete(request: LlmCompletionRequest): LlmCompletionResponse = throw KillSwitchEngaged()
        }
        assertThrows<KillSwitchEngaged> { FallbackFreeLlmPort(listOf(killStop, succeeding)).complete(sampleReq) }

        val budgetStop = object : FreeLlmPort {
            override val providerName = "first"
            override val modelName = "m"
            override fun complete(request: LlmCompletionRequest): LlmCompletionResponse = throw DailyBudgetExceeded("cap")
        }
        assertThrows<DailyBudgetExceeded> { FallbackFreeLlmPort(listOf(budgetStop, succeeding)).complete(sampleReq) }
    }

    @Test
    fun `GuardedLlmPort enforces OutboundGate rate cap and DailyBudgetGuard UTC day reset`() {
        val clock = MutableClock()
        val off = KillSwitch(OssMaintainerSettings(), env = { null }, fileExists = { false })
        val gate = OutboundGate(off, RateLimiter(10, clock), Duration.ZERO, clock)
        val budget = DailyBudgetGuard(maxCallsPerDay = 2, clock = clock)
        val raw = object : FreeLlmPort {
            override val providerName = "stub"
            override val modelName = "stub"
            override fun complete(request: LlmCompletionRequest) = LlmCompletionResponse("{}", providerName, modelName)
        }
        val guarded = GuardedLlmPort(raw, gate, budget)

        guarded.complete(sampleReq)
        guarded.complete(sampleReq)
        assertThrows<DailyBudgetExceeded> { guarded.complete(sampleReq) }
        assertEquals(2, budget.usedToday())

        // Next UTC day resets daily counter
        clock.advance(Duration.ofHours(24))
        assertEquals(0, budget.usedToday())
        guarded.complete(sampleReq)
        assertEquals(1, budget.usedToday())
    }

    @Test
    fun `GuardedLlmPort respects OutboundGate per-minute cap`() {
        val clock = MutableClock()
        val off = KillSwitch(OssMaintainerSettings(), env = { null }, fileExists = { false })
        val gate = OutboundGate(off, RateLimiter(1, clock), Duration.ZERO, clock)
        val budget = DailyBudgetGuard(maxCallsPerDay = 10, clock = clock)
        val raw = object : FreeLlmPort {
            override val providerName = "stub"
            override val modelName = "stub"
            override fun complete(request: LlmCompletionRequest) = LlmCompletionResponse("{}", providerName, modelName)
        }
        val guarded = GuardedLlmPort(raw, gate, budget)
        guarded.complete(sampleReq)
        assertThrows<RateLimitExceeded> { guarded.complete(sampleReq) }
        // Blocked by rate limiter before daily budget was consumed
        assertEquals(1, budget.usedToday())
    }

    @Test
    fun `Redactor strips Google, NVIDIA, OpenRouter, Groq keys and query key params`() {
        val raw = "AIzaSyA12345678901234567890123456789012 nvapi-1234567890abcdefghijklm " +
            "sk-or-v1-abcdef0123456789abcdef0123456789 gsk_1234567890abcdefghijklm " +
            "https://generativelanguage.googleapis.com/v1beta/models?key=SECRET123&alt=json " +
            "x-goog-api-key: SUPERSECRET"
        val clean = Redactor.redact(raw)
        assertFalse(clean.contains("AIzaSy"))
        assertFalse(clean.contains("nvapi-"))
        assertFalse(clean.contains("sk-or-v1-"))
        assertFalse(clean.contains("gsk_"))
        assertFalse(clean.contains("SECRET123"))
        assertFalse(clean.contains("SUPERSECRET"))
        assertTrue(clean.contains("?key=[REDACTED]&alt=json"))
        assertTrue(clean.contains("x-goog-api-key: [REDACTED]"))
    }

    @Test
    fun `FreeLlmProviders returns null when no keys exist and builds ordered chain when env vars are set`() {
        val off = KillSwitch(OssMaintainerSettings(), env = { null }, fileExists = { false })
        val gate = OutboundGate.from(OssMaintainerSettings(), off)
        assertNull(FreeLlmProviders.fromEnv(gate, env = { null }))

        val chain = FreeLlmProviders.fromEnv(
            gate = gate,
            env = {
                when (it) {
                    "GOOGLE_API_KEY" -> "AIzaSyA12345678901234567890123456789012"
                    "OPENROUTER_API_KEY" -> "sk-or-v1-1234567890abcdef1234567890"
                    "NVIDIA_API_KEY" -> "nvapi-1234567890abcdefghijklm"
                    else -> null
                }
            },
        )
        assertNotNull(chain)
        assertEquals("google-gemini-free>openrouter-free>nvidia-nim-free", chain!!.providerName)
    }

    @Test
    fun `ColabNinfer sends Bearer auth, supports both v1 base and full completions URL, and parses JSON`() {
        val seenAuth = AtomicReference<String?>()
        val seenBody = AtomicReference<String?>()
        server.createContext("/v1/chat/completions") { ex ->
            seenAuth.set(ex.requestHeaders.getFirst("Authorization"))
            seenBody.set(ex.requestBody.readBytes().toString(StandardCharsets.UTF_8))
            val body = """{"choices":[{"message":{"content":"{\"kind\":\"BUG\",\"confidence\":0.96,\"rationale\":\"3x child query\"}"}}]}"""
                .toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        val portFromBase = OpenAiCompatibleFreeLlmPort(
            endpoint = LlmProviderEndpoint.ColabNinfer(baseUrl = "$baseUrl/v1"),
            apiKeySupplier = { "colab-secret-token-xyz-987654" },
        )
        val res1 = portFromBase.complete(sampleReq)
        assertEquals("Bearer colab-secret-token-xyz-987654", seenAuth.get())
        assertEquals("colab-ninfer", res1.provider)
        assertEquals("Qwen4-35B-A3B", res1.model)
        assertTrue(seenBody.get()!!.contains("\"Qwen4-35B-A3B\""))
        assertTrue(res1.text.contains("BUG"))

        val portFromFullUrl = OpenAiCompatibleFreeLlmPort(
            endpoint = LlmProviderEndpoint.ColabNinfer(baseUrl = "$baseUrl/v1/chat/completions", model = "Qwen4-35B-A3B"),
            apiKeySupplier = { "colab-secret-token-xyz-987654" },
        )
        val res2 = portFromFullUrl.complete(sampleReq)
        assertEquals("colab-ninfer", res2.provider)
        assertTrue(res2.text.contains("BUG"))
    }

    @Test
    fun `ColabNinfer redacts Bearer secret on HTTP 5xx and falls back cleanly on 5xx or timeout`() {
        val secret = "colab-custom-bearer-secret-99999"
        server.createContext("/v1/chat/completions") { ex ->
            val body = "upstream error echoing $secret".toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(502, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/slow/chat/completions") { ex ->
            Thread.sleep(400)
            val body = """{"choices":[{"message":{"content":"{}"}}]}""".toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        val colab502 = OpenAiCompatibleFreeLlmPort(
            endpoint = LlmProviderEndpoint.ColabNinfer(baseUrl = "$baseUrl/v1"),
            apiKeySupplier = { secret },
        )
        val ex502 = assertThrows<LlmProviderException> { colab502.complete(sampleReq) }
        assertEquals(502, ex502.statusCode)
        assertFalse(ex502.message!!.contains(secret))
        assertTrue(ex502.message!!.contains("[REDACTED]"))

        val colabTimeout = OpenAiCompatibleFreeLlmPort(
            endpoint = LlmProviderEndpoint.ColabNinfer(baseUrl = "$baseUrl/slow"),
            apiKeySupplier = { secret },
            requestTimeout = Duration.ofMillis(100),
        )
        val geminiFallback = object : FreeLlmPort {
            override val providerName = "google-gemini-free"
            override val modelName = "gemini-3.5-flash-lite"
            override fun complete(request: LlmCompletionRequest) =
                LlmCompletionResponse("""{"kind":"BUG","confidence":0.9}""", providerName, modelName)
        }

        assertEquals("google-gemini-free", FallbackFreeLlmPort(listOf(colab502, geminiFallback)).complete(sampleReq).provider)
        assertEquals("google-gemini-free", FallbackFreeLlmPort(listOf(colabTimeout, geminiFallback)).complete(sampleReq).provider)
    }

    @Test
    fun `FreeLlmProviders wires colab-ninfer first when OSM_COLAB_LLM_URL and API key are set`() {
        val off = KillSwitch(OssMaintainerSettings(), env = { null }, fileExists = { false })
        val gate = OutboundGate.from(OssMaintainerSettings(), off)
        val chain = FreeLlmProviders.fromEnv(
            gate = gate,
            env = {
                when (it) {
                    "OSM_COLAB_LLM_URL" -> "https://llm.example.invalid/v1/chat/completions"
                    "OSM_COLAB_LLM_API_KEY" -> "colab-bearer-token-12345"
                    "OSM_COLAB_LLM_MODEL" -> "Qwen4-35B-A3B"
                    "GOOGLE_API_KEY" -> "AIzaSyA12345678901234567890123456789012"
                    else -> null
                }
            },
        )
        assertNotNull(chain)
        assertEquals("colab-ninfer>google-gemini-free", chain!!.providerName)
        assertEquals("Qwen4-35B-A3B", chain.modelName)
    }

    @Test
    fun `CustomOpenAiCompatible supports bearer auth, keyless local endpoints, and priority ahead of Gemini`() {
        val seenAuth = AtomicReference<String?>()
        server.createContext("/v1/chat/completions") { ex ->
            seenAuth.set(ex.requestHeaders.getFirst("Authorization"))
            val body = """{"choices":[{"message":{"content":"{\"kind\":\"BUG\",\"confidence\":0.92,\"rationale\":\"custom model\"}"}}]}"""
                .toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        val off = KillSwitch(OssMaintainerSettings(), env = { null }, fileExists = { false })
        val gate = OutboundGate.from(OssMaintainerSettings(), off)

        // 1) Bearer auth + automatic priority ahead of Gemini
        val customWithFallback = FreeLlmProviders.fromEnv(
            gate = gate,
            env = {
                when (it) {
                    "OSM_CUSTOM_LLM_BASE_URL" -> "$baseUrl/v1"
                    "OSM_CUSTOM_LLM_MODEL" -> "custom-finetuned-v1"
                    "OSM_CUSTOM_LLM_API_KEY" -> "custom-secret-token"
                    "GOOGLE_API_KEY" -> "AIzaSyA12345678901234567890123456789012"
                    else -> null
                }
            },
        )
        assertNotNull(customWithFallback)
        assertEquals("custom-openai>google-gemini-free", customWithFallback!!.providerName)
        val res = customWithFallback.complete(sampleReq)
        assertEquals("custom-openai", res.provider)
        assertEquals("custom-finetuned-v1", res.model)
        assertEquals("Bearer custom-secret-token", seenAuth.get())

        // 2) Explicit auth_mode=none omits Authorization header
        seenAuth.set("stale")
        val keyless = FreeLlmProviders.fromEnv(
            gate = gate,
            env = {
                when (it) {
                    "OSM_CUSTOM_LLM_BASE_URL" -> "$baseUrl/v1"
                    "OSM_CUSTOM_LLM_MODEL" -> "local-model"
                    "OSM_CUSTOM_LLM_AUTH_MODE" -> "none"
                    else -> null
                }
            },
        )
        assertNotNull(keyless)
        val res2 = keyless!!.complete(sampleReq)
        assertEquals("custom-openai", res2.provider)
        assertNull(seenAuth.get())

        // 3) Rejects invalid URL scheme or traversal model name
        assertThrows<IllegalArgumentException> {
            LlmProviderEndpoint.CustomOpenAiCompatible(model = "../bad", baseUrl = "$baseUrl/v1")
        }
        assertThrows<IllegalArgumentException> {
            LlmProviderEndpoint.CustomOpenAiCompatible(model = "ok-model", baseUrl = "file:///etc/passwd")
        }
    }

    @Test
    fun `GcpMetadataIdTokenSupplier sends Metadata-Flavor header and extracts service origin audience`() {
        val seenFlavor = AtomicReference<String?>()
        val seenQuery = AtomicReference<String?>()
        server.createContext("/computeMetadata/v1/instance/service-accounts/default/identity") { ex ->
            seenFlavor.set(ex.requestHeaders.getFirst("Metadata-Flavor"))
            seenQuery.set(ex.requestURI.rawQuery)
            val body = "eyJhbGciOiJSUzI1NiJ9.mock-oidc-token".toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        val audience = GcpMetadataIdTokenSupplier.originOf("https://my-gpu-svc-uc.a.run.app/v1")
        assertEquals("https://my-gpu-svc-uc.a.run.app", audience)

        val supplier = GcpMetadataIdTokenSupplier(
            audience = audience,
            metadataBaseUrl = baseUrl,
        )
        assertEquals("eyJhbGciOiJSUzI1NiJ9.mock-oidc-token", supplier())
        assertEquals("Google", seenFlavor.get())
        assertEquals("audience=https%3A%2F%2Fmy-gpu-svc-uc.a.run.app", seenQuery.get())
    }

    @Test
    fun `plaintext http endpoints use HTTP 1_1 without h2c Upgrade headers`() {
        val seenUpgrade = AtomicReference<String?>()
        val seenH2Settings = AtomicReference<String?>()
        server.createContext("/colab/v1/chat/completions") { ex ->
            seenUpgrade.set(ex.requestHeaders.getFirst("Upgrade"))
            seenH2Settings.set(ex.requestHeaders.getFirst("HTTP2-Settings"))
            val bodyBytes = ex.requestBody.readAllBytes()
            val resp = if (bodyBytes.isEmpty()) {
                "{}".toByteArray(StandardCharsets.UTF_8)
            } else {
                """{"choices":[{"message":{"content":"{\"ok\":true}"}}]}""".toByteArray(StandardCharsets.UTF_8)
            }
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }

        val port = OpenAiCompatibleFreeLlmPort(
            endpoint = LlmProviderEndpoint.ColabNinfer(baseUrl = "$baseUrl/colab/v1", model = "Qwen/Qwen2.5-Coder-3B-Instruct"),
            apiKeySupplier = { "local-key" },
        )
        val res = port.complete(sampleReq)
        assertEquals("""{"ok":true}""", res.text)
        assertNull(seenUpgrade.get(), "plaintext http:// must not send Upgrade: h2c")
        assertNull(seenH2Settings.get(), "plaintext http:// must not send HTTP2-Settings")
    }
}
