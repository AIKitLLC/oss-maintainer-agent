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
import net.aikit.ossmaintainer.harness.OptimizerCliOptions
import net.aikit.ossmaintainer.harness.resolveArcadeOptimizerEndpoints
import net.aikit.ossmaintainer.llm.LlmCompletionRequest
import net.aikit.ossmaintainer.llm.LlmProviderEndpoint
import net.aikit.ossmaintainer.llm.OpenAiCompatibleFreeLlmPort
import net.aikit.ossmaintainer.llm.OpenRouterFreeCandidate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Path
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
}
