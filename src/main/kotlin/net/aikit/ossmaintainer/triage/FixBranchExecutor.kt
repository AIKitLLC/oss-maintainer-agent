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
package net.aikit.ossmaintainer.triage

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.domain.FixPlan
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.github.ForkFileChange
import net.aikit.ossmaintainer.github.GitHubForkBranchPrPort
import net.aikit.ossmaintainer.github.GitHubForkPrException
import net.aikit.ossmaintainer.github.GitHubStateBranchStore
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.Redactor
import net.aikit.ossmaintainer.guard.WriteBlocked
import net.aikit.ossmaintainer.guard.WriteGuard
import net.aikit.ossmaintainer.guard.WriteOp
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.Instant

enum class FixAttemptStatus {
    DRY_RUN,

    /** Recorded before the first GitHub write. Not blocking, so an interrupted attempt can resume. */
    STARTED,

    /** The fix branch already exists with other content; a human has to decide. Not blocking. */
    BRANCH_CONFLICT,
    PR_OPENED,
    VERIFICATION_FAILED,
    SKIPPED_DUPLICATE,
}

/**
 * Immutable ledger entry persisted to `triage-state/history/fix-attempts.jsonl` keyed by
 * `upstream#number@updatedAt` so the agent never opens duplicate PRs or loops on failed verification.
 */
data class FixAttemptRecord(
    val attemptKey: String,
    val upstreamRepo: RepoRef,
    val issueNumber: Int,
    val issueUpdatedAt: Instant,
    val targetFork: RepoRef,
    val proposedBranch: String,
    val status: FixAttemptStatus,
    val prNumber: Int? = null,
    val prUrl: String? = null,
    val summary: String,
    val recordedAt: Instant,
) {
    companion object {
        fun keyFor(upstreamRepo: RepoRef, issueNumber: Int, issueUpdatedAt: Instant): String =
            "${upstreamRepo.fullName}#$issueNumber@$issueUpdatedAt"
    }
}

/**
 * Append-only attempt ledger backed by `triage-state/history/fix-attempts.jsonl`.
 * Blocks duplicate fork branches/PRs and retry loops for the exact same upstream issue revision.
 */
class FixAttemptLedger {
    private val mapper: JsonMapper = JsonMapper.builder().build()
    private val records = mutableListOf<FixAttemptRecord>()
    private val terminalKeys = mutableSetOf<String>()

    @Synchronized
    fun loadFromJsonl(rawJsonl: String?): Int {
        if (rawJsonl.isNullOrBlank()) return 0
        var loaded = 0
        for (line in rawJsonl.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val parsed = parseLine(trimmed) ?: continue
            records += parsed
            if (isBlockingStatus(parsed.status)) {
                terminalKeys += parsed.attemptKey
            }
            loaded++
        }
        return loaded
    }

    @Synchronized
    fun hasPriorAttempt(attemptKey: String): Boolean = attemptKey in terminalKeys

    @Synchronized
    fun record(entry: FixAttemptRecord): String {
        records += entry
        if (isBlockingStatus(entry.status)) {
            terminalKeys += entry.attemptKey
        }
        return serializeLine(entry)
    }

    @Synchronized
    fun allRecords(): List<FixAttemptRecord> = records.toList()

    fun serializeLine(entry: FixAttemptRecord): String {
        val payload = linkedMapOf<String, Any?>(
            "attemptKey" to Redactor.excerpt(entry.attemptKey, 160),
            "upstreamRepo" to entry.upstreamRepo.fullName,
            "issueNumber" to entry.issueNumber,
            "issueUpdatedAt" to entry.issueUpdatedAt.toString(),
            "targetFork" to entry.targetFork.fullName,
            "proposedBranch" to Redactor.excerpt(entry.proposedBranch, 100),
            "status" to entry.status.name,
            "prNumber" to entry.prNumber,
            "prUrl" to entry.prUrl?.let { Redactor.excerpt(it, 200) },
            "summary" to Redactor.excerpt(entry.summary, 200),
            "recordedAt" to entry.recordedAt.toString(),
        )
        return Redactor.redact(mapper.writeValueAsString(payload))
    }

    private fun parseLine(line: String): FixAttemptRecord? = try {
        val node = mapper.readTree(line)
        val key = node.path("attemptKey").asString("").trim()
        val upstream = RepoRef.parse(node.path("upstreamRepo").asString(""))
        val fork = RepoRef.parse(node.path("targetFork").asString(""))
        val issueNumber = node.path("issueNumber").asInt(0)
        val updatedAt = Instant.parse(node.path("issueUpdatedAt").asString(""))
        val recordedAt = Instant.parse(node.path("recordedAt").asString(""))
        val status = FixAttemptStatus.valueOf(node.path("status").asString(""))
        if (key.isBlank() || issueNumber <= 0) null else FixAttemptRecord(
            attemptKey = key,
            upstreamRepo = upstream,
            issueNumber = issueNumber,
            issueUpdatedAt = updatedAt,
            targetFork = fork,
            proposedBranch = node.path("proposedBranch").asString(""),
            status = status,
            prNumber = node.path("prNumber").takeIf { !it.isMissingNode && !it.isNull }?.asInt(),
            prUrl = node.path("prUrl").takeIf { !it.isMissingNode && !it.isNull }?.asString(""),
            summary = node.path("summary").asString(""),
            recordedAt = recordedAt,
        )
    } catch (_: Exception) {
        null
    }

    private fun isBlockingStatus(status: FixAttemptStatus): Boolean =
        status == FixAttemptStatus.PR_OPENED || status == FixAttemptStatus.VERIFICATION_FAILED
}

/**
 * Deterministic test-first verification evidence required before [FixBranchExecutor] may open
 * a fork PR (`docs/DESIGN.md §2-§4`, Issue #33).
 */
data class FixVerificationEvidence(
    val reproFailingTestVerified: Boolean,
    val reproTestCommand: String,
    val reproTestOutput: String,
    val postFixTestsPassed: Boolean,
    val postFixTestCommand: String,
    val postFixTestOutput: String,
    val arcadeNewSmells: Int,
    val arcadeNewCycles: Int,
    val arcadeDeltaSummary: String,
    val redteamDoctrineVerdict: String,
) {
    fun failureReasons(): List<String> = buildList {
        if (!reproFailingTestVerified) add("failing reproduction unit test not verified before fix")
        if (reproTestCommand.isBlank() || reproTestOutput.isBlank()) add("missing before-fix reproduction test evidence")
        if (!postFixTestsPassed) add("post-fix targeted test verification did not pass")
        if (postFixTestCommand.isBlank() || postFixTestOutput.isBlank()) add("missing post-fix test evidence")
        if (arcadeNewSmells > 0) add("ARCADE gate reported $arcadeNewSmells new smell(s); 0 required")
        if (arcadeNewCycles > 0) add("ARCADE gate reported $arcadeNewCycles new cycle(s); 0 required")
        if (!redteamDoctrineVerdict.equals("pass", ignoreCase = true)) {
            add("Redteam Doctrine verdict is '${Redactor.excerpt(redteamDoctrineVerdict, 24)}'; 'pass' required")
        }
    }

    fun allPassed(): Boolean = failureReasons().isEmpty()
}

data class FixBranchExecutionRequest(
    val upstreamRepo: RepoRef = RepoRef.UPSTREAM,
    val issueUpdatedAt: Instant,
    val plan: FixPlan,
    val verification: FixVerificationEvidence,
    /** The verified patch: full new content of every changed file. */
    val changes: List<ForkFileChange>,
    val baseBranch: String = "main",
    val enableForkPr: Boolean = false,
) {
    init {
        require(changes.isNotEmpty()) { "A fix request must contain at least one changed file" }
    }
}

data class FixBranchExecutionResult(
    val attemptKey: String,
    val targetRepo: RepoRef,
    val branchName: String,
    val status: FixAttemptStatus,
    val dryRun: Boolean,
    val prNumber: Int? = null,
    val prUrl: String? = null,
    val renderedPrBody: String,
    val summary: String,
)

/**
 * CP3 autonomous `FixBranchProposed` executor targeting [RepoRef.FORK] only (Issue #33).
 *
 * Security & safety invariants:
 * - Dry-run by default (`OSM_ENABLE_FORK_PR=false` or `settings.dryRun=true`).
 * - Strictly locked to [RepoRef.FORK]; upstream (`embabel/embabel-agent`) is unreachable for any write.
 * - Checks [KillSwitch] before every step.
 * - Enforces [WriteGuard] (`CREATE_FORK_BRANCH` + `OPEN_FORK_PR`) and downscoped `tokenForForkPr`.
 * - Loads `triage-state/history/fix-attempts.jsonl` before deciding and appends every outcome, so the same
 *   `upstream#number@updatedAt` revision is never duplicated or retried after failed verification, also
 *   across processes. An unreadable ledger stops the run (fail-closed).
 * - Commits the patch first and only then creates the branch, so a fix branch never exists without its patch.
 *   An interrupted attempt resumes from the existing branch or open PR.
 * - Requires passing test-first verification + 0 new ARCADE smells/cycles + Redteam Doctrine `pass`.
 * - Redacts PR body via [Redactor] and always includes `AI-assisted draft` disclosure and
 *   explicit "human merge required" footer.
 */
@Agent(
    name = "OssMaintainerFixBranchExecutor",
    description = "Execute verified FixPlan drafts inside AIKitLLC/embabel-agent via downscoped tokenForForkPr with attempt ledger",
)
class FixBranchExecutor(
    private val settings: OssMaintainerSettings,
    private val killSwitch: KillSwitch,
    private val writeGuard: WriteGuard,
    private val forkPort: GitHubForkBranchPrPort,
    private val ledger: FixAttemptLedger = FixAttemptLedger(),
    private val stateStore: GitHubStateBranchStore? = null,
    private val clock: Clock = Clock.systemUTC(),
) {
    private var ledgerLoaded = false

    /** Throws when the ledger cannot be read: without it a duplicate PR could be opened. */
    private fun loadLedgerOnce() {
        if (ledgerLoaded || stateStore == null) return
        ledger.loadFromJsonl(
            stateStore.readFile(RepoRef.AGENT_REPO, GitHubStateBranchStore.FIX_ATTEMPTS_HISTORY_PATH)?.content,
        )
        ledgerLoaded = true
    }

    @AchievesGoal(description = "FixBranchProposed: a verified fork fix branch and PR draft exist in AIKitLLC/embabel-agent")
    @Action(description = "Execute a verified FixPlan inside the fork (opt-in; dry-run by default)")
    fun execute(request: FixBranchExecutionRequest): FixBranchExecutionResult {
        killSwitch.check()

        val targetRepo = request.plan.targetRepo
        if (targetRepo == RepoRef.UPSTREAM || targetRepo != RepoRef.FORK) {
            throw WriteBlocked("CP3 FixBranchExecutor is strictly locked to ${RepoRef.FORK}, refusing $targetRepo")
        }

        val attemptKey = FixAttemptRecord.keyFor(
            upstreamRepo = request.upstreamRepo,
            issueNumber = request.plan.issueNumber,
            issueUpdatedAt = request.issueUpdatedAt,
        )
        val renderedBody = renderForkPrBody(request.plan, request.verification, request.upstreamRepo)

        loadLedgerOnce()
        if (ledger.hasPriorAttempt(attemptKey)) {
            return FixBranchExecutionResult(
                attemptKey = attemptKey,
                targetRepo = targetRepo,
                branchName = request.plan.proposedBranch,
                status = FixAttemptStatus.SKIPPED_DUPLICATE,
                dryRun = settings.dryRun || !request.enableForkPr,
                renderedPrBody = renderedBody,
                summary = "Skipped duplicate/prior attempt for $attemptKey (already present in fix-attempts.jsonl)",
            )
        }

        val failures = request.verification.failureReasons()
        if (failures.isNotEmpty()) {
            val summary = "Verification gate failed: ${failures.joinToString("; ")}"
            val failedRecord = FixAttemptRecord(
                attemptKey = attemptKey,
                upstreamRepo = request.upstreamRepo,
                issueNumber = request.plan.issueNumber,
                issueUpdatedAt = request.issueUpdatedAt,
                targetFork = targetRepo,
                proposedBranch = request.plan.proposedBranch,
                status = FixAttemptStatus.VERIFICATION_FAILED,
                summary = summary,
                recordedAt = clock.instant(),
            )
            persistLedgerRecord(failedRecord)
            return FixBranchExecutionResult(
                attemptKey = attemptKey,
                targetRepo = targetRepo,
                branchName = request.plan.proposedBranch,
                status = FixAttemptStatus.VERIFICATION_FAILED,
                dryRun = settings.dryRun || !request.enableForkPr,
                renderedPrBody = renderedBody,
                summary = summary,
            )
        }

        val effectiveDryRun = settings.dryRun || !request.enableForkPr
        if (effectiveDryRun) {
            return FixBranchExecutionResult(
                attemptKey = attemptKey,
                targetRepo = targetRepo,
                branchName = request.plan.proposedBranch,
                status = FixAttemptStatus.DRY_RUN,
                dryRun = true,
                renderedPrBody = renderedBody,
                summary = "Dry-run: verified plan for $attemptKey is ready for fork PR (set $ENABLE_FORK_PR_ENV=true to execute)",
            )
        }

        // Live execution: KillSwitch + WriteGuard are re-checked before every mutating call.
        fun record(status: FixAttemptStatus, summary: String, prNumber: Int? = null, prUrl: String? = null) =
            FixAttemptRecord(
                attemptKey = attemptKey,
                upstreamRepo = request.upstreamRepo,
                issueNumber = request.plan.issueNumber,
                issueUpdatedAt = request.issueUpdatedAt,
                targetFork = targetRepo,
                proposedBranch = request.plan.proposedBranch,
                status = status,
                prNumber = prNumber,
                prUrl = prUrl,
                summary = summary,
                recordedAt = clock.instant(),
            ).also { persistLedgerRecord(it) }

        val branch = request.plan.proposedBranch
        killSwitch.check()
        writeGuard.authorize(WriteOp.CREATE_FORK_BRANCH, targetRepo)
        val base = forkPort.branchHead(targetRepo, request.baseBranch)
            ?: throw GitHubForkPrException("Base branch '${request.baseBranch}' not found in ${targetRepo.fullName}")
        val existingBranch = forkPort.branchHead(targetRepo, branch)
        val existingPr = existingBranch?.let { forkPort.findOpenPullRequest(targetRepo, branch) }
        val title = Redactor.excerpt("fix(#${request.plan.issueNumber}): ${request.plan.issueTitleExcerpt}", 120)

        val pr = existingPr ?: run {
            record(FixAttemptStatus.STARTED, "Creating fix commit and branch $branch on ${targetRepo.fullName}")
            killSwitch.check()
            val commit = forkPort.commitFiles(targetRepo, base, title, request.changes)
            if (existingBranch == null) {
                killSwitch.check()
                forkPort.createBranch(targetRepo, branch, commit.sha)
            } else if (existingBranch.treeSha != commit.treeSha) {
                val conflict = record(
                    FixAttemptStatus.BRANCH_CONFLICT,
                    "Branch $branch already exists on ${targetRepo.fullName} with different content; human review required",
                )
                return FixBranchExecutionResult(
                    attemptKey = attemptKey,
                    targetRepo = targetRepo,
                    branchName = branch,
                    status = FixAttemptStatus.BRANCH_CONFLICT,
                    dryRun = false,
                    renderedPrBody = renderedBody,
                    summary = conflict.summary,
                )
            }
            killSwitch.check()
            writeGuard.authorize(WriteOp.OPEN_FORK_PR, targetRepo)
            forkPort.openPullRequest(
                repo = targetRepo,
                title = title,
                headBranch = branch,
                baseBranch = request.baseBranch,
                body = renderedBody,
                draft = false,
            )
        }
        val opened = record(
            status = FixAttemptStatus.PR_OPENED,
            summary = "${if (existingPr == null) "Opened" else "Found existing"} fork PR #${pr.number} on ${targetRepo.fullName}",
            prNumber = pr.number,
            prUrl = pr.url,
        )
        return FixBranchExecutionResult(
            attemptKey = attemptKey,
            targetRepo = targetRepo,
            branchName = branch,
            status = FixAttemptStatus.PR_OPENED,
            dryRun = false,
            prNumber = pr.number,
            prUrl = pr.url,
            renderedPrBody = renderedBody,
            summary = opened.summary,
        )
    }

    private fun persistLedgerRecord(record: FixAttemptRecord) {
        val jsonLine = ledger.record(record)
        if (stateStore != null && !settings.dryRun) {
            killSwitch.check()
            stateStore.appendJsonLine(
                target = RepoRef.AGENT_REPO,
                path = GitHubStateBranchStore.FIX_ATTEMPTS_HISTORY_PATH,
                jsonLine = jsonLine,
                commitMessage = "chore(state): record fix attempt ${record.attemptKey} (${record.status})",
            )
        }
    }

    companion object {
        const val ENABLE_FORK_PR_ENV = "OSM_ENABLE_FORK_PR"

        fun renderForkPrBody(
            plan: FixPlan,
            verification: FixVerificationEvidence,
            upstreamRepo: RepoRef = RepoRef.UPSTREAM,
        ): String = Redactor.redact(
            buildString {
                appendLine("> **AI-assisted draft** generated by `oss-maintainer-agent` (`FixBranchExecutor`, CP3). All untrusted text is redacted.")
                appendLine()
                appendLine("## Summary")
                appendLine("- **Upstream reference (read-only / HOLD):** `${upstreamRepo.fullName}#${plan.issueNumber}` (${plan.issueUrl})")
                appendLine("- **Target fork:** `${plan.targetRepo.fullName}` (branch `${plan.proposedBranch}`)")
                appendLine("- **Strategy:** ${Redactor.excerpt(plan.summary, 240)}")
                appendLine("- **Scope:** ${Redactor.excerpt(plan.suspectedScope, 180)}")
                appendLine()
                appendLine("## Test-First Verification Evidence (Before -> After)")
                appendLine()
                appendLine("### Before Fix (Failing Reproduction Test)")
                appendLine("- **Verified failing first:** `${verification.reproFailingTestVerified}`")
                appendLine("- **Command:** `${Redactor.excerpt(verification.reproTestCommand, 160)}`")
                appendLine("```text")
                appendLine(Redactor.redact(verification.reproTestOutput).take(1_200))
                appendLine("```")
                appendLine()
                appendLine("### After Fix (Minimal Patch + Targeted Tests)")
                appendLine("- **Post-fix tests passed:** `${verification.postFixTestsPassed}`")
                appendLine("- **Command:** `${Redactor.excerpt(verification.postFixTestCommand, 160)}`")
                appendLine("```text")
                appendLine(Redactor.redact(verification.postFixTestOutput).take(1_200))
                appendLine("```")
                appendLine()
                appendLine("## ARCADE 2-Level FQN & Redteam Doctrine Gates")
                appendLine("| Gate | Result | Evidence |")
                appendLine("|---|---|---|")
                appendLine("| ARCADE 2-Level FQN (new smells / new cycles) | `${verification.arcadeNewSmells}` / `${verification.arcadeNewCycles}` | ${Redactor.excerpt(verification.arcadeDeltaSummary, 160)} |")
                appendLine("| Redteam Doctrine Verdict | `${Redactor.excerpt(verification.redteamDoctrineVerdict, 24)}` | deterministic gate (no LLM judge) |")
                if (plan.riskNotes.isNotEmpty()) {
                    appendLine()
                    appendLine("## Risk Notes")
                    plan.riskNotes.forEach { note ->
                        appendLine("- ${Redactor.excerpt(note, 180)}")
                    }
                }
                appendLine()
                appendLine("---")
                appendLine("**Human merge required:** Automated agents never merge `fix/issue-*` PRs or push upstream (`${upstreamRepo.fullName}` remains `HOLD` until explicit owner approval).")
            },
        )
    }
}
