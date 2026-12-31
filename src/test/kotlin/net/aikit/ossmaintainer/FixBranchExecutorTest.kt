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
import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.domain.FixPlan
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.github.CreatedForkPr
import net.aikit.ossmaintainer.github.GitHubForkBranchPrPort
import net.aikit.ossmaintainer.github.GitHubRestForkPrPort
import net.aikit.ossmaintainer.github.GitHubStateBranchStore
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.KillSwitchEngaged
import net.aikit.ossmaintainer.guard.OutboundGate
import net.aikit.ossmaintainer.guard.RateLimiter
import net.aikit.ossmaintainer.guard.WriteBlocked
import net.aikit.ossmaintainer.guard.WriteGuard
import net.aikit.ossmaintainer.triage.FixAttemptLedger
import net.aikit.ossmaintainer.triage.FixAttemptStatus
import net.aikit.ossmaintainer.triage.FixBranchExecutionRequest
import net.aikit.ossmaintainer.triage.FixBranchExecutor
import net.aikit.ossmaintainer.triage.FixVerificationEvidence
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class FixBranchExecutorTest {

    private val now = Instant.parse("2026-12-31T15:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val issueUpdatedAt = Instant.parse("2026-12-30T10:00:00Z")

    private fun samplePlan(targetRepo: RepoRef = RepoRef.FORK, summary: String = "Fix null handling in RagFilter"): FixPlan = FixPlan(
        issueNumber = 777,
        issueUrl = "https://github.com/embabel/embabel-agent/issues/777",
        issueTitleExcerpt = "RagFilter NPE on empty metadata",
        targetRepo = targetRepo,
        proposedBranch = "fix/issue-777-ragfilter-npe",
        summary = summary,
        suspectedScope = "embabel-agent-rag-core",
        testFirstSteps = listOf("Write failing unit test", "Apply minimal fix", "Run mvn verify"),
        riskNotes = listOf("Zero API changes"),
        generatedBy = "deterministic-tdd-template",
        dryRun = true,
    )

    private fun passingVerification(
        reproOutput: String = "Tests run: 1, Failures: 1 (NullPointerException at RagFilter.kt:42)",
        postFixOutput: String = "Tests run: 14, Failures: 0, Errors: 0",
    ): FixVerificationEvidence = FixVerificationEvidence(
        reproFailingTestVerified = true,
        reproTestCommand = "mvn -pl embabel-agent-rag/embabel-agent-rag-core -Dtest=RagFilterTest test",
        reproTestOutput = reproOutput,
        postFixTestsPassed = true,
        postFixTestCommand = "mvn -pl embabel-agent-rag/embabel-agent-rag-core -B verify",
        postFixTestOutput = postFixOutput,
        arcadeNewSmells = 0,
        arcadeNewCycles = 0,
        arcadeDeltaSummary = "L1 cycles: 0 -> 0; L2 smells: 10 -> 10 (+0)",
        redteamDoctrineVerdict = "pass",
    )

    private class RecordingForkPort : GitHubForkBranchPrPort {
        val createdBranches = mutableListOf<Triple<RepoRef, String, String>>()
        val openedPrs = mutableListOf<Map<String, Any>>()

        override fun branchHeadSha(repo: RepoRef, branchName: String): String =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

        override fun createBranch(repo: RepoRef, branchName: String, fromSha: String) {
            createdBranches += Triple(repo, branchName, fromSha)
        }

        override fun openPullRequest(
            repo: RepoRef,
            title: String,
            headBranch: String,
            baseBranch: String,
            body: String,
            draft: Boolean,
        ): CreatedForkPr {
            openedPrs += mapOf(
                "repo" to repo,
                "title" to title,
                "headBranch" to headBranch,
                "baseBranch" to baseBranch,
                "body" to body,
                "draft" to draft,
            )
            return CreatedForkPr(
                number = 321,
                url = "https://github.com/${repo.fullName}/pull/321",
                headBranch = headBranch,
                baseBranch = baseBranch,
                draft = draft,
            )
        }
    }

    @Test
    fun `dry-run is default via CLI and executor performs zero GitHub writes without opt-in`() {
        val defaultOpts = CliOptions.resolve(emptyArray(), env = { null })
        assertFalse(defaultOpts.enableForkPr)
        assertTrue(CliOptions.resolve(emptyArray(), env = { if (it == FixBranchExecutor.ENABLE_FORK_PR_ENV) "true" else null }).enableForkPr)
        assertTrue(CliOptions.resolve(arrayOf("--enable-fork-pr"), env = { null }).enableForkPr)

        val settings = OssMaintainerSettings(dryRun = true)
        val ks = KillSwitch(settings, env = { null }, fileExists = { false })
        val port = RecordingForkPort()
        val executor = FixBranchExecutor(
            settings = settings,
            killSwitch = ks,
            writeGuard = WriteGuard(settings, ks),
            forkPort = port,
            clock = clock,
        )

        val res = executor.execute(
            FixBranchExecutionRequest(
                issueUpdatedAt = issueUpdatedAt,
                plan = samplePlan(),
                verification = passingVerification(),
                enableForkPr = false,
            ),
        )
        assertEquals(FixAttemptStatus.DRY_RUN, res.status)
        assertTrue(res.dryRun)
        assertNull(res.prNumber)
        assertTrue(port.createdBranches.isEmpty())
        assertTrue(port.openedPrs.isEmpty())
        assertTrue(res.renderedPrBody.contains("AI-assisted draft"))
        assertTrue(res.renderedPrBody.contains("Human merge required"))
    }

    @Test
    fun `upstream embabel-agent is strictly unreachable for any write operation`() {
        val settings = OssMaintainerSettings(dryRun = false)
        val ks = KillSwitch(settings, env = { null }, fileExists = { false })
        val guard = WriteGuard(settings, ks)
        val port = RecordingForkPort()
        val executor = FixBranchExecutor(
            settings = settings,
            killSwitch = ks,
            writeGuard = guard,
            forkPort = port,
            clock = clock,
        )

        assertThrows<WriteBlocked> {
            executor.execute(
                FixBranchExecutionRequest(
                    issueUpdatedAt = issueUpdatedAt,
                    plan = samplePlan(targetRepo = RepoRef.UPSTREAM),
                    verification = passingVerification(),
                    enableForkPr = true,
                ),
            )
        }
        assertTrue(port.createdBranches.isEmpty())
        assertTrue(port.openedPrs.isEmpty())

        // Also verify REST port itself blocks upstream writes via WriteGuard
        val gate = OutboundGate(ks, RateLimiter(20, clock), clock = clock)
        val restPort = GitHubRestForkPrPort(
            writeGuard = guard,
            gate = gate,
            forkWriteTokenProvider = { "unused-token" },
            baseUrl = "http://127.0.0.1:1",
        )
        assertThrows<WriteBlocked> {
            restPort.createBranch(RepoRef.UPSTREAM, "fix/issue-777-test", "a".repeat(40))
        }
        assertThrows<WriteBlocked> {
            restPort.openPullRequest(RepoRef.UPSTREAM, "title", "fix/issue-777-test", "main", "body")
        }
    }

    @Test
    fun `kill switch stops execution before any work or GitHub call`() {
        val settings = OssMaintainerSettings(dryRun = false)
        val engagedKs = KillSwitch(settings, env = { if (it == "OSM_KILL") "true" else null }, fileExists = { false })
        val port = RecordingForkPort()
        val executor = FixBranchExecutor(
            settings = settings,
            killSwitch = engagedKs,
            writeGuard = WriteGuard(settings, engagedKs),
            forkPort = port,
            clock = clock,
        )

        assertThrows<KillSwitchEngaged> {
            executor.execute(
                FixBranchExecutionRequest(
                    issueUpdatedAt = issueUpdatedAt,
                    plan = samplePlan(),
                    verification = passingVerification(),
                    enableForkPr = true,
                ),
            )
        }
        assertTrue(port.createdBranches.isEmpty())
        assertTrue(port.openedPrs.isEmpty())
    }

    @Test
    fun `attempt ledger prevents duplicate fork PRs and loops on failed verification`() {
        val settings = OssMaintainerSettings(dryRun = false)
        val ks = KillSwitch(settings, env = { null }, fileExists = { false })
        val ledger = FixAttemptLedger()
        val port = RecordingForkPort()
        val executor = FixBranchExecutor(
            settings = settings,
            killSwitch = ks,
            writeGuard = WriteGuard(settings, ks),
            forkPort = port,
            ledger = ledger,
            clock = clock,
        )

        // 1. Failed verification records VERIFICATION_FAILED and blocks retries on same revision
        val badVerif = passingVerification().copy(arcadeNewSmells = 2)
        val failedRes = executor.execute(
            FixBranchExecutionRequest(
                issueUpdatedAt = issueUpdatedAt,
                plan = samplePlan(),
                verification = badVerif,
                enableForkPr = true,
            ),
        )
        assertEquals(FixAttemptStatus.VERIFICATION_FAILED, failedRes.status)
        assertTrue(port.openedPrs.isEmpty())

        val retryRes = executor.execute(
            FixBranchExecutionRequest(
                issueUpdatedAt = issueUpdatedAt,
                plan = samplePlan(),
                verification = passingVerification(),
                enableForkPr = true,
            ),
        )
        assertEquals(FixAttemptStatus.SKIPPED_DUPLICATE, retryRes.status)
        assertTrue(port.openedPrs.isEmpty())

        // 2. Updated issue timestamp opens a PR once, then reloads into a fresh ledger and blocks duplicate
        val newerUpdatedAt = Instant.parse("2026-12-31T10:00:00Z")
        val openedRes = executor.execute(
            FixBranchExecutionRequest(
                issueUpdatedAt = newerUpdatedAt,
                plan = samplePlan(),
                verification = passingVerification(),
                enableForkPr = true,
            ),
        )
        assertEquals(FixAttemptStatus.PR_OPENED, openedRes.status)
        assertEquals(321, openedRes.prNumber)
        assertEquals(1, port.createdBranches.size)
        assertEquals(1, port.openedPrs.size)

        val serializedJsonl = ledger.allRecords().joinToString("\n") { ledger.serializeLine(it) }
        val reloadedLedger = FixAttemptLedger()
        assertEquals(2, reloadedLedger.loadFromJsonl(serializedJsonl))
        assertTrue(reloadedLedger.hasPriorAttempt("embabel/embabel-agent#777@$newerUpdatedAt"))

        val dupExecutor = FixBranchExecutor(
            settings = settings,
            killSwitch = ks,
            writeGuard = WriteGuard(settings, ks),
            forkPort = port,
            ledger = reloadedLedger,
            clock = clock,
        )
        val dupRes = dupExecutor.execute(
            FixBranchExecutionRequest(
                issueUpdatedAt = newerUpdatedAt,
                plan = samplePlan(),
                verification = passingVerification(),
                enableForkPr = true,
            ),
        )
        assertEquals(FixAttemptStatus.SKIPPED_DUPLICATE, dupRes.status)
        assertEquals(1, port.openedPrs.size)
    }

    @Test
    fun `PR body passes Redactor and includes before-after test output, ARCADE gate evidence, and downscoped tokenForForkPr HTTP contract`() {
        val syntheticToken = listOf("gh", "p_").joinToString("") + "Z9y8X7w6V5u4T3s2R1q0P9o8"
        val receivedPaths = mutableListOf<String>()
        val receivedAuthHeaders = mutableListOf<String>()
        val receivedBodies = mutableListOf<String>()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/repos/AIKitLLC/embabel-agent/git/ref/heads/main") { ex ->
                receivedPaths += "${ex.requestMethod} ${ex.requestURI.path}"
                val payload = """{"object":{"sha":"${"b".repeat(40)}"}}""".toByteArray(StandardCharsets.UTF_8)
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
            server.createContext("/repos/AIKitLLC/embabel-agent/git/refs") { ex ->
                receivedPaths += "${ex.requestMethod} ${ex.requestURI.path}"
                receivedAuthHeaders += ex.requestHeaders.getFirst("Authorization") ?: ""
                receivedBodies += ex.requestBody.bufferedReader().readText()
                val payload = """{"ref":"refs/heads/fix/issue-777-ragfilter-npe"}""".toByteArray(StandardCharsets.UTF_8)
                ex.sendResponseHeaders(201, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
            server.createContext("/repos/AIKitLLC/embabel-agent/pulls") { ex ->
                receivedPaths += "${ex.requestMethod} ${ex.requestURI.path}"
                receivedAuthHeaders += ex.requestHeaders.getFirst("Authorization") ?: ""
                receivedBodies += ex.requestBody.bufferedReader().readText()
                val payload = """{"number":404,"html_url":"https://github.com/AIKitLLC/embabel-agent/pull/404","draft":false}""".toByteArray(StandardCharsets.UTF_8)
                ex.sendResponseHeaders(201, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
            server.start()

            val settings = OssMaintainerSettings(dryRun = false)
            val ks = KillSwitch(settings, env = { null }, fileExists = { false })
            val guard = WriteGuard(settings, ks)
            val gate = OutboundGate(ks, RateLimiter(20, clock), clock = clock)
            val downscopedTokensRequestedFor = mutableListOf<RepoRef>()
            val restPort = GitHubRestForkPrPort(
                writeGuard = guard,
                gate = gate,
                readTokenProvider = { "read-token" },
                forkWriteTokenProvider = { target ->
                    downscopedTokensRequestedFor += target
                    "downscoped-fork-token"
                },
                baseUrl = "http://127.0.0.1:${server.address.port}",
            )
            val executor = FixBranchExecutor(
                settings = settings,
                killSwitch = ks,
                writeGuard = guard,
                forkPort = restPort,
                clock = clock,
            )

            val res = executor.execute(
                FixBranchExecutionRequest(
                    issueUpdatedAt = issueUpdatedAt,
                    plan = samplePlan(summary = "Fix filter with leaked $syntheticToken"),
                    verification = passingVerification(
                        reproOutput = "FAILED with Authorization: Bearer top.secret.value",
                    ),
                    enableForkPr = true,
                ),
            )
            assertEquals(FixAttemptStatus.PR_OPENED, res.status)
            assertEquals(404, res.prNumber)
            assertEquals(listOf(RepoRef.FORK, RepoRef.FORK), downscopedTokensRequestedFor)
            assertEquals(
                listOf(
                    "GET /repos/AIKitLLC/embabel-agent/git/ref/heads/main",
                    "POST /repos/AIKitLLC/embabel-agent/git/refs",
                    "POST /repos/AIKitLLC/embabel-agent/pulls",
                ),
                receivedPaths,
            )
            assertTrue(receivedAuthHeaders.all { it == "Bearer downscoped-fork-token" })
            val prRequestBody = receivedBodies.last()
            assertFalse(prRequestBody.contains(syntheticToken))
            assertFalse(prRequestBody.contains("top.secret.value"))
            assertTrue(prRequestBody.contains("[REDACTED]"))
            assertTrue(prRequestBody.contains("AI-assisted draft"))
            assertTrue(prRequestBody.contains("Human merge required"))
            assertTrue(prRequestBody.contains("ARCADE 2-Level FQN"))
            assertTrue(prRequestBody.contains("Tests run: 14, Failures: 0"))
            assertEquals("history/fix-attempts.jsonl", GitHubStateBranchStore.FIX_ATTEMPTS_HISTORY_PATH)
        } finally {
            server.stop(0)
        }
    }
}
