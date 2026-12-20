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
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.OutboundGate
import net.aikit.ossmaintainer.harness.OptimizerCliOptions
import net.aikit.ossmaintainer.harness.resolveArcadeOptimizerEndpoints
import net.aikit.ossmaintainer.llm.FreeLlmProviders
import net.aikit.ossmaintainer.llm.LlmCompletionRequest
import net.aikit.ossmaintainer.llm.LlmProviderEndpoint
import net.aikit.ossmaintainer.llm.OpenAiCompatibleFreeLlmPort
import net.aikit.ossmaintainer.llm.OpenRouterFreeCandidate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference

class MetaMuseProviderTest {
    private fun options(metaModels: String = OptimizerCliOptions.DEFAULT_META_MODELS) = OptimizerCliOptions(
        targetDir = Path.of("."),
        metaModels = metaModels,
    )

    @Test
    fun `MetaModelApi defaults to the cheapest Muse Ember 1_1 on api meta`() {
        val endpoint = LlmProviderEndpoint.MetaModelApi()
        assertEquals("meta-model-api", endpoint.providerName)
        assertEquals("muse-ember-1.1", endpoint.model)
        assertEquals("https://api.meta.ai/v1", endpoint.baseUrl)
        assertEquals(262_144, LlmProviderEndpoint.MetaModelApi.MAX_OUTPUT_TOKENS)
    }

    @Test
    fun `resolver puts Meta Muse before OpenRouter and Gemini and honors MODEL_API_KEY alias`() {
        val env = mapOf(
            "META_API_KEY" to "meta-test-key",
            "OPENROUTER_API_KEY" to "sk-or-test",
            "GEMINI_API_KEY" to "gemini-test",
        )
        val endpoints = resolveArcadeOptimizerEndpoints(
            options = options(),
            openRouterCatalogProvider = {
                listOf(OpenRouterFreeCandidate("openrouter/free", 0L, 1000, supportsJsonObject = true))
            },
        ) { env[it] }

        assertTrue(endpoints[0] is LlmProviderEndpoint.MetaModelApi)
        assertEquals("muse-ember-1.1", endpoints[0].model)
        assertTrue(endpoints[1] is LlmProviderEndpoint.OpenRouterFree)
        assertTrue(endpoints.last() is LlmProviderEndpoint.GeminiApiFree)

        val aliasOnly = resolveArcadeOptimizerEndpoints(options(), env = { env[it] })
        assertTrue(aliasOnly.first() is LlmProviderEndpoint.MetaModelApi)
        val viaAlias = resolveArcadeOptimizerEndpoints(options(), env = { if (it == "MODEL_API_KEY") "alias-key" else null })
        assertTrue(viaAlias.single() is LlmProviderEndpoint.MetaModelApi)
        assertEquals("muse-ember-1.1", viaAlias.single().model)
    }

    @Test
    fun `cli accepts a meta model chain`() {
        val cli = OptimizerCliOptions.parse(
            args = arrayOf("--target-dir=.", "--meta-models=muse-ember-1.1,muse-ember-1.0"),
            env = { null },
        )
        assertEquals("muse-ember-1.1,muse-ember-1.0", cli.metaModels)
    }

    @Test
    fun `Meta Chat Completions sends bearer key and omits json_object response_format`() {
        val lastBody = AtomicReference("")
        val lastAuth = AtomicReference("")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            lastBody.set(exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8))
            lastAuth.set(exchange.requestHeaders.getFirst("Authorization").orEmpty())
            val resp = """{"choices":[{"message":{"content":"{\"ok\":true}"}}]}""".toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(200, resp.size.toLong())
            exchange.responseBody.use { it.write(resp) }
        }
        server.start()
        try {
            val port = OpenAiCompatibleFreeLlmPort(
                endpoint = LlmProviderEndpoint.MetaModelApi(baseUrl = "http://127.0.0.1:${server.address.port}/v1"),
                apiKeySupplier = { "meta-test-key" },
            )
            val response = port.complete(LlmCompletionRequest("sys", "usr"))
            assertEquals("{\"ok\":true}", response.text)
            assertEquals("Bearer meta-test-key", lastAuth.get())
            assertTrue(lastBody.get().contains("\"model\":\"muse-ember-1.1\""))
            assertTrue(lastBody.get().contains("\"max_tokens\":262144"), "expected 256K max_tokens: ${lastBody.get()}")
            assertFalse(lastBody.get().contains("\"response_format\""), "Meta Chat Completions json_object must be omitted")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `FreeLlmProviders places Meta Muse first ahead of Gemini OpenRouter NVIDIA and Groq`() {
        val off = KillSwitch(OssMaintainerSettings(), env = { null }, fileExists = { false })
        val gate = OutboundGate.from(OssMaintainerSettings(), off)

        val metaKey = listOf("meta", "env", "test", "value").joinToString("-")
        val fullEnv = mapOf(
            "META_API_KEY" to metaKey,
            "GOOGLE_API_KEY" to listOf("google", "env", "test", "value").joinToString("-"),
            "GOOGLE_PROJECT_ID" to "demo-proj",
            "GOOGLE_VERTEX_ACCESS_TOKEN" to listOf("vertex", "env", "test", "value").joinToString("-"),
            "OPENROUTER_API_KEY" to listOf("openrouter", "env", "test", "value").joinToString("-"),
            "NVIDIA_API_KEY" to listOf("nvidia", "env", "test", "value").joinToString("-"),
            "GROQ_API_KEY" to listOf("groq", "env", "test", "value").joinToString("-"),
        )
        val chain = FreeLlmProviders.fromEnv(gate = gate, env = { fullEnv[it] })
        assertNotNull(chain)
        assertEquals(
            "meta-model-api>google-gemini-free>google-vertex-ai>openrouter-free>nvidia-nim-free>groq-free",
            chain!!.providerName,
        )
        assertEquals("muse-ember-1.1", chain.modelName)

        // MODEL_API_KEY alias works and explicit "meta-model-api" provider name resolves cleanly
        val aliasChain = FreeLlmProviders.fromEnv(
            gate = gate,
            env = {
                when (it) {
                    "OSM_LLM_PROVIDERS" -> "meta-model-api,groq"
                    "MODEL_API_KEY" -> listOf("alias", "env", "test", "value").joinToString("-")
                    "GROQ_API_KEY" -> listOf("groq", "env", "test", "value").joinToString("-")
                    else -> null
                }
            },
        )
        assertNotNull(aliasChain)
        assertEquals("meta-model-api>groq-free", aliasChain!!.providerName)
        assertEquals("muse-ember-1.1", aliasChain.modelName)
    }

    @Test
    fun `FreeLlmProviders supports OSM_META_MODELS fallback chain with 262144 max_tokens and no response_format`() {
        val seenBodies = Collections.synchronizedList(mutableListOf<String>())
        val seenAuths = Collections.synchronizedList(mutableListOf<String>())
        val aliasKey = listOf("model", "alias", "test", "value").joinToString("-")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            val body = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            seenBodies.add(body)
            seenAuths.add(exchange.requestHeaders.getFirst("Authorization").orEmpty())
            val (status, respText) = if (body.contains("\"muse-ember-1.1\"")) {
                503 to """{"error":"overloaded"}"""
            } else {
                200 to """{"choices":[{"message":{"content":"{\"ok\":true,\"model\":\"muse-ember-1.0\"}"}}]}"""
            }
            val resp = respText.toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(status, resp.size.toLong())
            exchange.responseBody.use { it.write(resp) }
        }
        server.start()
        try {
            val off = KillSwitch(OssMaintainerSettings(), env = { null }, fileExists = { false })
            val gate = OutboundGate.from(OssMaintainerSettings(), off)
            val chain = FreeLlmProviders.fromEnv(
                gate = gate,
                env = {
                    when (it) {
                        "MODEL_API_KEY" -> aliasKey
                        "OSM_META_BASE_URL" -> "http://127.0.0.1:${server.address.port}/v1"
                        "OSM_META_MODELS" -> "muse-ember-1.1,muse-ember-1.0"
                        else -> null
                    }
                },
            )
            assertNotNull(chain)
            assertEquals("meta-model-api>meta-model-api", chain!!.providerName)
            assertEquals("muse-ember-1.1", chain.modelName)

            val response = chain.complete(LlmCompletionRequest("sys", "usr"))
            assertEquals("meta-model-api", response.provider)
            assertEquals("muse-ember-1.0", response.model)
            assertEquals(2, seenBodies.size)
            assertEquals(listOf("Bearer $aliasKey", "Bearer $aliasKey"), seenAuths.toList())
            assertTrue(seenBodies[0].contains("\"model\":\"muse-ember-1.1\""))
            assertTrue(seenBodies[1].contains("\"model\":\"muse-ember-1.0\""))
            for (body in seenBodies) {
                assertTrue(body.contains("\"max_tokens\":262144"), "expected 256K max_tokens: $body")
                assertFalse(body.contains("\"response_format\""), "Meta Chat Completions must omit response_format: $body")
            }
        } finally {
            server.stop(0)
        }
    }
}
