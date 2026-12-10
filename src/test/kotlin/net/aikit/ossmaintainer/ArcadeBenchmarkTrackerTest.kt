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
import net.aikit.ossmaintainer.cli.TriageReportFormatter
import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.domain.RankedItem
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.domain.TriageRanking
import net.aikit.ossmaintainer.domain.UpstreamItem
import net.aikit.ossmaintainer.domain.WorkKind
import net.aikit.ossmaintainer.github.GitHubRestReadPort
import net.aikit.ossmaintainer.github.GitHubStateBranchStore
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.OutboundGate
import net.aikit.ossmaintainer.guard.WriteGuard
import net.aikit.ossmaintainer.triage.ArcadeBenchmarkTracker
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArcadeBenchmarkTrackerTest {

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private val mapper = JsonMapper.builder().build()
    private val now = Instant.parse("2026-12-07T19:03:44Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val off = KillSwitch(OssMaintainerSettings(), env = { null }, fileExists = { false })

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
    fun `parses ARCADE analysis JSON, computes longitudinal deltas, and formats M-ARCADE-BENCH`() {
        val baselineJson = sampleArcadeJson(
            sha = "83a7c0c111111111111111111111111111111111",
            bas = 0.4100,
            pas = 0.6500,
            smellTypes = listOf("Concern Overload", "Concern Overload", "Cyclic Dependency"),
        )
        val currentJson = sampleArcadeJson(
            sha = "7ec616a16272d5930683bafa90fe9faf3a425b90",
            bas = 0.4122,
            pas = 0.6507,
            smellTypes = listOf("Concern Overload", "Link/Upstream Overload"),
        )

        val snap1 = ArcadeBenchmarkTracker.parseArcadeAnalysisJson(
            baselineJson,
            RepoRef.FORK,
            workflowRunId = 1001L,
            workflowRunUrl = "https://github.com/AIKitLLC/embabel-agent/actions/runs/1001",
        )
        assertNotNull(snap1)
        assertEquals(3, snap1!!.totalSmells)
        assertEquals(1, snap1.cyclicDependencies)

        val state1 = ArcadeBenchmarkTracker.updateState(null, snap1)
        val roundTripped = ArcadeBenchmarkTracker.parseStoredState(ArcadeBenchmarkTracker.serializeStoredState(state1))
        assertNotNull(roundTripped)
        assertEquals(1, roundTripped!!.snapshotCount)

        val snap2 = ArcadeBenchmarkTracker.parseArcadeAnalysisJson(
            currentJson,
            RepoRef.FORK,
            workflowRunId = 47897863243L,
            workflowRunUrl = "https://github.com/AIKitLLC/embabel-agent/actions/runs/47897863243",
        )!!
        val state2 = ArcadeBenchmarkTracker.updateState(roundTripped, snap2)
        val delta = state2.toDelta()
        assertEquals(2, delta.snapshotCount)
        assertEquals(-1, delta.totalSmellsDelta)
        assertEquals(-1, delta.cyclicDependenciesDelta)
        assertEquals(0.0022, delta.balancedScoreDelta, 1e-6)

        val ranking = TriageRanking(
            repo = RepoRef.UPSTREAM,
            items = listOf(
                RankedItem(
                    UpstreamItem(2175, "Fix bug", "", setOf("bug"), false, now, "https://example.invalid/2175"),
                    WorkKind.BUG,
                    1.0,
                    listOf("kind=BUG"),
                    false,
                ),
            ),
            dryRun = false,
        )
        val md = TriageReportFormatter.toMarkdown(ranking, arcadeHealth = snap2, arcadeDelta = delta)
        assertTrue(md.contains("M-ARCADE-BENCH"))
        assertTrue(md.contains("7ec616a16"))
        assertTrue(md.contains("0.4122"))
        assertTrue(md.contains("L1 smells `-1`"))

        // Enrich with Level-2 FQN spec report + render head-to-head Fork vs Upstream table + Recent Runs
        val specJson = """
            {
              "inter_module": {"high_smells": 8},
              "per_module_smells_total": 120,
              "per_module_high_smells": 65,
              "per_module": [
                {"module": "a", "smells": [{"type": "Dependency Cycle"}, {"type": "Concern Overload"}]},
                {"module": "b", "smells": []}
              ]
            }
        """.trimIndent()
        val enrichedFork = ArcadeBenchmarkTracker.enrichWithSpecReport(snap2, specJson)
        assertEquals(8, enrichedFork.level1HighSmells)
        assertEquals(120, enrichedFork.level2TotalSmells)
        assertEquals(65, enrichedFork.level2HighSmells)
        assertEquals(1, enrichedFork.level2CyclicDependencies)
        assertEquals(1, enrichedFork.level2CleanModules)

        val upstreamBaseline = enrichedFork.copy(
            repo = RepoRef.UPSTREAM,
            commitSha = "8f83653d20000000000000000000000000000000",
            level2TotalSmells = 122,
            level2CyclicDependencies = 3,
        )
        val upstreamRoundTrip = ArcadeBenchmarkTracker.parseSnapshot(ArcadeBenchmarkTracker.serializeSnapshot(upstreamBaseline))
        assertEquals(122, upstreamRoundTrip!!.level2TotalSmells)

        val recent = listOf(
            net.aikit.ossmaintainer.domain.RecentRunEntry(
                completedAt = now,
                durationMs = 7427L,
                cacheHits = 49,
                cacheMisses = 0,
                fixPlanCacheHit = true,
                llmCallsUsed = 0,
                triagedCount = 55,
                syncAhead = 30,
                syncBehind = 0,
            ),
        )
        val headToHeadMd = TriageReportFormatter.toMarkdown(
            ranking,
            arcadeHealth = enrichedFork,
            arcadeDelta = delta,
            upstreamArcade = upstreamRoundTrip,
            recentRuns = recent,
        )
        assertTrue(headToHeadMd.contains("vs Upstream `embabel/embabel-agent`"))
        assertTrue(headToHeadMd.contains("Level-2 Per-Module FQN Smells"))
        assertTrue(headToHeadMd.contains("**`-2`** (better)"))
        assertTrue(headToHeadMd.contains("Recent Autonomous Runs (last 1"))
        assertTrue(headToHeadMd.contains("7.43s"))

        val json = mapper.readTree(
            TriageReportFormatter.toJson(
                ranking,
                arcadeHealth = enrichedFork,
                arcadeDelta = delta,
                upstreamArcade = upstreamRoundTrip,
                recentRuns = recent,
            ),
        )
        assertEquals(2, json.path("arcadeHealth").path("totalSmells").asInt())
        assertEquals(120, json.path("arcadeHealth").path("level2TotalSmells").asInt())
        assertEquals(122, json.path("arcadeHealth").path("upstreamBaseline").path("level2TotalSmells").asInt())
        assertEquals(1, json.path("recentRunsCount").asInt())
    }

    @Test
    fun `downloads ARCADE artifact zip following redirect without leaking Authorization header`() {
        val redirectAuthHeader = AtomicReference<String?>("NOT_CALLED")
        val sampleJson = sampleArcadeJson(
            sha = "7ec616a16272d5930683bafa90fe9faf3a425b90",
            bas = 0.4122,
            pas = 0.6507,
            smellTypes = listOf("Concern Overload"),
        )
        val zipBytes = zipSingleEntry("arcade_analysis_baseline.json", sampleJson)

        server.createContext("/repos/AIKitLLC/embabel-agent/actions/runs/47897863243/artifacts") { ex ->
            val body = """
                {
                  "artifacts": [
                    {"id": 16094833713, "name": "arcade-agent-baseline", "expired": false}
                  ]
                }
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/repos/AIKitLLC/embabel-agent/actions/artifacts/16094833713/zip") { ex ->
            assertEquals("Bearer ghs_secretReadToken1234567890", ex.requestHeaders.getFirst("Authorization"))
            ex.responseHeaders.add("Location", "$baseUrl/blob-storage/artifact.zip")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/blob-storage/artifact.zip") { ex ->
            redirectAuthHeader.set(ex.requestHeaders.getFirst("Authorization"))
            ex.sendResponseHeaders(200, zipBytes.size.toLong())
            ex.responseBody.use { it.write(zipBytes) }
        }

        val port = GitHubRestReadPort(
            baseUrl = baseUrl,
            env = { null },
            clock = clock,
            tokenProvider = { "ghs_secretReadToken1234567890" },
        )
        val downloaded = port.downloadWorkflowArtifactJson(
            repo = RepoRef.FORK,
            workflowRunId = 47897863243L,
            artifactNames = ArcadeBenchmarkTracker.PREFERRED_ARTIFACT_NAMES,
            jsonEntryNames = ArcadeBenchmarkTracker.PREFERRED_JSON_ENTRIES,
        )
        assertNotNull(downloaded)
        assertNull(redirectAuthHeader.get()) // Authorization MUST be stripped on redirect!
        val parsed = ArcadeBenchmarkTracker.parseArcadeAnalysisJson(
            downloaded!!,
            RepoRef.FORK,
            47897863243L,
            "https://github.com/AIKitLLC/embabel-agent/actions/runs/47897863243",
        )
        assertEquals("7ec616a16272d5930683bafa90fe9faf3a425b90", parsed!!.commitSha)
        assertEquals(0.4122, parsed.balancedArchitectureScore, 1e-6)
    }

    @Test
    fun `GitHubStateBranchStore permits benchmarks prefix on triage-state`() {
        val settings = OssMaintainerSettings(dryRun = false)
        val store = GitHubStateBranchStore(
            writeGuard = WriteGuard(settings, off),
            gate = OutboundGate.from(settings, off, clock),
            baseUrl = baseUrl,
        )
        server.createContext("/repos/AIKitLLC/oss-maintainer-agent/contents/benchmarks/latest.json") { ex ->
            val body = """{"message":"Not Found"}""".toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(404, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        assertNull(store.readFile(RepoRef.AGENT_REPO, GitHubStateBranchStore.ARCADE_LATEST_PATH))
    }

    private fun sampleArcadeJson(sha: String, bas: Double, pas: Double, smellTypes: List<String>): String {
        val smellsJson = smellTypes.joinToString(",") { """{"type":"$it"}""" }
        return """
            {
              "timestamp": "2026-12-07T19:03:44.320239+00:00",
              "commit_sha": "$sha",
              "num_components": 52,
              "num_entities": 7152,
              "num_edges": 43306,
              "metrics": {
                "RCI": 0.6963,
                "TurboMQ": 10.0091,
                "TwoWayPairRatio": 0.0
              },
              "derived_metrics": {
                "BalancedArchitectureScore": $bas,
                "PrincipleAlignmentScore": $pas,
                "DependencyHealth": 0.9931
              },
              "smells": [$smellsJson]
            }
        """.trimIndent()
    }

    private fun zipSingleEntry(entryName: String, content: String): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry(entryName))
            zos.write(content.toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
        }
        return baos.toByteArray()
    }
}
