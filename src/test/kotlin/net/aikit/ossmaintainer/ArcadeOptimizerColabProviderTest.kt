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

import net.aikit.ossmaintainer.harness.OptimizerCliOptions
import net.aikit.ossmaintainer.harness.DeadlineFreeLlmPort
import net.aikit.ossmaintainer.harness.DisableAfterFailureLlmPort
import net.aikit.ossmaintainer.harness.resolveArcadeOptimizerEndpoints
import net.aikit.ossmaintainer.harness.resolveColabTimeoutSec
import net.aikit.ossmaintainer.llm.LlmProviderEndpoint
import net.aikit.ossmaintainer.llm.FreeLlmPort
import net.aikit.ossmaintainer.llm.LlmCompletionRequest
import net.aikit.ossmaintainer.llm.LlmCompletionResponse
import net.aikit.ossmaintainer.llm.LlmProviderException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Duration

class ArcadeOptimizerColabProviderTest {

    private fun options(models: List<String> = listOf("gemini-3.5-flash", "gemini-2.5-flash")) =
        OptimizerCliOptions(targetDir = Path.of("."), models = models)

    @Test
    fun `colab-ninfer is preferred before the gemini fallback chain when configured`() {
        val env = mapOf(
            "OSM_COLAB_LLM_URL" to "https://llm.example.invalid/v1/chat/completions",
            "OSM_COLAB_LLM_API_KEY" to "colab-bearer-token-12345",
            "OSM_COLAB_LLM_MODEL" to "Qwen4-35B-A3B",
            "GEMINI_API_KEY" to "gemini-key",
        )

        val endpoints = resolveArcadeOptimizerEndpoints(options()) { env[it] }

        assertEquals(3, endpoints.size)
        val colab = endpoints[0] as LlmProviderEndpoint.ColabNinfer
        assertEquals("colab-ninfer", colab.providerName)
        assertEquals("Qwen4-35B-A3B", colab.model)
        assertEquals("https://llm.example.invalid/v1/chat/completions", colab.baseUrl)
        assertTrue(endpoints.drop(1).all { it is LlmProviderEndpoint.GeminiApiFree })
        assertEquals("gemini-3.5-flash", endpoints[1].model)
        assertEquals("gemini-2.5-flash", endpoints[2].model)
    }

    @Test
    fun `colab-only optimizer run is allowed without GEMINI_API_KEY`() {
        val env = mapOf(
            "OSM_COLAB_LLM_URL" to "https://llm.example.invalid/v1",
            "OSM_COLAB_LLM_API_KEY" to "colab-bearer-token-12345",
        )

        val endpoints = resolveArcadeOptimizerEndpoints(options()) { env[it] }

        assertEquals(1, endpoints.size)
        val colab = endpoints.single() as LlmProviderEndpoint.ColabNinfer
        assertEquals(LlmProviderEndpoint.ColabNinfer.DEFAULT_MODEL, colab.model)
        assertEquals("https://llm.example.invalid/v1", colab.baseUrl)
    }

    @Test
    fun `incomplete colab configuration falls back to gemini only`() {
        val env = mapOf(
            "OSM_COLAB_LLM_URL" to "https://llm.example.invalid/v1",
            "GEMINI_API_KEY" to "gemini-key",
        )

        val endpoints = resolveArcadeOptimizerEndpoints(options()) { env[it] }

        assertEquals(2, endpoints.size)
        assertFalse(endpoints.any { it is LlmProviderEndpoint.ColabNinfer })
        assertTrue(endpoints.all { it is LlmProviderEndpoint.GeminiApiFree })
    }

    @Test
    fun `no llm configuration fails fast with a clear message`() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            resolveArcadeOptimizerEndpoints(options()) { null }
        }
        assertTrue(error.message.orEmpty().contains("OSM_COLAB_LLM_URL"))
        assertTrue(error.message.orEmpty().contains("GEMINI_API_KEY"))
    }

    @Test
    fun `colab timeout defaults and clamps to 30-300 seconds`() {
        assertEquals(120L, resolveColabTimeoutSec { null })
        assertEquals(45L, resolveColabTimeoutSec { "45" })
        assertEquals(30L, resolveColabTimeoutSec { "1" })
        assertEquals(300L, resolveColabTimeoutSec { "9999" })
        assertEquals(120L, resolveColabTimeoutSec { "not-a-number" })
    }

    @Test
    fun `deadline port turns a stuck call into an LlmProviderException promptly`() {
        val stuck = object : FreeLlmPort {
            override val providerName: String = "colab-ninfer"
            override val modelName: String = "Qwen4-35B-A3B"
            override fun complete(request: LlmCompletionRequest): LlmCompletionResponse {
                Thread.sleep(10_000)
                throw AssertionError("unreachable")
            }
        }
        val port = DeadlineFreeLlmPort(stuck, Duration.ofMillis(100))
        val started = System.nanoTime()
        val error = assertThrows(LlmProviderException::class.java) {
            port.complete(LlmCompletionRequest(systemPrompt = "s", userPrompt = "u"))
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(error.message.orEmpty().contains("timed out"), error.message)
        assertTrue(elapsedMs < 2_000, "deadline should fire promptly, took ${elapsedMs}ms")
    }

    @Test
    fun `circuit breaker stops retrying colab after the first failure`() {
        var calls = 0
        val down = object : FreeLlmPort {
            override val providerName: String = "colab-ninfer"
            override val modelName: String = "Qwen4-35B-A3B"
            override fun complete(request: LlmCompletionRequest): LlmCompletionResponse {
                calls++
                throw LlmProviderException(providerName, 503, "down")
            }
        }
        val port = DisableAfterFailureLlmPort(down)
        assertThrows(LlmProviderException::class.java) { port.complete(LlmCompletionRequest("s", "u")) }
        val second = assertThrows(LlmProviderException::class.java) { port.complete(LlmCompletionRequest("s", "u")) }
        assertEquals(1, calls)
        assertTrue(second.message.orEmpty().contains("disabled after an earlier failure"), second.message)
    }
}
