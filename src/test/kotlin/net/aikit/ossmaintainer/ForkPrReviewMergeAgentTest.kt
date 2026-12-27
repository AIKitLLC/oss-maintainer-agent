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

import com.embabel.agent.api.annotation.Agent
import net.aikit.ossmaintainer.cli.CliOptions
import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.github.ForkCiJob
import net.aikit.ossmaintainer.github.ForkPrDetail
import net.aikit.ossmaintainer.github.ForkPrFile
import net.aikit.ossmaintainer.github.GitHubForkPrPort
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.WriteBlocked
import net.aikit.ossmaintainer.guard.WriteGuard
import net.aikit.ossmaintainer.guard.WriteOp
import net.aikit.ossmaintainer.llm.FreeLlmPort
import net.aikit.ossmaintainer.llm.LlmCompletionRequest
import net.aikit.ossmaintainer.llm.LlmCompletionResponse
import net.aikit.ossmaintainer.triage.ForkPrAuditStatus
import net.aikit.ossmaintainer.triage.ForkPrExecutionAction
import net.aikit.ossmaintainer.triage.ForkPrReviewMergeAgent
import net.aikit.ossmaintainer.triage.ForkPrReviewRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class ForkPrReviewMergeAgentTest {

    private val fixedClock = Clock.fixed(Instant.parse("2026-12-08T16:30:00Z"), ZoneOffset.UTC)
    private val killOff = KillSwitch(OssMaintainerSettings(), env = { null }, fileExists = { false })

    private class FakeForkPrPort(
        val prs: MutableList<ForkPrDetail> = mutableListOf(),
        val filesByPr: MutableMap<Int, List<ForkPrFile>> = mutableMapOf(),
        val jobsBySha: MutableMap<String, List<ForkCiJob>> = mutableMapOf(),
        val markersByPr: MutableMap<Int, Set<String>> = mutableMapOf(),
    ) : GitHubForkPrPort {
        val postedReviews = mutableListOf<Triple<Int, Boolean, String>>()
        val markedReadyNodeIds = mutableListOf<String>()
        val mergedPrs = mutableListOf<Pair<Int, String>>()
        val closedPrs = mutableListOf<Pair<Int, String>>()
        val deletedBranches = mutableListOf<String>()

        override fun listOpenPullRequests(repo: RepoRef, limit: Int): List<ForkPrDetail> = prs.take(limit)
        override fun pullRequestDetail(repo: RepoRef, prNumber: Int): ForkPrDetail =
            prs.first { it.number == prNumber }
        override fun pullRequestFiles(repo: RepoRef, prNumber: Int): List<ForkPrFile> =
            filesByPr[prNumber].orEmpty()
        override fun workflowJobsForHeadSha(repo: RepoRef, headSha: String): List<ForkCiJob> =
            jobsBySha[headSha].orEmpty()
        override fun existingAuditCommentMarkers(repo: RepoRef, prNumber: Int): Set<String> =
            markersByPr[prNumber].orEmpty()
        override fun postPrReview(repo: RepoRef, prNumber: Int, headSha: String, body: String, approve: Boolean) {
            postedReviews += Triple(prNumber, approve, body)
        }
        override fun markPrReadyForReview(repo: RepoRef, prNodeId: String) {
            markedReadyNodeIds += prNodeId
        }
        override fun squashMergePr(repo: RepoRef, prNumber: Int, headSha: String, commitTitle: String) {
            mergedPrs += prNumber to headSha
        }
        override fun closePr(repo: RepoRef, prNumber: Int, commentBody: String) {
            closedPrs += prNumber to commentBody
        }
        override fun deleteBranch(repo: RepoRef, branchName: String, allowedPrefix: String) {
            deletedBranches += branchName
        }
    }

    private fun samplePr(
        number: Int = 28,
        draft: Boolean = true,
        headRef: String = "auto/arcade-rollout-code-cycle1-domain-git",
        headSha: String = "e0e8f7ec2abcdef1234567890",
        headRepoFullName: String = RepoRef.FORK.fullName,
        baseRef: String = "main",
        authorLogin: String = "tuannx",
        mergeable: Boolean? = true,
        mergeableState: String? = "clean",
        updatedAt: Instant = Instant.parse("2026-12-08T16:16:00Z"),
    ) = ForkPrDetail(
        number = number,
        nodeId = "PR_kwDO_test_$number",
        title = "refactor(embabel-agent-code): break Level-2 FQN cycle",
        body = "Automated ARCADE refactor",
        draft = draft,
        state = "open",
        headRef = headRef,
        headSha = headSha,
        headRepoFullName = headRepoFullName,
        baseRef = baseRef,
        authorLogin = authorLogin,
        mergeable = mergeable,
        mergeableState = mergeableState,
        url = "https://github.com/AIKitLLC/embabel-agent/pull/$number",
        updatedAt = updatedAt,
    )

    private fun allGreenJobs(): List<ForkCiJob> =
        ForkPrReviewRequest.DEFAULT_REQUIRED_CI_JOBS.map { name ->
            ForkCiJob(name = name, status = "completed", conclusion = "success", workflowName = "CI", htmlUrl = "https://example.test/job")
        }

    private fun cleanKotlinFiles(): List<ForkPrFile> = listOf(
        ForkPrFile(
            filename = "embabel-agent-code/src/main/kotlin/com/embabel/coding/tools/git/SymbolSearch.kt",
            status = "added",
            additions = 46,
            deletions = 0,
            changes = 46,
            patch = "@@ -0,0 +1,4 @@\n+/*\n+ * Licensed under the Apache License, Version 2.0\n+ */\n+package com.embabel.coding.tools.git\n+interface SymbolSearch",
        ),
        ForkPrFile(
            filename = "embabel-agent-code/src/main/kotlin/com/embabel/agent/domain/library/code/SymbolSearch.kt",
            status = "modified",
            additions = 2,
            deletions = 27,
            changes = 29,
            patch = "@@ -1,3 +1,2 @@\n package com.embabel.agent.domain.library.code\n+typealias SymbolSearch = com.embabel.coding.tools.git.SymbolSearch",
        ),
    )

    @Test
    fun `agent is annotated as Embabel Agent`() {
        val ann = ForkPrReviewMergeAgent::class.java.getAnnotation(Agent::class.java)
        assertNotNull(ann)
        assertEquals("OssMaintainerForkPrReviewer", ann.name)
    }

    @Test
    fun `happy path reviews, marks draft ready, squash-merges, and deletes branch`() {
        val pr = samplePr()
        val port = FakeForkPrPort(
            prs = mutableListOf(pr),
            filesByPr = mutableMapOf(pr.number to cleanKotlinFiles()),
            jobsBySha = mutableMapOf(pr.headSha to allGreenJobs()),
        )
        val llm = object : FreeLlmPort {
            override val providerName: String = "gemini"
            override val modelName: String = "gemini-3.5-flash-lite"
            override fun complete(request: LlmCompletionRequest) = LlmCompletionResponse(
                text = """{"approve": true, "risk": "LOW", "summary": "Clean typealias refactor preserving compatibility.", "blockingIssues": []}""",
                provider = "gemini",
                model = "gemini-3.5-flash-lite",
            )
        }
        val agent = ForkPrReviewMergeAgent(port, killOff, freeLlm = llm, clock = fixedClock)
        val report = agent.reviewAll(ForkPrReviewRequest(autoMerge = true))

        assertEquals(1, report.outcomes.size)
        val outcome = report.outcomes.first()
        assertEquals(ForkPrAuditStatus.APPROVED, outcome.auditStatus)
        assertEquals(ForkPrExecutionAction.MERGED, outcome.actionTaken)
        assertTrue(outcome.branchDeleted)
        assertEquals(1, port.postedReviews.size)
        assertTrue(port.postedReviews.first().second) // approve=true
        assertEquals(listOf(pr.nodeId), port.markedReadyNodeIds)
        assertEquals(listOf(pr.number to pr.headSha), port.mergedPrs)
        assertEquals(listOf(pr.headRef), port.deletedBranches)
    }

    @Test
    fun `waits without commenting or merging while any required CI job is in progress`() {
        val pr = samplePr()
        val jobs = allGreenJobs().map {
            if (it.name == "Maven verify (JDK 21)") it.copy(status = "in_progress", conclusion = null) else it
        }
        val port = FakeForkPrPort(
            prs = mutableListOf(pr),
            filesByPr = mutableMapOf(pr.number to cleanKotlinFiles()),
            jobsBySha = mutableMapOf(pr.headSha to jobs),
        )
        val agent = ForkPrReviewMergeAgent(port, killOff, clock = fixedClock)
        val report = agent.reviewAll(ForkPrReviewRequest(autoMerge = true))

        assertEquals(ForkPrAuditStatus.WAITING_FOR_CI, report.outcomes.first().auditStatus)
        assertEquals(ForkPrExecutionAction.WAITING_FOR_CI, report.outcomes.first().actionTaken)
        assertTrue(port.postedReviews.isEmpty())
        assertTrue(port.markedReadyNodeIds.isEmpty())
        assertTrue(port.mergedPrs.isEmpty())
    }

    @Test
    fun `blocks external fork PR and never comments or merges`() {
        val pr = samplePr(headRepoFullName = "attacker/embabel-agent")
        val port = FakeForkPrPort(
            prs = mutableListOf(pr),
            filesByPr = mutableMapOf(pr.number to cleanKotlinFiles()),
            jobsBySha = mutableMapOf(pr.headSha to allGreenJobs()),
        )
        val agent = ForkPrReviewMergeAgent(port, killOff, clock = fixedClock)
        val report = agent.reviewAll(ForkPrReviewRequest(autoMerge = true))

        assertEquals(ForkPrAuditStatus.BLOCKED_SCOPE, report.outcomes.first().auditStatus)
        assertEquals(ForkPrExecutionAction.BLOCKED, report.outcomes.first().actionTaken)
        assertTrue(port.postedReviews.isEmpty())
        assertTrue(port.mergedPrs.isEmpty())
    }

    @Test
    fun `blocks PR modifying disallowed workflow or pom files`() {
        val pr = samplePr()
        val badFiles = cleanKotlinFiles() + ForkPrFile(
            filename = ".github/workflows/ci-full.yml",
            status = "modified",
            additions = 1,
            deletions = 0,
            changes = 1,
            patch = "@@ -1 +1 @@\n+# tweak",
        )
        val port = FakeForkPrPort(
            prs = mutableListOf(pr),
            filesByPr = mutableMapOf(pr.number to badFiles),
            jobsBySha = mutableMapOf(pr.headSha to allGreenJobs()),
        )
        val agent = ForkPrReviewMergeAgent(port, killOff, clock = fixedClock)
        val report = agent.reviewAll(ForkPrReviewRequest(autoMerge = true))

        assertEquals(ForkPrAuditStatus.BLOCKED_DIFF_POLICY, report.outcomes.first().auditStatus)
        assertTrue(port.mergedPrs.isEmpty())
        assertTrue(port.markedReadyNodeIds.isEmpty())
    }

    @Test
    fun `blocks PR when LLM semantic reviewer flags high risk or blocking issue`() {
        val pr = samplePr()
        val port = FakeForkPrPort(
            prs = mutableListOf(pr),
            filesByPr = mutableMapOf(pr.number to cleanKotlinFiles()),
            jobsBySha = mutableMapOf(pr.headSha to allGreenJobs()),
        )
        val rejectingLlm = object : FreeLlmPort {
            override val providerName: String = "gemini"
            override val modelName: String = "gemini-3.5-flash-lite"
            override fun complete(request: LlmCompletionRequest) = LlmCompletionResponse(
                text = """{"approve": false, "risk": "HIGH", "summary": "Binary break on public interface.", "blockingIssues": ["Missing typealias"]}""",
                provider = "gemini",
                model = "gemini-3.5-flash-lite",
            )
        }
        val agent = ForkPrReviewMergeAgent(port, killOff, freeLlm = rejectingLlm, clock = fixedClock)
        val report = agent.reviewAll(ForkPrReviewRequest(autoMerge = true))

        assertEquals(ForkPrAuditStatus.BLOCKED_LLM_REVIEW, report.outcomes.first().auditStatus)
        assertTrue(port.mergedPrs.isEmpty())
        assertTrue(port.markedReadyNodeIds.isEmpty())
        assertEquals(1, port.postedReviews.size)
        assertFalse(port.postedReviews.first().second) // approve=false
    }

    @Test
    fun `skips duplicate review comment if head sha already audited`() {
        val pr = samplePr(draft = false)
        val port = FakeForkPrPort(
            prs = mutableListOf(pr),
            filesByPr = mutableMapOf(pr.number to cleanKotlinFiles()),
            jobsBySha = mutableMapOf(pr.headSha to allGreenJobs()),
            markersByPr = mutableMapOf(pr.number to setOf(ForkPrReviewMergeAgent.auditMarker(pr.headSha))),
        )
        val agent = ForkPrReviewMergeAgent(port, killOff, clock = fixedClock)
        val report = agent.reviewAll(ForkPrReviewRequest(autoMerge = true))

        assertEquals(ForkPrExecutionAction.MERGED, report.outcomes.first().actionTaken)
        assertTrue(port.postedReviews.isEmpty())
        assertTrue(port.markedReadyNodeIds.isEmpty())
        assertEquals(1, port.mergedPrs.size)
    }

    @Test
    fun `WriteGuard strictly locks new PR ops to FORK only`() {
        val dryGuard = WriteGuard(OssMaintainerSettings(dryRun = true), killOff)
        val liveGuard = WriteGuard(OssMaintainerSettings(dryRun = false), killOff)
        for (op in listOf(WriteOp.REVIEW_FORK_PR, WriteOp.MARK_FORK_PR_READY, WriteOp.MERGE_FORK_PR)) {
            assertThrows<WriteBlocked> { dryGuard.authorize(op, RepoRef.FORK) }
            assertThrows<WriteBlocked> { liveGuard.authorize(op, RepoRef.UPSTREAM) }
            assertThrows<WriteBlocked> { liveGuard.authorize(op, RepoRef.AGENT_REPO) }
            assertDoesNotThrow { liveGuard.authorize(op, RepoRef.FORK) }
        }
    }

    @Test
    fun `CLI options resolve auto review and auto merge flags from env and args`() {
        val fromEnv = CliOptions.resolve(
            emptyArray(),
            env = {
                when (it) {
                    "OSM_AUTO_MERGE_FORK_PRS" -> "true"
                    "OSM_AUTO_MERGE_BRANCH_PREFIX" -> "auto/arcade-"
                    else -> null
                }
            },
        )
        assertTrue(fromEnv.autoReviewForkPrs)
        assertTrue(fromEnv.autoMergeForkPrs)
        assertEquals("auto/arcade-", fromEnv.autoMergeBranchPrefix)

        val defaults = CliOptions.parse(emptyArray())
        assertFalse(defaults.autoReviewForkPrs)
        assertFalse(defaults.autoMergeForkPrs)

        val multiRepo = CliOptions.resolve(
            emptyArray(),
            env = {
                when (it) {
                    "OSM_PR_REVIEW_REPOS" -> "AIKitLLC/embabel-agent,AIKitLLC/oss-maintainer-agent"
                    "OSM_AUTO_MERGE_BRANCH_PREFIXES" -> "auto/arcade-,auto/fix-"
                    else -> null
                }
            },
        )
        assertEquals(listOf(RepoRef.FORK, RepoRef.AGENT_REPO), multiRepo.prReviewRepos)
        assertEquals(setOf("auto/arcade-", "auto/fix-"), multiRepo.autoMergeBranchPrefixes)
    }

    @Test
    fun `supports multi-repo generic CI mode and multi-language source files`() {
        val tsRepo = RepoRef("AIKitLLC", "sample-ts-app")
        val pr = samplePr(
            number = 12,
            headRef = "auto/fix-issue-12",
            headRepoFullName = tsRepo.fullName,
        )
        val tsFiles = listOf(
            ForkPrFile(
                filename = "src/service/auth.ts",
                status = "modified",
                additions = 8,
                deletions = 2,
                changes = 10,
                patch = "@@ -1,2 +1,4 @@\n+export function verifyToken() { return true; }",
            ),
        )
        val genericJobs = listOf(
            ForkCiJob(name = "npm test", status = "completed", conclusion = "success", workflowName = "CI", htmlUrl = "https://example.test/1"),
            ForkCiJob(name = "lint", status = "completed", conclusion = "success", workflowName = "CI", htmlUrl = "https://example.test/2"),
        )
        val port = FakeForkPrPort(
            prs = mutableListOf(pr),
            filesByPr = mutableMapOf(pr.number to tsFiles),
            jobsBySha = mutableMapOf(pr.headSha to genericJobs),
        )
        val agent = ForkPrReviewMergeAgent(port, killOff, clock = fixedClock)
        val report = agent.reviewAll(
            ForkPrReviewRequest(
                fork = tsRepo,
                allowedRepos = setOf(tsRepo),
                branchPrefixes = setOf("auto/fix-"),
                requiredCiJobs = emptyList(), // generic ALL_REPORTED_CI_GREEN mode
                autoMerge = true,
            ),
        )
        assertEquals(ForkPrAuditStatus.APPROVED, report.outcomes.first().auditStatus)
        assertEquals(ForkPrExecutionAction.MERGED, report.outcomes.first().actionTaken)
    }

    @Test
    fun `consumes exact head_sha precomputed model review verdict and merges cleanly`() {
        val pr = samplePr(number = 29, headSha = "b7800f4df11b4c0072c63f683d09e9fcbeaa1008")
        val tmp = java.nio.file.Files.createTempFile("verdicts-", ".json")
        try {
            java.nio.file.Files.writeString(
                tmp,
                """
                [
                  {
                    "repo": "AIKitLLC/embabel-agent",
                    "pr_number": 29,
                    "head_sha": "b7800f4df11b4c0072c63f683d09e9fcbeaa1008",
                    "approve": true,
                    "risk": "LOW",
                    "summary": "Cleanly eliminates 3-package cycle with backward-compatible typealiases.",
                    "blockingIssues": [],
                    "provider": "custom-qwen4",
                    "model": "aikit-qwen4-35b-a3b-lora-20261211-2022"
                  }
                ]
                """.trimIndent(),
            )
            val verdicts = ForkPrReviewMergeAgent.loadPrecomputedReviews(tmp)
            assertEquals(1, verdicts.size)
            val port = FakeForkPrPort(
                prs = mutableListOf(pr),
                filesByPr = mutableMapOf(pr.number to cleanKotlinFiles()),
                jobsBySha = mutableMapOf(pr.headSha to allGreenJobs()),
            )
            val agent = ForkPrReviewMergeAgent(port, killOff, clock = fixedClock, precomputedReviews = verdicts)
            val report = agent.reviewAll(ForkPrReviewRequest(autoMerge = true))
            assertEquals(ForkPrExecutionAction.MERGED, report.outcomes.first().actionTaken)
            assertTrue(port.postedReviews.first().third.contains("custom-qwen4/aikit-qwen4-35b-a3b-lora-20261211-2022"))
        } finally {
            java.nio.file.Files.deleteIfExists(tmp)
        }
    }

    @Test
    fun `relocating a pre-existing TODO comment across files is allowed while net-new TODO is blocked`() {
        val pr = samplePr(number = 29, draft = true)
        val relocatedFiles = listOf(
            ForkPrFile(
                filename = "embabel-agent-code/src/main/kotlin/com/embabel/coding/tools/ci/MavenBuildSystemIntegration.kt",
                status = "added",
                additions = 4,
                deletions = 0,
                changes = 4,
                patch = "@@ -0,0 +1,4 @@\n+/* Apache License, Version 2.0 */\n+package com.embabel.coding.tools.ci\n+        // TODO messy test\n+class MavenBuildSystemIntegration",
            ),
            ForkPrFile(
                filename = "embabel-agent-code/src/main/kotlin/com/embabel/coding/tools/jvm/MavenBuildSystemIntegration.kt",
                status = "modified",
                additions = 1,
                deletions = 3,
                changes = 4,
                patch = "@@ -1,3 +1,1 @@\n-        // TODO messy test\n-class MavenBuildSystemIntegration\n+typealias MavenBuildSystemIntegration = com.embabel.coding.tools.ci.MavenBuildSystemIntegration",
            ),
        )
        val port = FakeForkPrPort(
            prs = mutableListOf(pr),
            filesByPr = mutableMapOf(29 to relocatedFiles),
            jobsBySha = mutableMapOf(pr.headSha to allGreenJobs()),
        )
        val agent = ForkPrReviewMergeAgent(port, killOff, clock = fixedClock)
        val report = agent.reviewAll(ForkPrReviewRequest(autoMerge = true))
        assertEquals(ForkPrAuditStatus.APPROVED, report.outcomes.first().auditStatus)
        assertEquals(ForkPrExecutionAction.MERGED, report.outcomes.first().actionTaken)

        val netNewPr = samplePr(number = 30, draft = true)
        val netNewFiles = listOf(
            ForkPrFile(
                filename = "embabel-agent-code/src/main/kotlin/com/embabel/coding/tools/ci/NewFile.kt",
                status = "added",
                additions = 3,
                deletions = 0,
                changes = 3,
                patch = "@@ -0,0 +1,3 @@\n+/* Apache License, Version 2.0 */\n+// TODO newly introduced\n+class NewFile",
            ),
        )
        val port2 = FakeForkPrPort(
            prs = mutableListOf(netNewPr),
            filesByPr = mutableMapOf(30 to netNewFiles),
            jobsBySha = mutableMapOf(netNewPr.headSha to allGreenJobs()),
        )
        val report2 = ForkPrReviewMergeAgent(port2, killOff, clock = fixedClock).reviewAll(ForkPrReviewRequest(autoMerge = true))
        assertEquals(ForkPrAuditStatus.BLOCKED_DIFF_POLICY, report2.outcomes.first().auditStatus)
    }

    @Test
    fun `cycle and smell branches allow 50 files and 2000 lines and block 51 files`() {
        fun kotlinFiles(count: Int, additionsPerFile: Int, deletionsPerFile: Int): List<ForkPrFile> =
            (1..count).map { idx ->
                ForkPrFile(
                    filename = "embabel-agent-common/embabel-agent-ai/src/main/kotlin/com/embabel/common/ai/File$idx.kt",
                    status = "modified",
                    additions = additionsPerFile,
                    deletions = deletionsPerFile,
                    changes = additionsPerFile + deletionsPerFile,
                    patch = "@@ -1 +1 @@\n-val x$idx = 1\n+val x$idx = 2",
                )
            }

        // Cycle PR: 50 files, 1294 lines -> allowed under 50 files / 2000 lines
        val cycleOkPr = samplePr(number = 40, draft = false, headRef = "auto/arcade-cycle-embabel-agent-ai", headSha = "aaaa1111")
        val cycleOkFiles = kotlinFiles(count = 49, additionsPerFile = 16, deletionsPerFile = 10) + listOf(
            ForkPrFile(
                filename = "embabel-agent-common/embabel-agent-ai/src/main/kotlin/com/embabel/common/ai/Extra.kt",
                status = "modified",
                additions = 10,
                deletions = 10,
                changes = 20,
                patch = "@@ -1 +1 @@\n-val ex = 1\n+val ex = 2",
            ),
        )
        val portOk = FakeForkPrPort(
            prs = mutableListOf(cycleOkPr),
            filesByPr = mutableMapOf(40 to cycleOkFiles),
            jobsBySha = mutableMapOf(cycleOkPr.headSha to allGreenJobs()),
        )
        val okReport = ForkPrReviewMergeAgent(portOk, killOff, clock = fixedClock).reviewAll(ForkPrReviewRequest(autoMerge = true))
        assertEquals(ForkPrAuditStatus.APPROVED, okReport.outcomes.first().auditStatus)
        assertEquals(ForkPrExecutionAction.MERGED, okReport.outcomes.first().actionTaken)

        // Cycle PR: 51 files -> blocked under cycleMaxFiles=50
        val cycleTooManyPr = samplePr(number = 41, draft = false, headRef = "auto/arcade-cycle-embabel-agent-ai", headSha = "bbbb2222")
        val portCycleTooMany = FakeForkPrPort(
            prs = mutableListOf(cycleTooManyPr),
            filesByPr = mutableMapOf(41 to kotlinFiles(count = 51, additionsPerFile = 5, deletionsPerFile = 5)),
            jobsBySha = mutableMapOf(cycleTooManyPr.headSha to allGreenJobs()),
        )
        val cycleTooManyReport = ForkPrReviewMergeAgent(portCycleTooMany, killOff, clock = fixedClock).reviewAll(ForkPrReviewRequest(autoMerge = true))
        assertEquals(ForkPrAuditStatus.BLOCKED_DIFF_POLICY, cycleTooManyReport.outcomes.first().auditStatus)

        // Non-cycle smell PR: 50 files -> allowed under maxFiles=50
        val smell50OkPr = samplePr(number = 45, draft = false, headRef = "auto/arcade-med-embabel-agent-skills-support", headSha = "ffff6666")
        val portSmell50Ok = FakeForkPrPort(
            prs = mutableListOf(smell50OkPr),
            filesByPr = mutableMapOf(45 to kotlinFiles(count = 50, additionsPerFile = 5, deletionsPerFile = 5)),
            jobsBySha = mutableMapOf(smell50OkPr.headSha to allGreenJobs()),
        )
        val smell50OkReport = ForkPrReviewMergeAgent(portSmell50Ok, killOff, clock = fixedClock).reviewAll(ForkPrReviewRequest(autoMerge = true))
        assertEquals(ForkPrAuditStatus.APPROVED, smell50OkReport.outcomes.first().auditStatus)
        assertEquals(ForkPrExecutionAction.MERGED, smell50OkReport.outcomes.first().actionTaken)

        // Non-cycle smell PR: 51 files -> blocked under maxFiles=50
        val smellTooManyPr = samplePr(number = 42, draft = false, headRef = "auto/arcade-smell-embabel-agent-rag-core", headSha = "cccc3333")
        val portSmellTooMany = FakeForkPrPort(
            prs = mutableListOf(smellTooManyPr),
            filesByPr = mutableMapOf(42 to kotlinFiles(count = 51, additionsPerFile = 5, deletionsPerFile = 5)),
            jobsBySha = mutableMapOf(smellTooManyPr.headSha to allGreenJobs()),
        )
        val smellTooManyReport = ForkPrReviewMergeAgent(portSmellTooMany, killOff, clock = fixedClock).reviewAll(ForkPrReviewRequest(autoMerge = true))
        assertEquals(ForkPrAuditStatus.BLOCKED_DIFF_POLICY, smellTooManyReport.outcomes.first().auditStatus)

        // Non-cycle smell PR: 12 files, 1200 lines -> allowed under 50 files / 2000 lines
        val smellLargeOkPr = samplePr(number = 43, draft = false, headRef = "auto/arcade-med-embabel-agent-ollama-autoconfigure-ollama", headSha = "dddd4444")
        val portSmellLargeOk = FakeForkPrPort(
            prs = mutableListOf(smellLargeOkPr),
            filesByPr = mutableMapOf(43 to kotlinFiles(count = 12, additionsPerFile = 50, deletionsPerFile = 50)),
            jobsBySha = mutableMapOf(smellLargeOkPr.headSha to allGreenJobs()),
        )
        val smellLargeOkReport = ForkPrReviewMergeAgent(portSmellLargeOk, killOff, clock = fixedClock).reviewAll(ForkPrReviewRequest(autoMerge = true))
        assertEquals(ForkPrAuditStatus.APPROVED, smellLargeOkReport.outcomes.first().auditStatus)
        assertEquals(ForkPrExecutionAction.MERGED, smellLargeOkReport.outcomes.first().actionTaken)

        // PR with 2001 changed lines -> blocked under maxChangedLines=2000
        val smellOverMaxPr = samplePr(number = 44, draft = false, headRef = "auto/arcade-med-embabel-agent-ollama-autoconfigure-ollama", headSha = "eeee5555")
        val overMaxFiles = kotlinFiles(count = 20, additionsPerFile = 50, deletionsPerFile = 50) + listOf(
            ForkPrFile(
                filename = "embabel-agent-common/embabel-agent-ai/src/main/kotlin/com/embabel/common/ai/OneMore.kt",
                status = "modified",
                additions = 1,
                deletions = 0,
                changes = 1,
                patch = "@@ -1 +1 @@\n+val extra = 1",
            ),
        )
        val portSmellOverMax = FakeForkPrPort(
            prs = mutableListOf(smellOverMaxPr),
            filesByPr = mutableMapOf(44 to overMaxFiles),
            jobsBySha = mutableMapOf(smellOverMaxPr.headSha to allGreenJobs()),
        )
        val smellOverMaxReport = ForkPrReviewMergeAgent(portSmellOverMax, killOff, clock = fixedClock).reviewAll(ForkPrReviewRequest(autoMerge = true))
        assertEquals(ForkPrAuditStatus.BLOCKED_DIFF_POLICY, smellOverMaxReport.outcomes.first().auditStatus)
    }

    @Test
    fun `re-evaluates BLOCKED_CI_FAILED head after flaky CI re-run turns green without spinning on permanent blocks`() {
        val pr = samplePr(number = 76, draft = false, headSha = "3a8ff2a50683e3feffc9f5d84c72376fee40e513")
        // 1. After a prior BLOCKED_CI_FAILED (or legacy :BLOCKED) review, once 4/4 CI re-run passes, PR approves & merges
        val portRecovered = FakeForkPrPort(
            prs = mutableListOf(pr),
            filesByPr = mutableMapOf(76 to cleanKotlinFiles()),
            jobsBySha = mutableMapOf(pr.headSha to allGreenJobs()),
            markersByPr = mutableMapOf(76 to setOf(ForkPrReviewMergeAgent.auditMarker(pr.headSha, "BLOCKED"))),
        )
        val recoveredReport = ForkPrReviewMergeAgent(portRecovered, killOff, clock = fixedClock)
            .reviewAll(ForkPrReviewRequest(autoMerge = true))
        assertEquals(ForkPrAuditStatus.APPROVED, recoveredReport.outcomes.first().auditStatus)
        assertEquals(ForkPrExecutionAction.MERGED, recoveredReport.outcomes.first().actionTaken)
        assertEquals(1, portRecovered.postedReviews.size)
        assertTrue(portRecovered.postedReviews.single().third.contains("<!-- osm-pr-audit:3a8ff2a50683:APPROVED -->"))

        // 2. If after CI recovery a non-CI gate (e.g. diff policy) blocks, it posts :BLOCKED_DIFF_POLICY once and skips duplicates
        val tooManyFiles = (1..51).map { idx ->
            ForkPrFile(
                filename = "embabel-agent-common/embabel-agent-ai/src/main/kotlin/com/embabel/common/ai/File$idx.kt",
                status = "modified",
                additions = 5,
                deletions = 5,
                changes = 10,
                patch = "@@ -1 +1 @@\n-val x$idx = 1\n+val x$idx = 2",
            )
        }
        val portDiffBlocked = FakeForkPrPort(
            prs = mutableListOf(pr),
            filesByPr = mutableMapOf(76 to tooManyFiles),
            jobsBySha = mutableMapOf(pr.headSha to allGreenJobs()),
            markersByPr = mutableMapOf(76 to setOf(ForkPrReviewMergeAgent.auditMarker(pr.headSha, "BLOCKED"))),
        )
        val agent = ForkPrReviewMergeAgent(portDiffBlocked, killOff, clock = fixedClock)
        val firstBlock = agent.reviewAll(ForkPrReviewRequest(autoMerge = true))
        assertEquals(ForkPrAuditStatus.BLOCKED_DIFF_POLICY, firstBlock.outcomes.first().auditStatus)
        assertEquals(1, portDiffBlocked.postedReviews.size)
        val newMarker = ForkPrReviewMergeAgent.auditMarker(pr.headSha, ForkPrAuditStatus.BLOCKED_DIFF_POLICY.name)
        assertTrue(portDiffBlocked.postedReviews.single().third.contains(newMarker))

        portDiffBlocked.markersByPr[76] = setOf(ForkPrReviewMergeAgent.auditMarker(pr.headSha, "BLOCKED"), newMarker)
        agent.reviewAll(ForkPrReviewRequest(autoMerge = true))
        assertEquals(1, portDiffBlocked.postedReviews.size)
    }

    @Test
    fun `buildCodegraphBlastQuery skips tests and speed-loop workflow wires rulite-mcp without lane dispatch collision`() {
        val files = listOf(
            ForkPrFile("mod/src/main/kotlin/a/FilterService.kt", "modified", 4, 2, 6, null),
            ForkPrFile("mod/src/test/kotlin/a/FilterServiceTest.kt", "modified", 10, 0, 10, null),
            ForkPrFile("mod/src/main/java/a/CodecHelper.java", "modified", 2, 1, 3, null),
            ForkPrFile("mod/src/main/kotlin/a/FilterService.kt", "modified", 1, 1, 2, null),
            ForkPrFile("docs/README.md", "modified", 1, 0, 1, null),
        )
        assertEquals("FilterService CodecHelper", ForkPrReviewMergeAgent.buildCodegraphBlastQuery(files))
        val formatted = ForkPrReviewMergeAgent.formatTopBlastNodes(
            listOf(
                net.aikit.ossmaintainer.domain.RuliteCodeHint("Order", "class", "a/b/Order.kt"),
                net.aikit.ossmaintainer.domain.RuliteCodeHint("Order", "constructor", "a/b/Order.kt"),
                net.aikit.ossmaintainer.domain.RuliteCodeHint("provider", "val", "a/b/Client.kt"),
                net.aikit.ossmaintainer.domain.RuliteCodeHint("provider", "val", "a/b/Config.kt"),
                net.aikit.ossmaintainer.domain.RuliteCodeHint("options", "val", ""),
            ),
        )
        assertEquals(
            "`Order` (`Order.kt`), `provider` (`Client.kt`), `provider` (`Config.kt`), `options`",
            formatted,
        )

        val speedLoop = java.nio.file.Files.readString(java.nio.file.Path.of(".github/workflows/arcade-speed-loop.yml"))
        assertTrue(speedLoop.contains("hashFiles('scripts/rulite-mcp.ref')"))
        assertTrue(speedLoop.contains("scripts/build-rulite-mcp.sh"))
        assertTrue(speedLoop.contains("OSM_TARGET_REPO_DIR: target-repo"))

        val perfWf = java.nio.file.Files.readString(java.nio.file.Path.of(".github/workflows/performance-optimizer.yml"))
        assertTrue(perfWf.contains("types: [performance-optimize]"))
        assertFalse(perfWf.contains("types: [performance-optimize, arcade-optimize]"))

        val javaWf = java.nio.file.Files.readString(java.nio.file.Path.of(".github/workflows/java-modernizer.yml"))
        assertTrue(javaWf.contains("types: [java-modern-optimize]"))
        assertFalse(javaWf.contains("types: [java-modern-optimize, arcade-optimize]"))
    }

    @Test
    fun `auto-closes stale already-audited BLOCKED PRs after TTL and respects safety guards`() {
        val failingJobs = ForkPrReviewRequest.DEFAULT_REQUIRED_CI_JOBS.map { name ->
            ForkCiJob(
                name = name,
                status = "completed",
                conclusion = if (name == "Maven verify (JDK 21)") "failure" else "success",
                workflowName = "CI",
                htmlUrl = "https://example.test/job",
            )
        }
        val markerFor = { sha: String -> setOf(ForkPrReviewMergeAgent.auditMarker(sha, ForkPrAuditStatus.BLOCKED_CI_FAILED.name)) }

        // 1. Fresh (< 4h) already-audited BLOCKED_CI_FAILED PR stays open
        val freshPr = samplePr(number = 191, draft = false, updatedAt = fixedClock.instant().minusSeconds(2 * 3600))
        val freshPort = FakeForkPrPort(
            prs = mutableListOf(freshPr),
            filesByPr = mutableMapOf(191 to cleanKotlinFiles()),
            jobsBySha = mutableMapOf(freshPr.headSha to failingJobs),
            markersByPr = mutableMapOf(191 to markerFor(freshPr.headSha)),
        )
        val freshOutcome = ForkPrReviewMergeAgent(freshPort, killOff, clock = fixedClock)
            .reviewAll(ForkPrReviewRequest(autoMerge = true)).outcomes.single()
        assertEquals(ForkPrExecutionAction.BLOCKED, freshOutcome.actionTaken)
        assertTrue(freshPort.closedPrs.isEmpty())
        assertTrue(freshPort.deletedBranches.isEmpty())

        // 2. Stale (>= 4h) already-audited BLOCKED_CI_FAILED PR with autoMerge=true is closed and branch deleted
        val stalePr = samplePr(number = 190, draft = false, updatedAt = fixedClock.instant().minusSeconds(5 * 3600))
        val stalePort = FakeForkPrPort(
            prs = mutableListOf(stalePr),
            filesByPr = mutableMapOf(190 to cleanKotlinFiles()),
            jobsBySha = mutableMapOf(stalePr.headSha to failingJobs),
            markersByPr = mutableMapOf(190 to markerFor(stalePr.headSha)),
        )
        val staleOutcome = ForkPrReviewMergeAgent(stalePort, killOff, clock = fixedClock)
            .reviewAll(ForkPrReviewRequest(autoMerge = true)).outcomes.single()
        assertEquals(ForkPrExecutionAction.CLOSED_STALE, staleOutcome.actionTaken)
        assertTrue(staleOutcome.branchDeleted)
        assertEquals(1, stalePort.closedPrs.size)
        assertTrue(stalePort.closedPrs.single().second.contains("osm-pr-stale-close:"))
        assertEquals(listOf(stalePr.headRef), stalePort.deletedBranches)

        // 3. BLOCKED_SCOPE PR older than 24h is NEVER auto-closed
        val scopePr = samplePr(
            number = 192,
            draft = false,
            authorLogin = "external-user",
            updatedAt = fixedClock.instant().minusSeconds(24 * 3600),
        )
        val scopePort = FakeForkPrPort(
            prs = mutableListOf(scopePr),
            filesByPr = mutableMapOf(192 to cleanKotlinFiles()),
            jobsBySha = mutableMapOf(scopePr.headSha to failingJobs),
            markersByPr = mutableMapOf(192 to setOf(ForkPrReviewMergeAgent.auditMarker(scopePr.headSha, ForkPrAuditStatus.BLOCKED_SCOPE.name))),
        )
        val scopeOutcome = ForkPrReviewMergeAgent(scopePort, killOff, clock = fixedClock)
            .reviewAll(ForkPrReviewRequest(autoMerge = true)).outcomes.single()
        assertEquals(ForkPrAuditStatus.BLOCKED_SCOPE, scopeOutcome.auditStatus)
        assertEquals(ForkPrExecutionAction.BLOCKED, scopeOutcome.actionTaken)
        assertTrue(scopePort.closedPrs.isEmpty())

        // 4. Stale PR is NOT closed when autoMerge=false or staleBlockedTtlHours=0
        val noAutoOutcome = ForkPrReviewMergeAgent(stalePort.copyForReuse(stalePr, failingJobs, markerFor(stalePr.headSha)), killOff, clock = fixedClock)
            .reviewAll(ForkPrReviewRequest(autoMerge = false)).outcomes.single()
        assertEquals(ForkPrExecutionAction.BLOCKED, noAutoOutcome.actionTaken)
        val disabledPort = FakeForkPrPort(
            prs = mutableListOf(stalePr),
            filesByPr = mutableMapOf(190 to cleanKotlinFiles()),
            jobsBySha = mutableMapOf(stalePr.headSha to failingJobs),
            markersByPr = mutableMapOf(190 to markerFor(stalePr.headSha)),
        )
        val disabledOutcome = ForkPrReviewMergeAgent(disabledPort, killOff, clock = fixedClock)
            .reviewAll(ForkPrReviewRequest(autoMerge = true, staleBlockedTtlHours = 0L)).outcomes.single()
        assertEquals(ForkPrExecutionAction.BLOCKED, disabledOutcome.actionTaken)
        assertTrue(disabledPort.closedPrs.isEmpty())

        // 5. WriteGuard locks CLOSE_STALE_FORK_PR to allowedPrRepos and rejects dryRun & UPSTREAM
        val dryGuard = WriteGuard(OssMaintainerSettings(dryRun = true), killOff)
        assertThrows<WriteBlocked> { dryGuard.authorize(WriteOp.CLOSE_STALE_FORK_PR, RepoRef.FORK) }
        val liveGuard = WriteGuard(OssMaintainerSettings(dryRun = false), killOff)
        assertThrows<WriteBlocked> { liveGuard.authorize(WriteOp.CLOSE_STALE_FORK_PR, RepoRef.UPSTREAM) }
        assertDoesNotThrow { liveGuard.authorize(WriteOp.CLOSE_STALE_FORK_PR, RepoRef.FORK) }
    }

    private fun FakeForkPrPort.copyForReuse(
        pr: ForkPrDetail,
        jobs: List<ForkCiJob>,
        markers: Set<String>,
    ) = FakeForkPrPort(
        prs = mutableListOf(pr),
        filesByPr = mutableMapOf(pr.number to cleanKotlinFiles()),
        jobsBySha = mutableMapOf(pr.headSha to jobs),
        markersByPr = mutableMapOf(pr.number to markers),
    )
}
