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
import net.aikit.ossmaintainer.harness.DisableAfterFailureLlmPort
import net.aikit.ossmaintainer.harness.OptimizerCliOptions
import net.aikit.ossmaintainer.harness.resolveArcadeOptimizerEndpoints
import net.aikit.ossmaintainer.llm.FreeLlmPort
import net.aikit.ossmaintainer.llm.LlmCompletionRequest
import net.aikit.ossmaintainer.llm.LlmCompletionResponse
import net.aikit.ossmaintainer.llm.LlmProviderEndpoint
import net.aikit.ossmaintainer.llm.LlmProviderException
import net.aikit.ossmaintainer.llm.OpenAiCompatibleFreeLlmPort
import net.aikit.ossmaintainer.llm.OpenRouterFreeCandidate
import net.aikit.ossmaintainer.llm.OpenRouterFreeCatalog
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

class OpenRouterFreeCatalogTest {

    private fun options(
        models: List<String> = listOf("gemini-3.5-flash"),
        openRouterModels: String = "auto",
    ) = OptimizerCliOptions(
        targetDir = Path.of("."),
        models = models,
        openRouterModels = openRouterModels,
    )

    @Test
    fun `rankFromPayloads orders strictly by descending total volume, filters unsafe models, and appends router last`() {
        val modelsJson = """
            {
              "data": [
                {
                  "id": "openai/gpt-4o",
                  "canonical_slug": "openai/gpt-4o-20260101",
                  "context_length": 128000,
                  "supported_parameters": ["tools", "response_format"]
                },
                {
                  "id": "google/lyria-audio:free",
                  "canonical_slug": "google/lyria-audio",
                  "context_length": 16000,
                  "supported_parameters": ["temperature"]
                },
                {
                  "id": "~nvidia/nemotron-alias:free",
                  "canonical_slug": "nvidia/nemotron-3-ultra-550b-a55b",
                  "context_length": 1000000,
                  "supported_parameters": ["tools"]
                },
                {
                  "id": "z-ai/glm-5.3:free",
                  "canonical_slug": "z-ai/glm-5.3-20261201",
                  "context_length": 1048576,
                  "supported_parameters": ["tools", "response_format"]
                },
                {
                  "id": "nvidia/nemotron-3-ultra-550b-a55b:free",
                  "canonical_slug": "nvidia/nemotron-3-ultra-550b-a55b",
                  "context_length": 1000000,
                  "supported_parameters": ["tools"]
                },
                {
                  "id": "nvidia/nemotron-3.5-super-vl:free",
                  "canonical_slug": "nvidia/nemotron-3.5-super-vl",
                  "context_length": 1000000,
                  "supported_parameters": ["tools", "structured_outputs"]
                },
                {
                  "id": "acme/unranked-big-ctx:free",
                  "canonical_slug": "acme/unranked-big-ctx",
                  "context_length": 512000,
                  "supported_parameters": ["tools", "response_format"]
                },
                {
                  "id": "openrouter/free",
                  "canonical_slug": "openrouter/free",
                  "context_length": 200000,
                  "supported_parameters": ["tools", "response_format"]
                }
              ]
            }
        """.trimIndent()

        // Escaped Next.js RSC script format from openrouter.ai/rankings?view=week
        val rankingsHtml = """
            <script>self.__next_f.push([1,"[{\"model_permaslug\":\"z-ai/glm-5.3\",\"total_prompt_tokens\":2000000000000,\"total_completion_tokens\":433078517054},{\"model_permaslug\":\"nvidia/nemotron-3-ultra-550b-a55b:free\",\"total_prompt_tokens\":3000000000000,\"total_completion_tokens\":443007125579},{\"model_permaslug\":\"nvidia/nemotron-3.5-super-vl\",\"total_prompt_tokens\":2500000000000,\"total_completion_tokens\":404117535891}]"])</script>
        """.trimIndent()

        val ranked = OpenRouterFreeCatalog.rankFromPayloads(modelsJson, rankingsHtml, maxModels = 5)

        assertEquals(
            listOf(
                "nvidia/nemotron-3-ultra-550b-a55b:free",
                "nvidia/nemotron-3.5-super-vl:free",
                "z-ai/glm-5.3:free",
                "acme/unranked-big-ctx:free",
                "openrouter/free",
            ),
            ranked.map { it.modelId },
        )
        assertEquals(3_443_007_125_579L, ranked[0].totalVolumeTokens)
        assertFalse(ranked[0].supportsJsonObject)
        assertTrue(ranked[1].supportsJsonObject)
        assertTrue(ranked[2].supportsJsonObject)
        assertEquals(0L, ranked[3].totalVolumeTokens)
        assertEquals("openrouter/free", ranked.last().modelId)
    }

    @Test
    fun `parseExplicitModels enforces free-only spend invariant and preserves safe json defaults`() {
        val parsed = OpenRouterFreeCatalog.parseExplicitModels(
            "nvidia/nemotron-3-ultra-550b-a55b:free, nvidia/nemotron-3.5-super-vl:free, custom/new-model:free, openrouter/free",
        )
        assertEquals(4, parsed.size)
        assertFalse(parsed[0].supportsJsonObject)
        assertTrue(parsed[1].supportsJsonObject)
        assertFalse(parsed[2].supportsJsonObject)
        assertTrue(parsed[3].supportsJsonObject)

        assertThrows(IllegalArgumentException::class.java) {
            OpenRouterFreeCatalog.parseExplicitModels("nvidia/nemotron-3.5-super-vl:free,openai/gpt-4o")
        }
    }

    @Test
    fun `OpenAiCompatibleFreeLlmPort omits response_format only when OpenRouterFree disables json object mode`() {
        val lastBody = AtomicReference("")
        val lastTitle = AtomicReference("")
        val lastReferer = AtomicReference("")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            lastBody.set(exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8))
            lastTitle.set(exchange.requestHeaders.getFirst("X-Title").orEmpty())
            lastReferer.set(exchange.requestHeaders.getFirst("HTTP-Referer").orEmpty())
            val resp = """{"choices":[{"message":{"content":"{\"ok\":true}"}}]}""".toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(200, resp.size.toLong())
            exchange.responseBody.use { it.write(resp) }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}/v1"
            val noJsonPort = OpenAiCompatibleFreeLlmPort(
                endpoint = LlmProviderEndpoint.OpenRouterFree(
                    model = "nvidia/nemotron-3-ultra-550b-a55b:free",
                    baseUrl = baseUrl,
                    supportsJsonObject = false,
                ),
                apiKeySupplier = { "sk-or-test-key" },
            )
            noJsonPort.complete(LlmCompletionRequest("sys", "usr"))
            assertFalse(lastBody.get().contains("response_format"), "expected response_format omitted: ${lastBody.get()}")
            assertTrue(lastBody.get().contains("\"provider\":{\"sort\":\"throughput\",\"allow_fallbacks\":true}"), "expected provider routing: ${lastBody.get()}")
            assertEquals("oss-maintainer-agent", lastTitle.get())
            assertEquals("https://github.com/AIKitLLC/oss-maintainer-agent", lastReferer.get())

            val jsonPort = OpenAiCompatibleFreeLlmPort(
                endpoint = LlmProviderEndpoint.OpenRouterFree(
                    model = "nvidia/nemotron-3.5-super-vl:free",
                    baseUrl = baseUrl,
                    supportsJsonObject = true,
                ),
                apiKeySupplier = { "sk-or-test-key" },
            )
            jsonPort.complete(LlmCompletionRequest("sys", "usr"))
            assertTrue(lastBody.get().contains("\"response_format\""), "expected response_format present: ${lastBody.get()}")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `resolveArcadeOptimizerEndpoints prioritizes colab then openrouter volume chain then gemini`() {
        var catalogCalls = 0
        val fakeCatalog = listOf(
            OpenRouterFreeCandidate("nvidia/nemotron-3-ultra-550b-a55b:free", 3_443_007_125_579L, 1_000_000, supportsJsonObject = false),
            OpenRouterFreeCandidate("nvidia/nemotron-3.5-super-vl:free", 2_904_117_535_891L, 1_000_000, supportsJsonObject = true),
            OpenRouterFreeCandidate("openrouter/free", 0L, 200_000, supportsJsonObject = true),
        )
        val env = mapOf(
            "OSM_COLAB_LLM_URL" to "https://colab.example.invalid/v1",
            "OSM_COLAB_LLM_API_KEY" to "colab-token",
            "OPENROUTER_API_KEY" to "sk-or-test",
            "GEMINI_API_KEY" to "gemini-test",
        )
        val endpoints = resolveArcadeOptimizerEndpoints(
            options = options(),
            openRouterCatalogProvider = {
                catalogCalls++
                fakeCatalog
            },
        ) { env[it] }

        assertEquals(1, catalogCalls)
        assertEquals(5, endpoints.size)
        assertTrue(endpoints[0] is LlmProviderEndpoint.ColabNinfer)
        val firstOr = endpoints[1] as LlmProviderEndpoint.OpenRouterFree
        assertEquals("nvidia/nemotron-3-ultra-550b-a55b:free", firstOr.model)
        assertFalse(firstOr.supportsJsonObject)
        val secondOr = endpoints[2] as LlmProviderEndpoint.OpenRouterFree
        assertEquals("nvidia/nemotron-3.5-super-vl:free", secondOr.model)
        assertTrue(secondOr.supportsJsonObject)
        assertEquals("openrouter/free", endpoints[3].model)
        assertTrue(endpoints[4] is LlmProviderEndpoint.GeminiApiFree)
    }

    @Test
    fun `openrouter-only run works without GEMINI_API_KEY and explicit list skips live discovery`() {
        var catalogCalls = 0
        val env = mapOf("OPENROUTER_API_KEY" to "sk-or-test")
        val endpoints = resolveArcadeOptimizerEndpoints(
            options = options(openRouterModels = "z-ai/glm-5.3:free,openrouter/free"),
            openRouterCatalogProvider = {
                catalogCalls++
                error("should not invoke live catalog discovery")
            },
        ) { env[it] }

        assertEquals(0, catalogCalls)
        assertEquals(listOf("z-ai/glm-5.3:free", "openrouter/free"), endpoints.map { it.model })
        assertTrue(endpoints.all { it is LlmProviderEndpoint.OpenRouterFree })

        val cli = OptimizerCliOptions.parse(
            args = arrayOf("--target-dir=.", "--openrouter-models=z-ai/glm-5.3:free"),
            env = { null },
        )
        assertEquals("z-ai/glm-5.3:free", cli.openRouterModels)

        val noKeyErr = assertThrows(IllegalArgumentException::class.java) {
            resolveArcadeOptimizerEndpoints(options(), env = { null })
        }
        assertTrue(noKeyErr.message.orEmpty().contains("OPENROUTER_API_KEY"))
    }

    @Test
    fun `DisableAfterFailureLlmPort only trips circuit breaker on matching status codes`() {
        var attempts = 0
        var nextStatus: Int? = 503
        val flaky = object : FreeLlmPort {
            override val providerName: String = "openrouter-free"
            override val modelName: String = "z-ai/glm-5.3:free"
            override fun complete(request: LlmCompletionRequest): LlmCompletionResponse {
                attempts++
                throw LlmProviderException(providerName, nextStatus, "err $nextStatus")
            }
        }
        val port = DisableAfterFailureLlmPort(flaky, disableOn = { it.statusCode in setOf(400, 401, 402, 403, 404, 429) })

        assertThrows(LlmProviderException::class.java) { port.complete(LlmCompletionRequest("s", "u")) }
        nextStatus = null
        assertThrows(LlmProviderException::class.java) { port.complete(LlmCompletionRequest("s", "u")) }
        assertEquals(2, attempts)

        nextStatus = 429
        assertThrows(LlmProviderException::class.java) { port.complete(LlmCompletionRequest("s", "u")) }
        val disabled = assertThrows(LlmProviderException::class.java) { port.complete(LlmCompletionRequest("s", "u")) }
        assertEquals(3, attempts)
        assertTrue(disabled.message.orEmpty().contains("disabled after an earlier failure"))
    }

    @Test
    fun `DisableAfterFailureLlmPort cools down 429 temporarily and disables 404 permanently`() {
        var now = java.time.Instant.parse("2026-12-19T16:00:00Z")
        val mutableClock = object : java.time.Clock() {
            override fun getZone(): java.time.ZoneId = java.time.ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId): java.time.Clock = this
            override fun instant(): java.time.Instant = now
        }
        var attempts = 0
        var nextStatus = 429
        val flaky = object : FreeLlmPort {
            override val providerName: String = "openrouter-free"
            override val modelName: String = "z-ai/glm-5.3:free"
            override fun complete(request: LlmCompletionRequest): LlmCompletionResponse {
                attempts++
                if (nextStatus == 200) return LlmCompletionResponse("{\"ok\":true}", providerName, modelName)
                throw LlmProviderException(providerName, nextStatus, "err $nextStatus")
            }
        }
        val port = DisableAfterFailureLlmPort(
            delegate = flaky,
            disableOn = { it.statusCode in setOf(400, 401, 402, 403, 404) },
            cooldownOn = { it.statusCode == 429 },
            cooldownDuration = java.time.Duration.ofSeconds(90),
            clock = mutableClock,
        )

        assertThrows(LlmProviderException::class.java) { port.complete(LlmCompletionRequest("s", "u")) }
        assertEquals(1, attempts)
        val cooling = assertThrows(LlmProviderException::class.java) { port.complete(LlmCompletionRequest("s", "u")) }
        assertEquals(1, attempts)
        assertTrue(cooling.message.orEmpty().contains("in cooldown"), cooling.message)

        now = now.plusSeconds(91)
        nextStatus = 200
        assertEquals("{\"ok\":true}", port.complete(LlmCompletionRequest("s", "u")).text)
        assertEquals(2, attempts)

        nextStatus = 404
        assertThrows(LlmProviderException::class.java) { port.complete(LlmCompletionRequest("s", "u")) }
        now = now.plusSeconds(600)
        val dead = assertThrows(LlmProviderException::class.java) { port.complete(LlmCompletionRequest("s", "u")) }
        assertEquals(3, attempts)
        assertTrue(dead.message.orEmpty().contains("disabled after an earlier failure"), dead.message)
    }

    @Test
    fun `DisableAfterFailureLlmPort cools down null-status timeouts when cooldownOn matches null`() {
        var now = java.time.Instant.parse("2026-12-21T16:00:00Z")
        val mutableClock = object : java.time.Clock() {
            override fun getZone(): java.time.ZoneId = java.time.ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId): java.time.Clock = this
            override fun instant(): java.time.Instant = now
        }
        var attempts = 0
        var shouldTimeout = true
        val flaky = object : FreeLlmPort {
            override val providerName: String = "openrouter-free"
            override val modelName: String = "nvidia/nemotron-3.5-super-vl:free"
            override fun complete(request: LlmCompletionRequest): LlmCompletionResponse {
                attempts++
                if (shouldTimeout) throw LlmProviderException(providerName, null, "timed out after 45s")
                return LlmCompletionResponse("{\"ok\":true}", providerName, modelName)
            }
        }
        val port = DisableAfterFailureLlmPort(
            delegate = flaky,
            disableOn = { it.statusCode in setOf(400, 401, 402, 403, 404) },
            cooldownOn = { it.statusCode == null || it.statusCode in setOf(429, 502, 503, 504) },
            cooldownDuration = java.time.Duration.ofSeconds(180),
            clock = mutableClock,
        )
        assertThrows(LlmProviderException::class.java) { port.complete(LlmCompletionRequest("s", "u")) }
        assertEquals(1, attempts)
        val cooling = assertThrows(LlmProviderException::class.java) { port.complete(LlmCompletionRequest("s", "u")) }
        assertEquals(1, attempts)
        assertTrue(cooling.message.orEmpty().contains("timeout/transient"), cooling.message)
        now = now.plusSeconds(181)
        shouldTimeout = false
        assertEquals("{\"ok\":true}", port.complete(LlmCompletionRequest("s", "u")).text)
        assertEquals(2, attempts)
    }
}
