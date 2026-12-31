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
import net.aikit.ossmaintainer.cli.DigestSource
import net.aikit.ossmaintainer.cli.DigestSourceKind
import net.aikit.ossmaintainer.cli.LlmMode
import net.aikit.ossmaintainer.cli.WeeklyDigestCli
import net.aikit.ossmaintainer.cli.WeeklyDigestCliOptions
import net.aikit.ossmaintainer.cli.WeeklyDigestFormatter
import net.aikit.ossmaintainer.cli.WeeklyDigestPublishRefused
import net.aikit.ossmaintainer.cli.WeeklyDigestSources
import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.domain.ArcadeHealthSnapshot
import net.aikit.ossmaintainer.domain.ForkCiRun
import net.aikit.ossmaintainer.domain.ForkPrSummary
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.domain.SyncLag
import net.aikit.ossmaintainer.domain.UpstreamItem
import net.aikit.ossmaintainer.github.GitHubReadPort
import net.aikit.ossmaintainer.github.GitHubStateBranchStore
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.KillSwitchEngaged
import net.aikit.ossmaintainer.guard.OutboundGate
import net.aikit.ossmaintainer.guard.RateLimiter
import net.aikit.ossmaintainer.guard.WriteGuard
import net.aikit.ossmaintainer.llm.FreeLlmPort
import net.aikit.ossmaintainer.llm.LlmCompletionRequest
import net.aikit.ossmaintainer.llm.LlmCompletionResponse
import net.aikit.ossmaintainer.llm.LlmProviderException
import net.aikit.ossmaintainer.triage.ArcadeBenchmarkTracker
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class WeeklyDigestFormatterTest {

    private val now = Instant.parse("2026-12-31T12:00:00Z")

    @Test
    fun `aggregates 7-day window and excludes stale runs, unmerged PRs, and failed CI`() {
        val runsJsonl = listOf(
            // Older than 7 days -> excluded
            """{"completedAt":"2026-12-20T10:00:00Z","durationMs":99000,"cacheHits":0,"cacheMisses":50,"fixPlanCacheHit":false,"llmCallsUsed":10,"triagedCount":50,"syncAhead":1,"syncBehind":40}""",
            // Within 7-day window -> included
            """{"completedAt":"2026-12-25T10:00:00Z","durationMs":12000,"cacheHits":18,"cacheMisses":2,"fixPlanCacheHit":true,"llmCallsUsed":2,"triagedCount":25,"syncAhead":10,"syncBehind":8}""",
            """{"completedAt":"2026-12-30T10:00:00Z","durationMs":8000,"cacheHits":20,"cacheMisses":0,"fixPlanCacheHit":true,"llmCallsUsed":0,"triagedCount":21,"syncAhead":12,"syncBehind":2}""",
            "not-valid-json",
        ).joinToString("\n")

        val snap1 = ArcadeHealthSnapshot(
            repo = RepoRef.FORK,
            commitSha = "1111111aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            workflowRunId = 1001L,
            workflowRunUrl = "https://github.com/AIKitLLC/embabel-agent/actions/runs/1001",
            analyzedAt = Instant.parse("2026-12-25T12:00:00Z"),
            components = 52,
            entities = 5000,
            edges = 12000,
            balancedArchitectureScore = 0.7200,
            principleAlignmentScore = 0.8000,
            dependencyHealth = 0.8500,
            rci = 0.70,
            turboMq = 0.65,
            twoWayPairRatio = 0.01,
            totalSmells = 10,
            cyclicDependencies = 2,
            level2TotalSmells = 56,
            level2HighSmells = 35,
            level2CyclicDependencies = 12,
        )
        val snap2 = snap1.copy(
            commitSha = "2222222bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            workflowRunId = 1002L,
            workflowRunUrl = "https://github.com/AIKitLLC/embabel-agent/actions/runs/1002",
            analyzedAt = Instant.parse("2026-12-30T18:00:00Z"),
            balancedArchitectureScore = 0.7450,
            totalSmells = 8,
            cyclicDependencies = 1,
            level2TotalSmells = 52,
            level2HighSmells = 31,
            level2CyclicDependencies = 10,
        )
        val arcadeJsonl = listOf(
            ArcadeBenchmarkTracker.toHistoryJsonLine(snap1),
            ArcadeBenchmarkTracker.toHistoryJsonLine(snap2),
        ).joinToString("\n")

        val prsByRepo = mapOf(
            RepoRef.FORK to listOf(
                ForkPrSummary(42, "fix(rag): decouple filter model", "closed", merged = true, "auto/arcade-rag", Instant.parse("2026-12-29T09:00:00Z"), "https://github.com/AIKitLLC/embabel-agent/pull/42", Instant.parse("2026-12-29T09:00:00Z")),
                ForkPrSummary(43, "wip open pr", "open", merged = false, "auto/arcade-wip", Instant.parse("2026-12-30T09:00:00Z"), "https://github.com/AIKitLLC/embabel-agent/pull/43"),
                ForkPrSummary(11, "old merged pr", "closed", merged = true, "auto/arcade-old", Instant.parse("2026-12-10T09:00:00Z"), "https://github.com/AIKitLLC/embabel-agent/pull/11", Instant.parse("2026-12-10T09:00:00Z")),
            ),
            RepoRef.AGENT_REPO to listOf(
                ForkPrSummary(121, "feat(optimizer): self-update fallback", "closed", merged = true, "feat/self-update", Instant.parse("2026-12-31T10:00:00Z"), "https://github.com/AIKitLLC/oss-maintainer-agent/pull/121", Instant.parse("2026-12-31T10:00:00Z")),
            ),
        )
        val ciByRepo = mapOf(
            RepoRef.FORK to listOf(
                ForkCiRun(501L, "CI (full)", "completed", "success", Instant.parse("2026-12-30T11:00:00Z"), "https://github.com/AIKitLLC/embabel-agent/actions/runs/501"),
                ForkCiRun(502L, "CI (full)", "completed", "failure", Instant.parse("2026-12-30T10:00:00Z"), "https://github.com/AIKitLLC/embabel-agent/actions/runs/502"),
            ),
        )

        val digest = WeeklyDigestFormatter.aggregate(
            runsJsonl = runsJsonl,
            arcadeHistoryJsonl = arcadeJsonl,
            prsByRepo = prsByRepo,
            ciRunsByRepo = ciByRepo,
            now = now,
            windowDays = 7,
        )

        assertEquals("2026-W53", digest.weekLabel)
        assertEquals(2, digest.runsSummary.runCount)
        assertEquals(8, digest.runsSummary.firstSyncBehind)
        assertEquals(2, digest.runsSummary.lastSyncBehind)
        assertEquals(25, digest.runsSummary.firstTriagedCount)
        assertEquals(21, digest.runsSummary.lastTriagedCount)
        assertEquals(2, digest.runsSummary.totalLlmCallsUsed)
        assertEquals(40, digest.runsSummary.totalLlmCallsSaved)
        assertEquals(1, digest.mergedPrsByRepo[RepoRef.FORK]?.size)
        assertEquals(1, digest.mergedPrsByRepo[RepoRef.AGENT_REPO]?.size)
        assertEquals(1, digest.greenCiRunsByRepo[RepoRef.FORK]?.size)
        assertNotNull(digest.arcadeFirst)
        assertNotNull(digest.arcadeLatest)

        val md = WeeklyDigestFormatter.formatMarkdown(digest)
        assertTrue(md.contains("# Weekly Progress Digest — 2026-W53"))
        assertTrue(md.contains("AI-assisted draft"))
        assertTrue(md.contains("deterministic `\$0` synthesis"))
        assertTrue(md.contains("-6 behind"))
        assertTrue(md.contains("`+0.0250`"))
        assertTrue(md.contains("Per-Module FQN Smells (L2)"))
        assertTrue(md.contains("[`1111111aa`](https://github.com/AIKitLLC/embabel-agent/commit/1111111aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa)"))
        assertTrue(md.contains("[#42](https://github.com/AIKitLLC/embabel-agent/pull/42)"))
        assertTrue(md.contains("[#121](https://github.com/AIKitLLC/oss-maintainer-agent/pull/121)"))
        assertTrue(md.contains("[run #501](https://github.com/AIKitLLC/embabel-agent/actions/runs/501)"))
        assertFalse(md.contains("#43"))
        assertFalse(md.contains("run #502"))
        assertTrue(md.contains("mvn -B -ntp verify"))
    }

    @Test
    fun `redacts tokens, scrubs local paths, and neutralizes non-GitHub URLs`() {
        val syntheticToken = listOf("gh", "p_").joinToString("") + "A1b2C3d4E5f6G7h8I9j0K1l2"
        val pr = ForkPrSummary(
            number = 99,
            title = "fix leak $syntheticToken at /home/alice/private-repo/secret.kt",
            state = "closed",
            merged = true,
            headBranch = "fix/local-/Users/bob/key",
            updatedAt = Instant.parse("2026-12-30T10:00:00Z"),
            url = "http://internal.corp.local/repo/pull/99",
            mergedAt = Instant.parse("2026-12-30T10:00:00Z"),
        )
        val digest = WeeklyDigestFormatter.aggregate(
            runsJsonl = null,
            arcadeHistoryJsonl = null,
            prsByRepo = mapOf(RepoRef.FORK to listOf(pr)),
            ciRunsByRepo = emptyMap(),
            now = now,
        )
        val md = WeeklyDigestFormatter.formatMarkdown(digest)
        assertFalse(md.contains(syntheticToken))
        assertFalse(md.contains("/home/alice/private-repo/secret.kt"))
        assertFalse(md.contains("/Users/bob/key"))
        assertFalse(md.contains("internal.corp.local"))
        assertTrue(md.contains("[REDACTED]"))
        assertTrue(md.contains("[REDACTED_PATH]"))
    }

    @Test
    fun `optional free-tier LLM polish degrades gracefully and propagates KillSwitchEngaged`() {
        val digest = WeeklyDigestFormatter.aggregate(null, null, now = now)

        assertNull(WeeklyDigestFormatter.tryPolishExecutiveSummary(digest, null))

        val failingLlm = object : FreeLlmPort {
            override val providerName: String = "deepseek"
            override val modelName: String = "deepseek-flash"
            override fun complete(request: LlmCompletionRequest): LlmCompletionResponse {
                throw LlmProviderException(provider = "deepseek", statusCode = 429, message = "quota exceeded")
            }
        }
        assertNull(WeeklyDigestFormatter.tryPolishExecutiveSummary(digest, failingLlm))

        val killLlm = object : FreeLlmPort {
            override val providerName: String = "deepseek"
            override val modelName: String = "deepseek-flash"
            override fun complete(request: LlmCompletionRequest): LlmCompletionResponse {
                throw KillSwitchEngaged()
            }
        }
        assertThrows<KillSwitchEngaged> {
            WeeklyDigestFormatter.tryPolishExecutiveSummary(digest, killLlm)
        }

        val workingLlm = object : FreeLlmPort {
            override val providerName: String = "deepseek"
            override val modelName: String = "deepseek-flash"
            override fun complete(request: LlmCompletionRequest): LlmCompletionResponse =
                LlmCompletionResponse(
                    provider = "deepseek",
                    model = "deepseek-flash",
                    text = "Verified weekly delta cleanly with zero leaks from /tmp/local/build.",
                )
        }
        val polished = WeeklyDigestFormatter.tryPolishExecutiveSummary(digest, workingLlm)
        assertNotNull(polished)
        assertFalse(polished!!.first.contains("/tmp/local/build"))
        assertTrue(polished.first.contains("[REDACTED_PATH]"))
        val md = WeeklyDigestFormatter.formatMarkdown(digest, polished.first, polished.second)
        assertTrue(md.contains("## Executive Summary"))
        assertTrue(md.contains("deepseek/deepseek-flash"))
    }

    @Test
    fun `CLI parses options and runs offline deterministic synthesis to output file`() {
        val tmpDir = Files.createTempDirectory("osm-weekly-digest-test-")
        try {
            val runsFile = tmpDir.resolve("runs.jsonl")
            Files.writeString(
                runsFile,
                """{"completedAt":"2026-12-30T10:00:00Z","durationMs":5000,"cacheHits":10,"cacheMisses":0,"fixPlanCacheHit":true,"llmCallsUsed":0,"triagedCount":15,"syncAhead":5,"syncBehind":0}""" + "\n",
                StandardCharsets.UTF_8,
            )
            val outFile = tmpDir.resolve("docs/digests/2026-W53.md")
            val args = arrayOf(
                "--generate-weekly-digest",
                "--offline",
                "--days=7",
                "--llm=off",
                "--runs-file=${runsFile.toAbsolutePath()}",
                "--output=${outFile.toAbsolutePath()}",
            )
            val parsed = WeeklyDigestCliOptions.parse(args)
            assertEquals(7, parsed.windowDays)
            assertEquals(LlmMode.OFF, parsed.llmMode)
            assertTrue(parsed.offline)
            assertFalse(parsed.publishState)

            val clock = Clock.fixed(now, ZoneOffset.UTC)
            val markdown = WeeklyDigestCli.run(args, clock = clock)
            assertTrue(Files.isRegularFile(outFile))
            assertEquals(markdown, Files.readString(outFile, StandardCharsets.UTF_8))
            assertTrue(markdown.contains("# Weekly Progress Digest — 2026-W53"))
            assertEquals("docs/digests/2026-W53.md", WeeklyDigestFormatter.defaultDigestPath("2026-W53"))
            assertEquals("history/weekly-2026-W53.md", WeeklyDigestFormatter.stateBranchDigestPath("2026-W53"))
        } finally {
            tmpDir.toFile().deleteRecursively()
        }
    }

    private class FakeGitHub(
        val prs: List<ForkPrSummary> = emptyList(),
        val runs: List<ForkCiRun> = emptyList(),
        val failure: RuntimeException? = null,
    ) : GitHubReadPort {
        override fun openItems(repo: RepoRef, limit: Int): List<UpstreamItem> = emptyList()
        override fun compare(fork: RepoRef, upstream: RepoRef): SyncLag = error("not used")
        override fun pullRequests(repo: RepoRef, limit: Int): List<ForkPrSummary> = failure?.let { throw it } ?: prs
        override fun recentWorkflowRuns(repo: RepoRef, limit: Int): List<ForkCiRun> = failure?.let { throw it } ?: runs
    }

    private fun mergedPr(number: Int, mergedAt: Instant, updatedAt: Instant = mergedAt) = ForkPrSummary(
        number, "pr $number", "closed", merged = true, "auto/arcade-$number", updatedAt,
        "https://github.com/AIKitLLC/embabel-agent/pull/$number", mergedAt,
    )

    /** Serves the state branch over HTTP and counts writes. */
    private fun withStateServer(readStatus: Int, block: (GitHubStateBranchStore, writes: () -> Int) -> Unit) {
        var puts = 0
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val (status, body) = if (ex.requestMethod == "PUT") {
                puts++
                200 to """{"content":{"sha":"abc"}}"""
            } else {
                readStatus to """{"message":"stub"}"""
            }
            ex.requestBody.readAllBytes()
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val settings = OssMaintainerSettings(dryRun = false)
            val ks = KillSwitch(settings, env = { null }, fileExists = { false })
            val store = GitHubStateBranchStore(
                writeGuard = WriteGuard(settings, ks),
                gate = OutboundGate(ks, RateLimiter(20)),
                baseUrl = "http://127.0.0.1:${server.address.port}",
                env = { null },
                writeTokenProvider = { "state-token" },
            )
            block(store) { puts }
        } finally {
            server.stop(0)
        }
    }

    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    @Test
    fun `failed sources are reported as unavailable and block publishing`() {
        val options = WeeklyDigestCliOptions(publishState = true)
        withStateServer(readStatus = 403) { store, writes ->
            val failing = FakeGitHub(failure = RuntimeException("HTTP 403 rate limited"))
            val digest = WeeklyDigestFormatter.aggregate(WeeklyDigestCli.collectSources(options, failing, store), now)
            val md = WeeklyDigestFormatter.formatMarkdown(digest)
            assertEquals(6, digest.unavailable.size)
            assertTrue(md.contains("Data unavailable"))
            assertFalse(md.contains("_No "), md)

            val refused = assertThrows<WeeklyDigestPublishRefused> {
                WeeklyDigestCli.generate(options, failing, store, freeLlm = null, clock = clock)
            }
            assertTrue(refused.message!!.contains("pull requests (AIKitLLC/embabel-agent)"))
            assertEquals(0, writes())
        }
    }

    @Test
    fun `missing history files are genuine empty data and publishing succeeds`() {
        withStateServer(readStatus = 404) { store, writes ->
            val md = WeeklyDigestCli.generate(
                WeeklyDigestCliOptions(publishState = true), FakeGitHub(), store, freeLlm = null, clock = clock,
            )
            assertTrue(md.contains("_No runs recorded"))
            assertTrue(md.contains("_No merged pull requests recorded"))
            assertFalse(md.contains("Data unavailable"))
            assertEquals(1, writes())
        }
    }

    @Test
    fun `kill switch raised while reading a source is propagated`() {
        assertThrows<KillSwitchEngaged> {
            WeeklyDigestCli.collectSources(WeeklyDigestCliOptions(), FakeGitHub(failure = KillSwitchEngaged()), null)
        }
    }

    @Test
    fun `merged PRs are selected by merge time, not by later activity`() {
        val recent = Instant.parse("2026-12-30T09:00:00Z")
        val digest = WeeklyDigestFormatter.aggregate(
            WeeklyDigestSources(
                prsByRepo = mapOf(
                    RepoRef.FORK to listOf(
                        mergedPr(7, mergedAt = Instant.parse("2026-10-01T09:00:00Z"), updatedAt = recent),
                        mergedPr(8, mergedAt = recent),
                    ),
                ),
            ),
            now,
        )
        assertEquals(listOf(8), digest.mergedPrsByRepo[RepoRef.FORK]?.map { it.number })
    }

    @Test
    fun `a full page that ends inside the window is flagged as truncated`() {
        val recent = Instant.parse("2026-12-30T09:00:00Z")
        val old = Instant.parse("2026-12-01T09:00:00Z")
        fun digestFor(prs: List<ForkPrSummary>) =
            WeeklyDigestFormatter.aggregate(WeeklyDigestSources(prsByRepo = mapOf(RepoRef.FORK to prs), prLimit = 2), now)

        val cut = digestFor(listOf(mergedPr(1, recent), mergedPr(2, recent)))
        assertEquals(setOf(DigestSource(DigestSourceKind.PULL_REQUESTS, RepoRef.FORK)), cut.truncated)
        assertTrue(WeeklyDigestFormatter.formatMarkdown(cut).contains("List truncated"))

        val complete = digestFor(listOf(mergedPr(1, recent), mergedPr(2, old)))
        assertTrue(complete.truncated.isEmpty())
    }

    @Test
    fun `offline mode cannot publish`() {
        assertThrows<IllegalArgumentException> {
            WeeklyDigestCliOptions.parse(arrayOf("--generate-weekly-digest", "--offline", "--publish-state"))
        }
    }
}
