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
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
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
    fun `40-turn full prefix simulation achieves at least 95 percent KV-prefix cache hit rate`() {
        val hitRate = VitalsSimulationRunner.simulatePrefixCacheHitRate(turns = 40)
        assertTrue(hitRate >= 95.0, "Expected >=95% KV-prefix cache hit rate, got $hitRate%")

        // Verify turn 1 vs turn 2 share the exact static prefix including JSON format contract
        val p1 = ArcadeCodeOptimizerAgent.renderTurnPrompt("TASK", emptyList(), 1, 40, 0, 50, true)
        val p2 = ArcadeCodeOptimizerAgent.renderTurnPrompt("TASK", listOf("### Turn 1\nobs"), 2, 40, 0, 50, true)
        val staticPrefix = p1.substringBefore("Turn 1/40")
        assertTrue(p2.startsWith(staticPrefix), "Static prefix must stay byte-identical across turns")
        assertTrue(staticPrefix.contains("Return strictly ONE raw JSON object"))
        assertFalse(p2.contains("## Execution History ("))
        assertTrue(p2.contains("## Execution History\n"))
        assertTrue(p2.lines().last { it.isNotBlank() }.startsWith("Turn 2/40 | edits=0/50"))
    }

    @Test
    fun `unchanged-read deduplication emits cache-ref and invalidates after mutating file`() {
        val cache = mutableMapOf<String, Pair<Int, String>>()
        val largeContent = "fun foo() = 42\n".repeat(120)
        val first = ArcadeCodeOptimizerAgent.deduplicateReadObservation(cache, "A.kt:1-120", "A.kt", 1, largeContent)
        assertEquals(largeContent, first)

        val second = ArcadeCodeOptimizerAgent.deduplicateReadObservation(cache, "A.kt:1-120", "A.kt", 3, largeContent)
        assertEquals("[cache-ref: A.kt unchanged since Turn 1]", second)
        assertTrue(second.length < largeContent.length / 20)

        ArcadeCodeOptimizerAgent.invalidateReadCache(cache, listOf("A.kt"))
        val third = ArcadeCodeOptimizerAgent.deduplicateReadObservation(cache, "A.kt:1-120", "A.kt", 5, largeContent)
        assertEquals(largeContent, third)
    }

    @Test
    fun `DeepSeek sends user_id KV routing key and parses DeepSeek OpenAI and Gemini cache usage`() {
        val dsKey = listOf("ds", "usage", "test", "value").joinToString("-")
        val lastRequestBody = AtomicReference("")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var call = 0
        server.createContext("/v1/chat/completions") { ex ->
            lastRequestBody.set(ex.requestBody.readBytes().toString(StandardCharsets.UTF_8))
            call++
            val body = if (call == 1) {
                """{"choices":[{"message":{"content":"{\"ok\":true}"}}],"usage":{"prompt_tokens":1000,"completion_tokens":120,"prompt_cache_hit_tokens":960,"prompt_cache_miss_tokens":40}}"""
            } else {
                """{"choices":[{"message":{"content":"{\"ok\":true}"}}],"usage":{"prompt_tokens":1000,"completion_tokens":80,"prompt_tokens_details":{"cached_tokens":955}}}"""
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
            val r1 = port.complete(LlmCompletionRequest("sys", "usr", cacheRoutingKey = "osm-embabel-agent"))
            assertTrue(lastRequestBody.get().contains("\"user_id\":\"osm-embabel-agent\""), lastRequestBody.get())
            assertNotNull(r1.usage)
            assertEquals(960, r1.usage!!.promptCacheHitTokens)
            assertEquals(40, r1.usage!!.promptCacheMissTokens)
            assertEquals(96.0, r1.usage!!.promptCacheHitRatePct, 0.01)

            val r2 = port.complete(LlmCompletionRequest("sys", "usr", cacheRoutingKey = "osm-embabel-agent"))
            assertNotNull(r2.usage)
            assertEquals(955, r2.usage!!.promptCacheHitTokens)
            assertEquals(45, r2.usage!!.promptCacheMissTokens)
            assertEquals(95.5, r2.usage!!.promptCacheHitRatePct, 0.01)

            // Verify Gemini usageMetadata cachedContentTokenCount parsing
            val gemUsage = GoogleGenAiRestLlmPort.parseGeminiUsage(
                JsonMapper.builder().build().readTree(
                    """{"promptTokenCount":2000,"candidatesTokenCount":150,"cachedContentTokenCount":1920}""",
                ),
            )
            assertNotNull(gemUsage)
            assertEquals(1920, gemUsage!!.promptCacheHitTokens)
            assertEquals(80, gemUsage.promptCacheMissTokens)
            assertEquals(96.0, gemUsage.promptCacheHitRatePct, 0.01)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `monotonic ratchet enforces 95 percent cache floor on V05 and V12 and blocks regressions`() {
        val repoRoot = Path.of(".").toAbsolutePath().normalize()
        val baseline = VitalsReportRenderer.fromJson(
            Files.readString(repoRoot.resolve("triage-state/vitals-baseline.json"), StandardCharsets.UTF_8),
        )
        val candidate = VitalsSimulationRunner.evaluateCandidate(
            VitalsSimulationRunner.CliOptions(repoRoot = repoRoot, runLabel = "unit-sim", commitSha = "abc1234"),
            baseline,
        )
        val pass = VitalsCalculator.evaluateRatchet(
            baseline = baseline,
            candidate = candidate,
            requireStrictIncrease = true,
            minCacheRatePct = 95.0,
        )
        assertTrue(pass.passed, "Expected >=95% cache simulation to pass ratchet: ${pass.violations}")
        assertTrue(candidate.compositeScore > baseline.compositeScore)
        assertTrue(candidate.vitalById("V05")!!.score >= 95.0, "V05=${candidate.vitalById("V05")!!.score}")
        assertTrue(candidate.vitalById("V12")!!.score >= 95.0, "V12=${candidate.vitalById("V12")!!.score}")

        // V05 < 95.0 must FAIL even if composite > baseline
        val lowV05 = candidate.copy(vitals = candidate.vitals.map { if (it.id == "V05") it.copy(score = 93.5) else it })
        val v05Fail = VitalsCalculator.evaluateRatchet(baseline, lowV05, minCacheRatePct = 95.0)
        assertFalse(v05Fail.passed)
        assertTrue(v05Fail.violations.any { it.contains("V05") })

        // V12 < 95.0 must FAIL even if composite > baseline
        val lowV12 = candidate.copy(vitals = candidate.vitals.map { if (it.id == "V12") it.copy(score = 94.0) else it })
        val v12Fail = VitalsCalculator.evaluateRatchet(baseline, lowV12, minCacheRatePct = 95.0)
        assertFalse(v12Fail.passed)
        assertTrue(v12Fail.violations.any { it.contains("V12") })

        // Critical security vital V17 drop -> BLOCK
        val regressedSec = candidate.copy(vitals = candidate.vitals.map { if (it.id == "V17") it.copy(score = 95.0) else it })
        val blockSec = VitalsCalculator.evaluateRatchet(baseline, regressedSec, minCacheRatePct = 95.0)
        assertFalse(blockSec.passed)
        assertTrue(blockSec.violations.any { it.contains("V17") })
    }

    @Test
    fun `update-vitals-issue script enforces owned-repo lock and validates marker in dry-run`() {
        val tmpDir = Files.createTempDirectory("osm-vitals-script-")
        try {
            val bodyFile = tmpDir.resolve("body.md")
            Files.writeString(bodyFile, "${VitalsScorecard.TRACKER_MARKER}\n## Tracker\n", StandardCharsets.UTF_8)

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

    @Test
    fun `live telemetry overlay updates V15 without overriding critical security guards or V05 floor`() {
        val tmpDir = Files.createTempDirectory("osm-live-telemetry-")
        try {
            val repoRoot = Path.of(".").toAbsolutePath().normalize()
            val baseline = VitalsReportRenderer.fromJson(
                Files.readString(repoRoot.resolve("triage-state/vitals-baseline.json"), StandardCharsets.UTF_8),
            )
            val telemetryFile = tmpDir.resolve("live-telemetry.json")
            Files.writeString(
                telemetryFile,
                """
                {
                  "vitals_overrides": {
                    "V05": {"raw": "sim=96.06%; live=93.4%", "score": 93.4, "source": "Live"},
                    "V15": {"raw": "6/7 forks behind=0", "score": 85.71, "source": "Live Compare"},
                    "V17": {"raw": "tampered", "score": 10.0, "source": "Untrusted"}
                  }
                }
                """.trimIndent(),
                StandardCharsets.UTF_8,
            )
            val candidate = VitalsSimulationRunner.evaluateCandidate(
                VitalsSimulationRunner.CliOptions(
                    repoRoot = repoRoot,
                    liveTelemetryPath = telemetryFile,
                    runLabel = "live-test",
                    commitSha = "deadbeef",
                ),
                baseline,
            )
            assertEquals(85.71, candidate.vitalById("V15")!!.score, 0.01)
            assertTrue(candidate.vitalById("V05")!!.score >= 95.0, "V05 must not drop below deterministic sim floor")
            assertTrue(candidate.vitalById("V05")!!.raw.contains("93.4%"))
            assertEquals(100.0, candidate.vitalById("V17")!!.score, 0.01, "Critical security vital V17 cannot be overridden")
        } finally {
            tmpDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `smoketest-registry declares 20 unique read-only repos across 4 languages`() {
        val regPath = Path.of("smoketest-registry.yaml")
        assertTrue(Files.isRegularFile(regPath), "smoketest-registry.yaml must exist")
        val text = Files.readString(regPath, StandardCharsets.UTF_8)
        assertTrue(text.contains("mutation_policy: \"read-only\""))
        val ids = Regex("""^\s*-\s+id:\s*"([^"]+)"""", RegexOption.MULTILINE).findAll(text).map { it.groupValues[1] }.toList()
        val langs = Regex("""^\s*rulite_lang:\s*"([^"]+)"""", RegexOption.MULTILINE).findAll(text).map { it.groupValues[1] }.toSet()
        assertEquals(20, ids.size, "Expected 20 smoke-test repos, got ${ids.size}: $ids")
        assertEquals(20, ids.toSet().size, "Smoke-test repo IDs must be unique")
        assertEquals(setOf("python", "ts", "jvm", "rust"), langs)
    }
}
