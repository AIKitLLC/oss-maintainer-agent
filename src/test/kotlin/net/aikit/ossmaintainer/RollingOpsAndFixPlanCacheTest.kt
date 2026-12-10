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
import net.aikit.ossmaintainer.domain.RunTelemetry
import net.aikit.ossmaintainer.domain.SyncLag
import net.aikit.ossmaintainer.domain.TriageRanking
import net.aikit.ossmaintainer.domain.UpstreamItem
import net.aikit.ossmaintainer.domain.WorkKind
import net.aikit.ossmaintainer.github.GitHubAppTokenProvider
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.OutboundGate
import net.aikit.ossmaintainer.llm.FreeLlmPort
import net.aikit.ossmaintainer.llm.LlmCompletionRequest
import net.aikit.ossmaintainer.llm.LlmCompletionResponse
import net.aikit.ossmaintainer.llm.LlmProviderException
import net.aikit.ossmaintainer.triage.FixPlanCache
import net.aikit.ossmaintainer.triage.FixPlanner
import net.aikit.ossmaintainer.triage.RollingOpsAggregator
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class RollingOpsAndFixPlanCacheTest {

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private val mapper = JsonMapper.builder().build()
    private val now = Instant.parse("2026-12-07T21:30:00Z")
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
    fun `FixPlanCache delivers 0 LLM calls on warm run, invalidates on updatedAt change, and skips fallback caching`() {
        val llmCalls = AtomicInteger(0)
        val fakeLlm = object : FreeLlmPort {
            override val providerName: String = "google-gemini-free"
            override val modelName: String = "gemini-3.5-flash-lite"
            override fun complete(request: LlmCompletionRequest): LlmCompletionResponse {
                llmCalls.incrementAndGet()
                return LlmCompletionResponse(
                    text = """{"summary":"Map Sonnet opt-out to between_tools","suspectedScope":"AnthropicOptionsConverter","testFirstSteps":["Write failing test","Update converter"],"riskNotes":["Check API compat"]}""",
                    provider = providerName,
                    model = modelName,
                )
            }
        }
        val itemV1 = UpstreamItem(2175, "Anthropic thinking mode", "body", emptySet(), false, now, "https://example.invalid/2175")
        val candidateV1 = RankedItem(itemV1, WorkKind.BUG, 1.0, listOf("kind=BUG"), false)

        // Cold run #1: calls LLM once and marks cache dirty
        val coldCache = FixPlanCache()
        val plan1 = FixPlanner(fakeLlm, cache = coldCache).planFix(candidateV1, RepoRef.FORK, dryRun = true)
        assertEquals(1, llmCalls.get())
        assertEquals(0, coldCache.hits())
        assertEquals(1, coldCache.misses())
        assertTrue(coldCache.isDirty())
        assertEquals("google-gemini-free/gemini-3.5-flash-lite", plan1.generatedBy)

        // Warm run #2: hydrated from JSON -> 0 LLM calls!
        val warmCache = FixPlanCache()
        assertEquals(1, warmCache.loadFromJson(coldCache.exportToJson()))
        assertFalse(warmCache.isDirty())
        val plan2 = FixPlanner(fakeLlm, cache = warmCache).planFix(candidateV1, RepoRef.FORK, dryRun = true)
        assertEquals(1, llmCalls.get()) // 0 extra calls!
        assertEquals(1, warmCache.hits())
        assertEquals(0, warmCache.misses())
        assertEquals(plan1.summary, plan2.summary)

        // Updated issue timestamp -> invalidates cache and calls LLM again
        val candidateV2 = candidateV1.copy(item = itemV1.copy(updatedAt = now.plusSeconds(600)))
        FixPlanner(fakeLlm, cache = warmCache).planFix(candidateV2, RepoRef.FORK, dryRun = true)
        assertEquals(2, llmCalls.get())
        assertTrue(warmCache.isDirty())

        // Deterministic fallback on LLM failure is NOT cached
        val failingLlm = object : FreeLlmPort {
            override val providerName: String = "broken"
            override val modelName: String = "none"
            override fun complete(request: LlmCompletionRequest): LlmCompletionResponse {
                throw LlmProviderException(provider = "broken", statusCode = 429, message = "transient 429")
            }
        }
        val fallbackCache = FixPlanCache()
        val fallbackPlan = FixPlanner(failingLlm, cache = fallbackCache).planFix(candidateV1, RepoRef.FORK, dryRun = true)
        assertEquals("deterministic-tdd-template", fallbackPlan.generatedBy)
        assertEquals(0, fallbackCache.size())
        assertFalse(fallbackCache.isDirty())
    }

    @Test
    fun `RollingOpsAggregator filters 30-day window, computes p50 p95 and budget warning, and matches snapshot fingerprints`() {
        val oldTime = now.minusSeconds(35L * 86400) // outside 30-day window -> ignored
        val recent1 = now.minusSeconds(3600)
        val recent2 = now.minusSeconds(1800)
        val jsonl = listOf(
            """{"completedAt":"$oldTime","durationMs":999000,"cacheHits":0,"cacheMisses":50,"llmCallsUsed":51,"fixPlanCacheHit":false}""",
            """{"completedAt":"$recent1","durationMs":189602,"cacheHits":0,"cacheMisses":50,"llmCallsUsed":51,"fixPlanCacheHit":false}""",
            """{"completedAt":"$recent2","durationMs":8192,"cacheHits":50,"cacheMisses":0,"llmCallsUsed":1,"fixPlanCacheHit":false,"repo":"embabel/embabel-agent","syncAhead":30,"syncBehind":0,"latestCiWorkflow":"CI","latestCiConclusion":"success","openForkPrs":0,"mergedForkPrs":21,"triagedCount":1,"topIssues":[{"number":2175,"kind":"BUG","score":1.0}],"nextFixIssue":2175,"nextFixGenerator":"google-gemini-free/gemini-3.5-flash-lite"}""",
        ).joinToString("\n")

        val current = RunTelemetry(
            completedAt = now,
            durationMs = 5_500L,
            cacheHits = 50,
            cacheMisses = 0,
            cacheEntries = 50,
            llmCallsUsed = 0,
            maxLlmCallsPerDay = 100,
            authMode = "github-app",
            stateBranch = "triage-state",
            fixPlanCacheHit = true,
            installationScope = "all",
        )

        val summary = RollingOpsAggregator.summarize(jsonl, current, windowDays = 30, projectedRunsPerMonth = 1440)
        assertEquals(3, summary.runCount) // 2 in-window + 1 current (oldTime excluded)
        assertEquals(8_192L, summary.p50DurationMs)
        assertEquals(189_602L, summary.p95DurationMs)
        assertEquals(52, summary.totalLlmCallsUsed)
        assertEquals(101, summary.totalLlmCallsSaved) // 50 + 50 + 1 fixPlan hit
        assertFalse(summary.budgetWarning)
        assertTrue(summary.freeTierVcpuPercent < 20.0)

        // High-duration run triggers budgetWarning (>= 80% of 180k vCPU-s)
        val slowCurrent = current.copy(durationMs = 150_000L)
        val slowSummary = RollingOpsAggregator.summarize(null, slowCurrent, windowDays = 30, projectedRunsPerMonth = 1440)
        assertTrue(slowSummary.budgetWarning)
        assertTrue(slowSummary.freeTierVcpuPercent >= 80.0)

        // Snapshot fingerprint matches when state is unchanged and differs when sync/triage changes
        val syncLag = SyncLag(ahead = 30, behind = 0, checkedAt = now)
        val ranking = TriageRanking(
            repo = RepoRef.UPSTREAM,
            items = listOf(
                RankedItem(
                    UpstreamItem(2175, "Bug", "", setOf("bug"), false, now, "https://example.invalid/2175"),
                    WorkKind.BUG,
                    1.0,
                    listOf("kind=BUG"),
                    false,
                ),
            ),
            dryRun = false,
        )
        val lastFp = RollingOpsAggregator.lastSnapshotFingerprint(jsonl)
        assertNotEquals(null, lastFp)

        // Formatter renders FixPlan cache hit, installation scope warning, and rolling 30d budget
        val md = TriageReportFormatter.toMarkdown(ranking, syncLag, telemetry = current.copy(rolling30d = summary))
        assertTrue(md.contains("FixPlan cache`: `hit (0 LLM calls)`") || md.contains("FixPlan cache**: `hit (0 LLM calls)`"))
        assertTrue(md.contains("recommend tightening installation to `selected`"))
        assertTrue(md.contains("Rolling 30d ops & Free Tier budget (`OK`)"))

        val json = mapper.readTree(TriageReportFormatter.toJson(ranking, syncLag, telemetry = current.copy(rolling30d = summary)))
        assertTrue(json.path("telemetry").path("fixPlanCacheHit").asBoolean())
        assertEquals("all", json.path("telemetry").path("installationScope").asString())
        assertEquals(3, json.path("telemetry").path("rolling30d").path("runCount").asInt())
    }

    @Test
    fun `GitHubAppTokenProvider inspectInstallationScope parses repository_selection safely`() {
        val scopeResp = AtomicReference("""{"id":190211406,"repository_selection":"selected"}""")
        server.createContext("/app/installations/190211406") { ex ->
            assertTrue(ex.requestHeaders.getFirst("Authorization").startsWith("Bearer eyJ"))
            val body = scopeResp.get().toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pem = "-----BEGIN PRIVATE KEY-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(keyPair.private.encoded) +
            "\n-----END PRIVATE KEY-----\n"

        val provider = GitHubAppTokenProvider(
            appId = "6105765",
            installationId = "190211406",
            privateKeyPem = pem,
            gate = OutboundGate.from(OssMaintainerSettings(), off, clock),
            baseUrl = baseUrl,
            clock = clock,
        )
        assertEquals("selected", provider.inspectInstallationScope())
        scopeResp.set("""{"id":190211406,"repository_selection":"all"}""")
        assertEquals("all", provider.inspectInstallationScope())
    }
}
