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
package net.aikit.ossmaintainer.config

import com.sun.net.httpserver.HttpServer
import net.aikit.ossmaintainer.llm.LlmCompletionRequest
import net.aikit.ossmaintainer.llm.LlmProviderEndpoint
import net.aikit.ossmaintainer.llm.OpenAiCompatibleFreeLlmPort
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.Collections

class CacheAndCompactionSettingsTest {

    private val mapper = JsonMapper.builder().build()

    @Test
    fun `OssMaintainerSettings exposes safe defaults and env overrides for prompt caching and context compaction`() {
        val defaults = OssMaintainerSettings()
        assertTrue(defaults.promptCaching.enabled)
        assertNull(defaults.promptCaching.promptCacheRetention)
        assertEquals("osm", defaults.promptCaching.promptCacheKeyPrefix)
        assertEquals("osm-embabel-agent", defaults.promptCaching.routingKeyFor("AIKitLLC/embabel-agent"))
        assertEquals("osm-perf-embabel-agent", defaults.promptCaching.routingKeyFor("AIKitLLC/embabel-agent", "perf"))
        assertTrue(defaults.contextCompaction.enabled)
        assertEquals(240_000, defaults.contextCompaction.maxHistoryChars)
        assertEquals(4, defaults.contextCompaction.keepRecentTurns)

        val env = mapOf(
            "OSM_PROMPT_CACHE_ENABLED" to "true",
            "OSM_PROMPT_CACHE_RETENTION" to "24h",
            "OSM_PROMPT_CACHE_KEY_PREFIX" to "osm-prod",
            "OSM_CONTEXT_COMPACT_ENABLED" to "false",
            "OSM_CONTEXT_COMPACT_MAX_CHARS" to "64000",
            "OSM_CONTEXT_COMPACT_KEEP_RECENT" to "6",
        )
        val fromEnv = OssMaintainerSettings.fromEnv(env = { env[it] }, home = "/tmp")
        assertTrue(fromEnv.promptCaching.enabled)
        assertEquals("24h", fromEnv.promptCaching.promptCacheRetention)
        assertEquals("24h", fromEnv.promptCaching.effectiveRetention())
        assertEquals("osm-prod", fromEnv.promptCaching.promptCacheKeyPrefix)
        assertEquals("osm-prod-embabel-agent", fromEnv.promptCaching.routingKeyFor("AIKitLLC/embabel-agent"))
        assertFalse(fromEnv.contextCompaction.enabled)
        assertEquals(64_000, fromEnv.contextCompaction.maxHistoryChars)
        assertEquals(6, fromEnv.contextCompaction.keepRecentTurns)

        val disabled = PromptCachingSettings(enabled = false, promptCacheRetention = "24h")
        assertNull(disabled.effectiveRetention())
        assertNull(disabled.routingKeyFor("AIKitLLC/embabel-agent"))
    }

    @Test
    fun `invalid prompt caching or context compaction settings fail closed`() {
        assertThrows(IllegalArgumentException::class.java) {
            OssMaintainerSettings(promptCaching = PromptCachingSettings(promptCacheRetention = "1h"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            OssMaintainerSettings(promptCaching = PromptCachingSettings(promptCacheKeyPrefix = "bad prefix"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            OssMaintainerSettings(contextCompaction = ContextCompactionSettings(maxHistoryChars = 100))
        }
        assertThrows(IllegalArgumentException::class.java) {
            OssMaintainerSettings(contextCompaction = ContextCompactionSettings(keepRecentTurns = 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            OssMaintainerSettings.fromEnv(env = { if (it == "OSM_CONTEXT_COMPACT_MAX_CHARS") "not-int" else null })
        }
        assertThrows(IllegalArgumentException::class.java) {
            OssMaintainerSettings.fromEnv(env = { if (it == "OSM_PROMPT_CACHE_RETENTION") "7d" else null })
        }
        assertThrows(IllegalArgumentException::class.java) {
            LlmCompletionRequest("sys", "usr", promptCacheRetention = "invalid")
        }
    }

    @Test
    fun `OpenAiCompatibleFreeLlmPort wires optional promptCacheRetention and cacheRoutingKey without breaking unset requests`() {
        val seenBodies = Collections.synchronizedList(mutableListOf<String>())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { ex ->
            seenBodies.add(ex.requestBody.readBytes().toString(StandardCharsets.UTF_8))
            val resp = """{"choices":[{"message":{"content":"{\"ok\":true}"}}]}""".toByteArray(StandardCharsets.UTF_8)
            exchangeWrite(ex, resp)
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}/v1"

            // 1. CustomOpenAiCompatible (OpenAI-compatible): unset omits fields; set emits prompt_cache_key & prompt_cache_retention
            val openAiPort = OpenAiCompatibleFreeLlmPort(
                endpoint = LlmProviderEndpoint.CustomOpenAiCompatible(model = "gpt-5", baseUrl = baseUrl),
                apiKeySupplier = { "sk-test-openai" },
            )
            openAiPort.complete(LlmCompletionRequest("sys", "usr"))
            val unsetOpenAi = mapper.readTree(seenBodies.last())
            assertFalse(unsetOpenAi.has("prompt_cache_key"))
            assertFalse(unsetOpenAi.has("prompt_cache_retention"))
            assertFalse(unsetOpenAi.has("user_id"))

            openAiPort.complete(
                LlmCompletionRequest(
                    systemPrompt = "sys",
                    userPrompt = "usr",
                    cacheRoutingKey = "osm-embabel-agent",
                    promptCacheRetention = "24h",
                ),
            )
            val setOpenAi = mapper.readTree(seenBodies.last())
            assertEquals("osm-embabel-agent", setOpenAi.path("prompt_cache_key").asString())
            assertEquals("24h", setOpenAi.path("prompt_cache_retention").asString())

            // 2. OpenRouterFree: unset omits fields; set emits prompt_cache_key & prompt_cache_retention
            val openRouterPort = OpenAiCompatibleFreeLlmPort(
                endpoint = LlmProviderEndpoint.OpenRouterFree(model = "openrouter/free", baseUrl = baseUrl),
                apiKeySupplier = { "sk-or-test" },
            )
            openRouterPort.complete(LlmCompletionRequest("sys", "usr"))
            val unsetOr = mapper.readTree(seenBodies.last())
            assertFalse(unsetOr.has("prompt_cache_key"))
            assertFalse(unsetOr.has("prompt_cache_retention"))

            openRouterPort.complete(
                LlmCompletionRequest(
                    systemPrompt = "sys",
                    userPrompt = "usr",
                    cacheRoutingKey = "osm-spring-ai",
                    promptCacheRetention = "in_memory",
                ),
            )
            val setOr = mapper.readTree(seenBodies.last())
            assertEquals("osm-spring-ai", setOr.path("prompt_cache_key").asString())
            assertEquals("in_memory", setOr.path("prompt_cache_retention").asString())

            // 3. DeepSeekApi: unset omits user_id & prompt_cache_*; set emits user_id and omits prompt_cache_retention
            val deepSeekPort = OpenAiCompatibleFreeLlmPort(
                endpoint = LlmProviderEndpoint.DeepSeekApi(baseUrl = baseUrl),
                apiKeySupplier = { "ds-test" },
            )
            deepSeekPort.complete(LlmCompletionRequest("sys", "usr"))
            val unsetDs = mapper.readTree(seenBodies.last())
            assertFalse(unsetDs.has("user_id"))
            assertFalse(unsetDs.has("prompt_cache_key"))
            assertFalse(unsetDs.has("prompt_cache_retention"))

            deepSeekPort.complete(
                LlmCompletionRequest(
                    systemPrompt = "sys",
                    userPrompt = "usr",
                    cacheRoutingKey = "osm-embabel-agent",
                    promptCacheRetention = "24h",
                ),
            )
            val setDs = mapper.readTree(seenBodies.last())
            assertEquals("osm-embabel-agent", setDs.path("user_id").asString())
            assertFalse(setDs.has("prompt_cache_key"))
            assertFalse(setDs.has("prompt_cache_retention"))
        } finally {
            server.stop(0)
        }
    }

    private fun exchangeWrite(ex: com.sun.net.httpserver.HttpExchange, bytes: ByteArray) {
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }
}
