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
import net.aikit.ossmaintainer.cli.FixBranchCli
import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.domain.FixPlan
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.github.CreatedForkPr
import net.aikit.ossmaintainer.github.ForkCommit
import net.aikit.ossmaintainer.github.ForkFileChange
import net.aikit.ossmaintainer.github.GitHubForkBranchPrPort
import net.aikit.ossmaintainer.github.GitHubForkPrException
import net.aikit.ossmaintainer.github.GitHubRestForkPrPort
import net.aikit.ossmaintainer.github.GitHubStateBranchException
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

    private val samplePatch = listOf(ForkFileChange("src/main/kotlin/RagFilter.kt", "class RagFilter // fixed\n"))

    /** Mirrors GitHub: a PR needs a branch whose content differs from base, and refs cannot be created twice. */
    private class RecordingForkPort(var failNextPr: Boolean = false) : GitHubForkBranchPrPort {
        val base = ForkCommit("a".repeat(40), "base-tree")
        val branches = mutableMapOf("main" to base)
        val commits = mutableMapOf(base.sha to base)
        val createdBranches = mutableListOf<Triple<RepoRef, String, String>>()
        val openedPrs = mutableListOf<Map<String, Any>>()

        override fun branchHead(repo: RepoRef, branchName: String): ForkCommit? = branches[branchName]

        override fun commitFiles(repo: RepoRef, base: ForkCommit, message: String, files: List<ForkFileChange>): ForkCommit =
            ForkCommit("%040x".format(commits.size), "tree-${files.hashCode()}").also { commits[it.sha] = it }

        override fun createBranch(repo: RepoRef, branchName: String, fromSha: String) {
            check(branchName !in branches) { "Reference already exists" }
            branches[branchName] = commits.getValue(fromSha)
            createdBranches += Triple(repo, branchName, fromSha)
        }

        override fun findOpenPullRequest(repo: RepoRef, headBranch: String): CreatedForkPr? =
            openedPrs.firstOrNull { it["headBranch"] == headBranch }
                ?.let { CreatedForkPr(321, "https://github.com/${repo.fullName}/pull/321", headBranch, "main", false) }

        override fun openPullRequest(
            repo: RepoRef,
            title: String,
            headBranch: String,
            baseBranch: String,
            body: String,
            draft: Boolean,
        ): CreatedForkPr {
            check(branches.getValue(headBranch).treeSha != branches.getValue(baseBranch).treeSha) { "No commits between branches" }
            if (failNextPr) {
                failNextPr = false
                throw GitHubForkPrException("HTTP 502", statusCode = 502)
            }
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
                changes = samplePatch,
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
                    changes = samplePatch,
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
                    changes = samplePatch,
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
                changes = samplePatch,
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
                changes = samplePatch,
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
                changes = samplePatch,
                enableForkPr = true,
            ),
        )
        assertEquals(FixAttemptStatus.PR_OPENED, openedRes.status)
        assertEquals(321, openedRes.prNumber)
        assertEquals(1, port.createdBranches.size)
        assertEquals(1, port.openedPrs.size)

        val serializedJsonl = ledger.allRecords().joinToString("\n") { ledger.serializeLine(it) }
        val reloadedLedger = FixAttemptLedger()
        // VERIFICATION_FAILED, then STARTED + PR_OPENED
        assertEquals(3, reloadedLedger.loadFromJsonl(serializedJsonl))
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
                changes = samplePatch,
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
            val baseSha = "b".repeat(40)
            val fixSha = "c".repeat(40)
            var branchSha: String? = null
            server.createContext("/repos/AIKitLLC/embabel-agent") { ex ->
                val path = ex.requestURI.path.removePrefix("/repos/AIKitLLC/embabel-agent")
                val body = ex.requestBody.bufferedReader().readText()
                receivedPaths += "${ex.requestMethod} $path"
                if (ex.requestMethod == "POST") {
                    receivedAuthHeaders += ex.requestHeaders.getFirst("Authorization") ?: ""
                    receivedBodies += body
                }
                val (status, response) = when ("${ex.requestMethod} $path") {
                    "GET /git/ref/heads/main" -> 200 to """{"object":{"sha":"$baseSha"}}"""
                    "GET /git/commits/$baseSha" -> 200 to """{"tree":{"sha":"base-tree"}}"""
                    "POST /git/trees" -> 201 to """{"sha":"fix-tree"}"""
                    "POST /git/commits" -> 201 to """{"sha":"$fixSha"}"""
                    "POST /git/refs" -> {
                        branchSha = Regex("[0-9a-f]{40}").find(body)?.value
                        201 to "{}"
                    }
                    // Like GitHub: 422 when head has no commits on top of base.
                    "POST /pulls" -> if (branchSha == fixSha) {
                        201 to """{"number":404,"html_url":"https://github.com/AIKitLLC/embabel-agent/pull/404","draft":false}"""
                    } else {
                        422 to """{"message":"No commits between main and head"}"""
                    }
                    else -> 404 to """{"message":"Not Found"}"""
                }
                val payload = response.toByteArray(StandardCharsets.UTF_8)
                ex.sendResponseHeaders(status, payload.size.toLong())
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
                    changes = samplePatch,
                    enableForkPr = true,
                ),
            )
            assertEquals(FixAttemptStatus.PR_OPENED, res.status)
            assertEquals(404, res.prNumber)
            assertEquals(List(3) { RepoRef.FORK }, downscopedTokensRequestedFor)
            assertEquals(
                listOf(
                    "GET /git/ref/heads/main",
                    "GET /git/commits/$baseSha",
                    "GET /git/ref/heads/fix/issue-777-ragfilter-npe",
                    "POST /git/trees",
                    "POST /git/commits",
                    "POST /git/refs",
                    "POST /pulls",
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

    private fun liveExecutor(port: GitHubForkBranchPrPort, ledger: FixAttemptLedger = FixAttemptLedger(), store: GitHubStateBranchStore? = null): FixBranchExecutor {
        val settings = OssMaintainerSettings(dryRun = false)
        val ks = KillSwitch(settings, env = { null }, fileExists = { false })
        return FixBranchExecutor(settings, ks, WriteGuard(settings, ks), port, ledger, store, clock)
    }

    private fun liveRequest(changes: List<ForkFileChange> = samplePatch) = FixBranchExecutionRequest(
        issueUpdatedAt = issueUpdatedAt,
        plan = samplePlan(),
        verification = passingVerification(),
        changes = changes,
        enableForkPr = true,
    )

    @Test
    fun `interrupted attempt is recorded and resumes on the existing branch`() {
        val port = RecordingForkPort(failNextPr = true)
        val ledger = FixAttemptLedger()
        assertThrows<GitHubForkPrException> { liveExecutor(port, ledger).execute(liveRequest()) }
        assertEquals(listOf(FixAttemptStatus.STARTED), ledger.allRecords().map { it.status })
        assertEquals(1, port.createdBranches.size)

        assertEquals(FixAttemptStatus.PR_OPENED, liveExecutor(port, ledger).execute(liveRequest()).status)
        assertEquals(1, port.createdBranches.size)
        assertEquals(1, port.openedPrs.size)
    }

    @Test
    fun `existing open PR is adopted and a branch with other content is left for a human`() {
        val port = RecordingForkPort()
        assertEquals(FixAttemptStatus.PR_OPENED, liveExecutor(port).execute(liveRequest()).status)
        // Lost ledger: the open PR is found on GitHub instead of being duplicated.
        assertEquals(321, liveExecutor(port).execute(liveRequest()).prNumber)
        assertEquals(1, port.openedPrs.size)

        port.openedPrs.clear()
        val other = listOf(ForkFileChange("src/main/kotlin/RagFilter.kt", "class RagFilter // other\n"))
        assertEquals(FixAttemptStatus.BRANCH_CONFLICT, liveExecutor(port).execute(liveRequest(other)).status)
        assertTrue(port.openedPrs.isEmpty())
    }

    /** In-memory `triage-state` branch behind the GitHub contents API. */
    private fun withStateStore(readStatus: Int = 200, block: (GitHubStateBranchStore) -> Unit) {
        var stored: String? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val body = ex.requestBody.bufferedReader().readText()
            val (status, response) = when {
                ex.requestMethod == "PUT" -> {
                    stored = Regex("\"content\":\"([^\"]*)\"").find(body)!!.groupValues[1]
                    200 to """{"content":{"sha":"s"}}"""
                }
                readStatus != 200 -> readStatus to "{}"
                stored == null -> 404 to "{}"
                else -> 200 to """{"sha":"s","content":"$stored"}"""
            }
            val bytes = response.toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val settings = OssMaintainerSettings(dryRun = false)
            val ks = KillSwitch(settings, env = { null }, fileExists = { false })
            block(
                GitHubStateBranchStore(
                    writeGuard = WriteGuard(settings, ks),
                    gate = OutboundGate(ks, RateLimiter(20, clock), clock = clock),
                    baseUrl = "http://127.0.0.1:${server.address.port}",
                    env = { null },
                    writeTokenProvider = { "state-token" },
                ),
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `persisted ledger blocks a duplicate PR in a new process`() = withStateStore { store ->
        assertEquals(FixAttemptStatus.PR_OPENED, liveExecutor(RecordingForkPort(), store = store).execute(liveRequest()).status)

        val freshPort = RecordingForkPort()
        assertEquals(FixAttemptStatus.SKIPPED_DUPLICATE, liveExecutor(freshPort, store = store).execute(liveRequest()).status)
        assertTrue(freshPort.createdBranches.isEmpty())
    }

    @Test
    fun `unreadable ledger stops the run before any write`() = withStateStore(readStatus = 403) { store ->
        val port = RecordingForkPort()
        assertThrows<GitHubStateBranchException> { liveExecutor(port, store = store).execute(liveRequest()) }
        assertTrue(port.createdBranches.isEmpty())
        assertTrue(port.openedPrs.isEmpty())
    }

    @Test
    fun `fix commits reject unsafe paths and secret-like content`() {
        val settings = OssMaintainerSettings(dryRun = false)
        val ks = KillSwitch(settings, env = { null }, fileExists = { false })
        val rest = GitHubRestForkPrPort(
            writeGuard = WriteGuard(settings, ks),
            gate = OutboundGate(ks, RateLimiter(20, clock), clock = clock),
            forkWriteTokenProvider = { "unused-token" },
            baseUrl = "http://127.0.0.1:1",
        )
        val base = ForkCommit("b".repeat(40), "base-tree")
        val token = "gh" + "p_" + "Z9y8X7w6V5u4T3s2R1q0P9o8"
        val bad = listOf(
            ForkFileChange("../outside.kt", "x"),
            ForkFileChange("/etc/passwd", "x"),
            ForkFileChange(".github/workflows/ci.yml", "x"),
            ForkFileChange("src/Leak.kt", "val t = \"$token\""),
        )
        for (file in bad) {
            assertThrows<IllegalArgumentException>(file.path) { rest.commitFiles(RepoRef.FORK, base, "fix", listOf(file)) }
        }
        assertThrows<WriteBlocked> { rest.commitFiles(RepoRef.UPSTREAM, base, "fix", samplePatch) }
    }

    @Test
    fun `CLI request file is parsed strictly and execute-fix is reachable from options`() {
        val json = """
            {"upstreamRepo":"embabel/embabel-agent","issueUpdatedAt":"2026-12-30T10:00:00Z",
             "plan":{"issueNumber":777,"issueUrl":"https://github.com/embabel/embabel-agent/issues/777","issueTitleExcerpt":"NPE",
              "targetRepo":"AIKitLLC/embabel-agent","proposedBranch":"fix/issue-777-npe","summary":"s","suspectedScope":"c",
              "testFirstSteps":["t"],"riskNotes":[],"generatedBy":"harness"},
             "verification":{"reproFailingTestVerified":true,"reproTestCommand":"a","reproTestOutput":"b","postFixTestsPassed":true,
              "postFixTestCommand":"c","postFixTestOutput":"d","arcadeNewSmells":0,"arcadeNewCycles":0,
              "arcadeDeltaSummary":"e","redteamDoctrineVerdict":"pass"},
             "changes":[{"path":"src/A.kt","content":"class A\n"}]}
        """.trimIndent()
        val request = FixBranchCli.parseRequest(json, enableForkPr = false)
        assertEquals(listOf(ForkFileChange("src/A.kt", "class A\n")), request.changes)
        assertTrue(request.verification.allPassed())

        assertThrows<IllegalArgumentException> { FixBranchCli.parseRequest(json.replace("\"arcadeNewCycles\":0,", ""), false) }
        assertThrows<IllegalArgumentException> {
            FixBranchCli.parseRequest(json.replace("\"postFixTestsPassed\":true", "\"postFixTestsPassed\":\"true\""), false)
        }
        assertEquals("req.json", CliOptions.resolve(arrayOf("--execute-fix=req.json"), env = { null }).executeFixPath.toString())
    }
}
