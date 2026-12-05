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
import net.aikit.ossmaintainer.cli.CliOptions
import net.aikit.ossmaintainer.cli.TriageReportFormatter
import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.domain.ForkCiRun
import net.aikit.ossmaintainer.domain.ForkHealthSnapshot
import net.aikit.ossmaintainer.domain.ForkPrSummary
import net.aikit.ossmaintainer.domain.RankedItem
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.domain.SyncLag
import net.aikit.ossmaintainer.domain.TriageRanking
import net.aikit.ossmaintainer.domain.UpstreamItem
import net.aikit.ossmaintainer.domain.WorkKind
import net.aikit.ossmaintainer.github.GitHubPublishException
import net.aikit.ossmaintainer.github.GitHubRestReadPort
import net.aikit.ossmaintainer.github.GitHubStatusIssuePublisher
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.OutboundGate
import net.aikit.ossmaintainer.guard.WriteBlocked
import net.aikit.ossmaintainer.guard.WriteGuard
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class GitHubVisibilityTest {

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private val now = Instant.parse("2026-12-05T19:30:00Z")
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
    fun `GitHubRestReadPort parses fork workflow runs, pull requests, and issue comment counts`() {
        server.createContext("/repos/AIKitLLC/embabel-agent/actions/runs") { ex ->
            val body = """
                {
                  "workflow_runs": [
                    {
                      "id": 40389398447,
                      "name": "Deploy Snapshots",
                      "status": "completed",
                      "conclusion": "failure",
                      "created_at": "2026-10-26T19:44:18Z",
                      "html_url": "https://github.com/AIKitLLC/embabel-agent/actions/runs/40389398447"
                    }
                  ]
                }
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/repos/AIKitLLC/embabel-agent/pulls") { ex ->
            val body = """
                [
                  {
                    "number": 8,
                    "title": "perf(planner,rag): hoist A* action sorting",
                    "state": "closed",
                    "merged_at": "2026-12-05T19:19:28Z",
                    "head": {"ref": "perf/astar-goap-planner-and-rag-cache"},
                    "updated_at": "2026-12-05T19:19:28Z",
                    "html_url": "https://github.com/AIKitLLC/embabel-agent/pull/8"
                  },
                  {
                    "number": 4,
                    "title": "chore(sync): merge upstream",
                    "state": "open",
                    "merged_at": null,
                    "head": {"ref": "sync/upstream-2026-12"},
                    "updated_at": "2026-12-05T15:34:44Z",
                    "html_url": "https://github.com/AIKitLLC/embabel-agent/pull/4"
                  }
                ]
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/repos/embabel/embabel-agent/issues") { ex ->
            val body = """
                [
                  {
                    "number": 2307,
                    "title": "Parallel tool batches swallow exception",
                    "body": "details",
                    "labels": [],
                    "comments": 5,
                    "updated_at": "2026-12-04T15:19:04Z",
                    "html_url": "https://github.com/embabel/embabel-agent/issues/2307"
                  }
                ]
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        val port = GitHubRestReadPort(baseUrl = baseUrl, env = { null }, clock = clock)
        val runs = port.recentWorkflowRuns(RepoRef.FORK, 5)
        assertEquals(1, runs.size)
        assertEquals("Deploy Snapshots", runs[0].workflowName)
        assertEquals("failure", runs[0].conclusion)

        val prs = port.pullRequests(RepoRef.FORK, 10)
        assertEquals(2, prs.size)
        assertTrue(prs[0].merged)
        assertFalse(prs[1].merged)
        assertEquals("open", prs[1].state)

        val issues = port.openItems(RepoRef.UPSTREAM, 5)
        assertEquals(5, issues[0].commentCount)
    }

    @Test
    fun `GitHubStatusIssuePublisher is strictly locked to AGENT_REPO, enforces dryRun, and redacts secrets`() {
        val calls = AtomicInteger(0)
        val lastMethod = AtomicReference<String>()
        val lastBody = AtomicReference<String>()
        server.createContext("/repos/AIKitLLC/oss-maintainer-agent/issues/13") { ex ->
            calls.incrementAndGet()
            lastMethod.set(ex.requestMethod)
            lastBody.set(ex.requestBody.readBytes().toString(StandardCharsets.UTF_8))
            val body = """{"id":13}""".toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/repos/AIKitLLC/oss-maintainer-agent/issues/13/comments") { ex ->
            calls.incrementAndGet()
            lastMethod.set(ex.requestMethod)
            lastBody.set(ex.requestBody.readBytes().toString(StandardCharsets.UTF_8))
            val body = """{"id":99}""".toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(201, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        // Dry-run blocks all publishes
        val drySettings = OssMaintainerSettings(dryRun = true)
        val dryPublisher = GitHubStatusIssuePublisher(
            writeGuard = WriteGuard(drySettings, off),
            gate = OutboundGate.from(drySettings, off, clock),
            baseUrl = baseUrl,
            env = { if (it == GitHubStatusIssuePublisher.STATUS_TOKEN_ENV) "github_pat_1234567890abcdefghij12345" else null },
        )
        assertThrows<WriteBlocked> { dryPublisher.updateStatusIssue(RepoRef.AGENT_REPO, 13, "status") }
        assertThrows<WriteBlocked> { dryPublisher.postStatusComment(RepoRef.AGENT_REPO, 13, "digest") }
        assertEquals(0, calls.get())

        // Live mode blocks UPSTREAM and FORK — ONLY AGENT_REPO is permitted
        val liveSettings = OssMaintainerSettings(dryRun = false)
        val livePublisher = GitHubStatusIssuePublisher(
            writeGuard = WriteGuard(liveSettings, off),
            gate = OutboundGate.from(liveSettings, off, clock),
            baseUrl = baseUrl,
            env = { if (it == GitHubStatusIssuePublisher.STATUS_TOKEN_ENV) "github_pat_1234567890abcdefghij12345" else null },
        )
        assertThrows<WriteBlocked> { livePublisher.updateStatusIssue(RepoRef.UPSTREAM, 2315, "nope") }
        assertThrows<WriteBlocked> { livePublisher.updateStatusIssue(RepoRef.FORK, 4, "nope") }
        assertThrows<WriteBlocked> { livePublisher.postStatusComment(RepoRef.UPSTREAM, 2315, "nope") }
        assertThrows<WriteBlocked> { livePublisher.postStatusComment(RepoRef.FORK, 4, "nope") }
        assertEquals(0, calls.get())

        // Allowed on AGENT_REPO, and secret-like strings are redacted before transmission
        livePublisher.updateStatusIssue(RepoRef.AGENT_REPO, 13, "Body with AIzaSyA12345678901234567890123456789012")
        assertEquals("PATCH", lastMethod.get())
        assertFalse(lastBody.get().contains("AIzaSy"))
        assertTrue(lastBody.get().contains("[REDACTED]"))

        livePublisher.postStatusComment(RepoRef.AGENT_REPO, 13, "Digest with ghp_1234567890abcdefghijklmnop")
        assertEquals("POST", lastMethod.get())
        assertFalse(lastBody.get().contains("ghp_1234567890"))
        assertTrue(lastBody.get().contains("[REDACTED]"))
        assertEquals(2, calls.get())

        // Missing dedicated status token fails closed (never falls back to GITHUB_TOKEN)
        val noTokenPublisher = GitHubStatusIssuePublisher(
            writeGuard = WriteGuard(liveSettings, off),
            gate = OutboundGate.from(liveSettings, off, clock),
            baseUrl = baseUrl,
            env = { if (it == "GITHUB_TOKEN") "ghp_shouldNotBeUsed1234567890abcdef" else null },
        )
        assertThrows<GitHubPublishException> { noTokenPublisher.updateStatusIssue(RepoRef.AGENT_REPO, 13, "hi") }
    }

    @Test
    fun `formatter renders M-FORK-CI, M-FIX-BRANCHES, comment count, and compact digest`() {
        val syncLag = SyncLag(ahead = 9, behind = 2, checkedAt = now)
        val health = ForkHealthSnapshot(
            fork = RepoRef.FORK,
            syncLag = syncLag,
            recentCiRuns = listOf(
                ForkCiRun(101L, "Deploy Snapshots", "completed", "failure", now, "https://example.invalid/runs/101"),
            ),
            pullRequests = listOf(
                ForkPrSummary(8, "perf fix", "closed", merged = true, "perf/astar", now, "https://example.invalid/pr/8"),
                ForkPrSummary(4, "sync upstream", "open", merged = false, "sync/main", now, "https://example.invalid/pr/4"),
            ),
            checkedAt = now,
        )
        val ranking = TriageRanking(
            repo = RepoRef.UPSTREAM,
            items = listOf(
                RankedItem(
                    UpstreamItem(2307, "Bug", "", emptySet(), false, now, "https://example.invalid/2307", commentCount = 5),
                    WorkKind.BUG,
                    0.994,
                    listOf("kind=BUG"),
                    injectionSuspected = false,
                ),
            ),
            dryRun = true,
        )

        val md = TriageReportFormatter.toMarkdown(ranking, syncLag, health)
        assertTrue(md.contains("M-FORK-CI"))
        assertTrue(md.contains("Deploy Snapshots"))
        assertTrue(md.contains("M-FIX-BRANCHES`: 1 open, 1 merged"))
        assertTrue(md.contains("| 1 | [#2307]"))
        assertTrue(md.contains("| 5 |"))

        val digest = TriageReportFormatter.toCompactDigestComment(ranking, health)
        assertTrue(digest.contains("M-SYNC-LAG"))
        assertTrue(digest.contains("M-FORK-CI"))
        assertTrue(digest.contains("M-FIX-BRANCHES"))
        assertTrue(digest.contains("#2307"))

        val json = JsonMapper.builder().build().readTree(TriageReportFormatter.toJson(ranking, syncLag, health))
        assertEquals(1, json.path("forkHealth").path("recentCiRuns").size())
        assertEquals(2, json.path("forkHealth").path("pullRequests").size())
        assertEquals(5, json.path("items").get(0).path("commentCount").asInt())
    }

    @Test
    fun `CliOptions requires statusIssueNumber whenever publishing is requested`() {
        assertThrows<IllegalArgumentException> { CliOptions.parse(arrayOf("--publish-status")) }
        assertThrows<IllegalArgumentException> { CliOptions.parse(arrayOf("--post-status-comment")) }
        val ok = CliOptions.resolve(arrayOf("--publish-status", "--status-issue=13")) { null }
        assertTrue(ok.publishStatus)
        assertEquals(13, ok.statusIssueNumber)
    }
}
