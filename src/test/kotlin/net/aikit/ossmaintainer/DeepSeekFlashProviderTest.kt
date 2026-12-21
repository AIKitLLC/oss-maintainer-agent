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

class DeepSeekFlashProviderTest {
    private fun options(deepseekModels: String = OptimizerCliOptions.DEFAULT_DEEPSEEK_MODELS) = OptimizerCliOptions(
        targetDir = Path.of("."),
        deepseekModels = deepseekModels,
    )

    @Test
    fun `DeepSeekApi defaults to deepseek-flash on api deepseek com`() {
        val endpoint = LlmProviderEndpoint.DeepSeekApi()
        assertEquals("deepseek", endpoint.providerName)
        assertEquals("deepseek-flash", endpoint.model)
        assertEquals("https://api.deepseek.com/v1", endpoint.baseUrl)
        assertEquals(262_144, LlmProviderEndpoint.DeepSeekApi.MAX_OUTPUT_TOKENS)
    }

    @Test
    fun `resolver puts DeepSeek Flash before OpenRouter and Gemini and honors OSM_DEEPSEEK_BASE_URL`() {
        val dsKey = listOf("ds", "env", "test", "value").joinToString("-")
        val orKey = listOf("or", "env", "test", "value").joinToString("-")
        val gemKey = listOf("gem", "env", "test", "value").joinToString("-")
        val env = mapOf(
            "DEEPSEEK_API_KEY" to dsKey,
            "OPENROUTER_API_KEY" to orKey,
            "GEMINI_API_KEY" to gemKey,
            "OSM_DEEPSEEK_BASE_URL" to "https://proxy.example.invalid/v1",
        )
        val endpoints = resolveArcadeOptimizerEndpoints(
            options = options(),
            openRouterCatalogProvider = {
                listOf(OpenRouterFreeCandidate("openrouter/free", 0L, 1000, supportsJsonObject = true))
            },
        ) { env[it] }

        assertTrue(endpoints[0] is LlmProviderEndpoint.DeepSeekApi)
        assertEquals("deepseek-flash", endpoints[0].model)
        assertEquals("https://proxy.example.invalid/v1", (endpoints[0] as LlmProviderEndpoint.DeepSeekApi).baseUrl)
        assertTrue(endpoints[1] is LlmProviderEndpoint.OpenRouterFree)
        assertTrue(endpoints.last() is LlmProviderEndpoint.GeminiApiFree)
    }

    @Test
    fun `cli accepts a deepseek model chain`() {
        val cli = OptimizerCliOptions.parse(
            args = arrayOf("--target-dir=.", "--deepseek-models=deepseek-flash,deepseek-reasoner"),
            env = { null },
        )
        assertEquals("deepseek-flash,deepseek-reasoner", cli.deepseekModels)
    }

    @Test
    fun `DeepSeek Chat Completions sends bearer key and omits json_object response_format`() {
        val lastBody = AtomicReference("")
        val lastAuth = AtomicReference("")
        val dsKey = listOf("ds", "wire", "test", "value").joinToString("-")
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
                endpoint = LlmProviderEndpoint.DeepSeekApi(baseUrl = "http://127.0.0.1:${server.address.port}/v1"),
                apiKeySupplier = { dsKey },
            )
            val response = port.complete(LlmCompletionRequest("sys", "usr"))
            assertEquals("{\"ok\":true}", response.text)
            assertEquals("Bearer $dsKey", lastAuth.get())
            assertTrue(lastBody.get().contains("\"model\":\"deepseek-flash\""))
            assertTrue(lastBody.get().contains("\"max_tokens\":262144"), "expected 256K max_tokens: ${lastBody.get()}")
            assertFalse(lastBody.get().contains("\"response_format\""), "DeepSeek Chat Completions json_object must be omitted")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `FreeLlmProviders places DeepSeek Flash first ahead of Gemini OpenRouter NVIDIA and Groq`() {
        val off = KillSwitch(OssMaintainerSettings(), env = { null }, fileExists = { false })
        val gate = OutboundGate.from(OssMaintainerSettings(), off)

        val fullEnv = mapOf(
            "DEEPSEEK_API_KEY" to listOf("deepseek", "env", "test", "value").joinToString("-"),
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
            "deepseek>google-gemini-free>google-vertex-ai>openrouter-free>nvidia-nim-free>groq-free",
            chain!!.providerName,
        )
        assertEquals("deepseek-flash", chain.modelName)
    }

    @Test
    fun `FreeLlmProviders supports OSM_DEEPSEEK_MODELS fallback chain with 262144 max_tokens and no response_format`() {
        val seenBodies = Collections.synchronizedList(mutableListOf<String>())
        val seenAuths = Collections.synchronizedList(mutableListOf<String>())
        val dsKey = listOf("ds", "chain", "test", "value").joinToString("-")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            val body = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            seenBodies.add(body)
            seenAuths.add(exchange.requestHeaders.getFirst("Authorization").orEmpty())
            val (status, respText) = if (body.contains("\"deepseek-flash\"")) {
                503 to """{"error":"overloaded"}"""
            } else {
                200 to """{"choices":[{"message":{"content":"{\"ok\":true,\"model\":\"deepseek-reasoner\"}"}}]}"""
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
                        "DEEPSEEK_API_KEY" -> dsKey
                        "DEEPSEEK_BASE_URL" -> "http://127.0.0.1:${server.address.port}/v1"
                        "OSM_DEEPSEEK_MODELS" -> "deepseek-flash,deepseek-reasoner"
                        else -> null
                    }
                },
            )
            assertNotNull(chain)
            assertEquals("deepseek>deepseek", chain!!.providerName)
            assertEquals("deepseek-flash", chain.modelName)

            val response = chain.complete(LlmCompletionRequest("sys", "usr"))
            assertEquals("deepseek", response.provider)
            assertEquals("deepseek-reasoner", response.model)
            assertEquals(2, seenBodies.size)
            assertEquals(listOf("Bearer $dsKey", "Bearer $dsKey"), seenAuths.toList())
            assertTrue(seenBodies[0].contains("\"model\":\"deepseek-flash\""))
            assertTrue(seenBodies[1].contains("\"model\":\"deepseek-reasoner\""))
            for (body in seenBodies) {
                assertTrue(body.contains("\"max_tokens\":262144"), "expected 256K max_tokens: $body")
                assertFalse(body.contains("\"response_format\""), "DeepSeek Chat Completions must omit response_format: $body")
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `DeepSeek sends reasoning_effort when specified and omits it when null`() {
        val seenBodies = Collections.synchronizedList(mutableListOf<String>())
        val dsKey = listOf("ds", "effort", "test", "value").joinToString("-")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            seenBodies.add(exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8))
            val resp = """{"choices":[{"message":{"content":"{\"ok\":true}"}}],"usage":{"input_tokens":500,"output_tokens":100,"input_tokens_details":{"cached_tokens":420},"output_tokens_details":{"reasoning_tokens":35}}}"""
                .toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(200, resp.size.toLong())
            exchange.responseBody.use { it.write(resp) }
        }
        server.start()
        try {
            val port = OpenAiCompatibleFreeLlmPort(
                endpoint = LlmProviderEndpoint.DeepSeekApi(baseUrl = "http://127.0.0.1:${server.address.port}/v1"),
                apiKeySupplier = { dsKey },
            )
            val rNull = port.complete(LlmCompletionRequest("sys", "usr"))
            assertFalse(seenBodies[0].contains("\"reasoning_effort\""), "expected reasoning_effort omitted: ${seenBodies[0]}")
            assertNotNull(rNull.usage)
            assertEquals(500, rNull.usage!!.promptTokens)
            assertEquals(100, rNull.usage!!.completionTokens)
            assertEquals(420, rNull.usage!!.promptCacheHitTokens)
            assertEquals(80, rNull.usage!!.promptCacheMissTokens)
            assertEquals(35, rNull.usage!!.reasoningTokens)

            port.complete(LlmCompletionRequest("sys", "usr", reasoningEffort = "low"))
            assertTrue(seenBodies[1].contains("\"reasoning_effort\":\"low\""), "expected reasoning_effort=low: ${seenBodies[1]}")
        } finally {
            server.stop(0)
        }
    }
}
