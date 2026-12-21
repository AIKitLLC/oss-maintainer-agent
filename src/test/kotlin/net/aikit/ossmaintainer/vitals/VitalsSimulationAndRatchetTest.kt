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
package net.aikit.ossmaintainer.vitals

import com.sun.net.httpserver.HttpServer
import net.aikit.ossmaintainer.harness.ArcadeCodeOptimizerAgent
import net.aikit.ossmaintainer.llm.GoogleGenAiRestLlmPort
import net.aikit.ossmaintainer.llm.LlmCompletionRequest
import net.aikit.ossmaintainer.llm.LlmProviderEndpoint
import net.aikit.ossmaintainer.llm.OpenAiCompatibleFreeLlmPort
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs

class VitalsSimulationAndRatchetTest {

    @Test
    fun `defines 20 vitals with 7 axes and 4 levels each summing to 1_00`() {
        assertEquals(20, AgentFrameworkVitals.DEFINITIONS.size)
        assertEquals(20, AgentFrameworkVitals.DEFINITIONS.map { it.id }.toSet().size)
        assertEquals(7, WeightedAxis.entries.size)
        assertEquals(4, VitalLevel.entries.size)
        assertTrue(abs(AgentFrameworkVitals.DEFINITIONS.sumOf { it.weight } - 1.0) < 1e-6)
        assertTrue(abs(WeightedAxis.entries.sumOf { it.weight } - 1.0) < 1e-6)
        assertTrue(abs(VitalLevel.entries.sumOf { it.weight } - 1.0) < 1e-6)
    }

    @Test
    fun `40-turn buildTurnPrompt simulation achieves at least 90 percent KV-prefix cache hit rate`() {
        val hitRate = VitalsSimulationRunner.simulatePrefixCacheHitRate(turns = 40)
        assertTrue(hitRate >= 90.0, "Expected >=90% KV-prefix cache hit rate, got $hitRate%")

        // Verify turn 1 vs turn 2 share the exact static prefix byte-for-byte
        val p1 = ArcadeCodeOptimizerAgent.renderTurnPrompt("TASK", emptyList(), 1, 40, 0, 15, true)
        val p2 = ArcadeCodeOptimizerAgent.renderTurnPrompt("TASK", listOf("### Turn 1\nobs"), 2, 40, 0, 15, true)
        val staticPrefix = p1.substringBefore("## Turn 1")
        assertTrue(p2.startsWith(staticPrefix), "Static prefix must stay byte-identical across turns")
        assertFalse(p2.contains("## Execution History ("))
        assertTrue(p2.contains("## Execution History\n"))
    }

    @Test
    fun `OpenAiCompatibleFreeLlmPort parses DeepSeek native and OpenAI cached token usage`() {
        val dsKey = listOf("ds", "usage", "test", "value").joinToString("-")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var call = 0
        server.createContext("/v1/chat/completions") { ex ->
            call++
            val body = if (call == 1) {
                """{"choices":[{"message":{"content":"{\"ok\":true}"}}],"usage":{"prompt_tokens":1000,"completion_tokens":120,"prompt_cache_hit_tokens":940,"prompt_cache_miss_tokens":60}}"""
            } else {
                """{"choices":[{"message":{"content":"{\"ok\":true}"}}],"usage":{"prompt_tokens":1000,"completion_tokens":80,"prompt_tokens_details":{"cached_tokens":910}}}"""
            }
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val port = OpenAiCompatibleFreeLlmPort(
                endpoint = LlmProviderEndpoint.DeepSeekApi(baseUrl = "http://127.0.0.1:${server.address.port}/v1"),
                apiKeySupplier = { dsKey },
            )
            val r1 = port.complete(LlmCompletionRequest("sys", "usr"))
            assertNotNull(r1.usage)
            assertEquals(1000, r1.usage!!.promptTokens)
            assertEquals(120, r1.usage!!.completionTokens)
            assertEquals(940, r1.usage!!.promptCacheHitTokens)
            assertEquals(60, r1.usage!!.promptCacheMissTokens)
            assertEquals(94.0, r1.usage!!.promptCacheHitRatePct, 0.01)

            val r2 = port.complete(LlmCompletionRequest("sys", "usr"))
            assertNotNull(r2.usage)
            assertEquals(910, r2.usage!!.promptCacheHitTokens)
            assertEquals(90, r2.usage!!.promptCacheMissTokens)
            assertEquals(91.0, r2.usage!!.promptCacheHitRatePct, 0.01)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `GoogleGenAiRestLlmPort parses Gemini usageMetadata cached and thoughts tokens`() {
        val mapper = tools.jackson.databind.json.JsonMapper.builder().build()
        val usage = GoogleGenAiRestLlmPort.parseGeminiUsage(
            mapper.readTree("""{"promptTokenCount":2000,"candidatesTokenCount":300,"cachedContentTokenCount":1600,"thoughtsTokenCount":120}"""),
        )
        assertNotNull(usage)
        assertEquals(2000, usage!!.promptTokens)
        assertEquals(300, usage.completionTokens)
        assertEquals(1600, usage.promptCacheHitTokens)
        assertEquals(400, usage.promptCacheMissTokens)
        assertEquals(120, usage.reasoningTokens)
        assertEquals(80.0, usage.promptCacheHitRatePct, 0.01)
    }

    @Test
    fun `monotonic ratchet passes on improvement and blocks composite or security vital regression`() {
        val repoRoot = Path.of(".").toAbsolutePath().normalize()
        val baseline = VitalsReportRenderer.fromJson(
            Files.readString(repoRoot.resolve("triage-state/vitals-baseline.json"), StandardCharsets.UTF_8),
        )
        val candidate = VitalsSimulationRunner.evaluateCandidate(
            VitalsSimulationRunner.CliOptions(repoRoot = repoRoot, runLabel = "unit-sim", commitSha = "abc1234"),
            baseline,
        )
        val pass = VitalsCalculator.evaluateRatchet(baseline, candidate, requireStrictIncrease = true)
        assertTrue(pass.passed, "Expected simulated improvement to pass ratchet: ${pass.violations}")
        assertTrue(candidate.compositeScore > baseline.compositeScore, "${candidate.compositeScore} <= ${baseline.compositeScore}")
        assertTrue(candidate.vitalById("V05")!!.score >= 90.0)
        assertEquals(96.0, candidate.vitalById("V14")!!.score)

        // Regress V05 -> composite drops below baseline -> BLOCK
        val regressedComposite = baseline.copy(
            vitals = baseline.vitals.map { if (it.id == "V05") it.copy(score = 10.0) else it },
            compositeScore = baseline.compositeScore - 0.72,
        )
        val blockComposite = VitalsCalculator.evaluateRatchet(baseline, regressedComposite)
        assertFalse(blockComposite.passed)
        assertTrue(blockComposite.violations.any { it.contains("Composite vital score regressed") })

        // Keep composite higher but regress critical security vital V17 -> BLOCK
        val regressedSec = candidate.copy(
            vitals = candidate.vitals.map { if (it.id == "V17") it.copy(score = 95.0) else it },
        )
        val blockSec = VitalsCalculator.evaluateRatchet(baseline, regressedSec)
        assertFalse(blockSec.passed)
        assertTrue(blockSec.violations.any { it.contains("V17") })
    }

    @Test
    fun `update-vitals-issue script enforces owned-repo lock and validates marker in dry-run`() {
        val tmpDir = Files.createTempDirectory("osm-vitals-script-")
        try {
            val bodyFile = tmpDir.resolve("body.md")
            Files.writeString(bodyFile, "${VitalsScorecard.TRACKER_MARKER}\n## Tracker\n", StandardCharsets.UTF_8)

            // Foreign / upstream repo MUST fail closed
            val blocked = ProcessBuilder(
                "bash",
                "scripts/update-vitals-issue.sh",
                "--repo",
                "embabel/embabel-agent",
                "--issue",
                "91",
                "--body-file",
                bodyFile.toString(),
                "--dry-run",
            ).redirectErrorStream(true).start()
            val blockedOut = blocked.inputStream.bufferedReader().readText()
            assertNotEquals(0, blocked.waitFor(), blockedOut)
            assertTrue(blockedOut.contains("Strictly locked"), blockedOut)

            // Owned repo dry-run MUST succeed
            val ok = ProcessBuilder(
                "bash",
                "scripts/update-vitals-issue.sh",
                "--repo",
                "AIKitLLC/oss-maintainer-agent",
                "--issue",
                "91",
                "--body-file",
                bodyFile.toString(),
                "--dry-run",
            ).redirectErrorStream(true).start()
            val okOut = ok.inputStream.bufferedReader().readText()
            assertEquals(0, ok.waitFor(), okOut)
            assertTrue(okOut.contains("[dry-run] Would update AIKitLLC/oss-maintainer-agent#91"), okOut)
        } finally {
            tmpDir.toFile().deleteRecursively()
        }
    }
}
