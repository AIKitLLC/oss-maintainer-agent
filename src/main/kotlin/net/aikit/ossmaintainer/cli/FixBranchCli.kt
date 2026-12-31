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
package net.aikit.ossmaintainer.cli

import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.domain.FixPlan
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.github.ForkFileChange
import net.aikit.ossmaintainer.github.GitHubAppTokenProvider
import net.aikit.ossmaintainer.github.GitHubRestForkPrPort
import net.aikit.ossmaintainer.github.GitHubStateBranchStore
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.OutboundGate
import net.aikit.ossmaintainer.guard.WriteGuard
import net.aikit.ossmaintainer.triage.FixBranchExecutionRequest
import net.aikit.ossmaintainer.triage.FixBranchExecutionResult
import net.aikit.ossmaintainer.triage.FixBranchExecutor
import net.aikit.ossmaintainer.triage.FixVerificationEvidence
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant

/**
 * CLI runner for `--execute-fix=<request.json>` (CP3, Issue #33).
 *
 * The request file carries a [FixPlan], its test-first evidence, and the patch produced by a verification run.
 * This runner does not write patches or run tests itself. Dry-run unless `--enable-fork-pr` /
 * `OSM_ENABLE_FORK_PR=true` is set.
 */
object FixBranchCli {
    private val mapper: JsonMapper = JsonMapper.builder().build()

    fun run(requestPath: Path, enableForkPr: Boolean, maxRequestsPerMinute: Int, clock: Clock): FixBranchExecutionResult {
        val settings = OssMaintainerSettings(
            dryRun = !enableForkPr,
            maxRequestsPerMinute = maxRequestsPerMinute,
            // One live attempt makes about 15 calls; wait for a slot instead of stopping between writes.
            rateLimitMaxWait = OssMaintainerSettings.HARD_MAX_RATE_WAIT,
        )
        val killSwitch = KillSwitch(settings)
        killSwitch.check()
        val request = parseRequest(Files.readString(requestPath, StandardCharsets.UTF_8), enableForkPr)
        val gate = OutboundGate.from(settings, killSwitch, clock)
        val writeGuard = WriteGuard(settings, killSwitch)
        val appTokens = GitHubAppTokenProvider.fromEnv(gate = gate, clock = clock)
        val result = FixBranchExecutor(
            settings = settings,
            killSwitch = killSwitch,
            writeGuard = writeGuard,
            forkPort = GitHubRestForkPrPort(
                writeGuard = writeGuard,
                gate = gate,
                readTokenProvider = appTokens?.let { provider -> { provider.tokenForRead() } },
                forkWriteTokenProvider = appTokens?.let { provider -> { target -> provider.tokenForForkPr(target) } },
            ),
            stateStore = GitHubStateBranchStore(
                writeGuard = writeGuard,
                gate = gate,
                readTokenProvider = appTokens?.let { provider -> { provider.tokenForRead() } },
                writeTokenProvider = appTokens?.let { provider -> { target -> provider.tokenForStateBranch(target) } },
            ),
            clock = clock,
        ).execute(request)
        println("${result.status}: ${result.summary}")
        if (result.dryRun) println(result.renderedPrBody)
        return result
    }

    /** Every field is required, so incomplete evidence is rejected instead of defaulting to a passing value. */
    internal fun parseRequest(json: String, enableForkPr: Boolean): FixBranchExecutionRequest {
        val root = mapper.readTree(json)
        val plan = root.container("plan")
        val evidence = root.container("verification")
        return FixBranchExecutionRequest(
            upstreamRepo = RepoRef.parse(root.text("upstreamRepo")),
            issueUpdatedAt = Instant.parse(root.text("issueUpdatedAt")),
            plan = FixPlan(
                issueNumber = plan.int("issueNumber"),
                issueUrl = plan.text("issueUrl"),
                issueTitleExcerpt = plan.text("issueTitleExcerpt"),
                targetRepo = RepoRef.parse(plan.text("targetRepo")),
                proposedBranch = plan.text("proposedBranch"),
                summary = plan.text("summary"),
                suspectedScope = plan.text("suspectedScope"),
                testFirstSteps = plan.container("testFirstSteps").asIterable().map { it.asString("") },
                riskNotes = plan.container("riskNotes").asIterable().map { it.asString("") },
                generatedBy = plan.text("generatedBy"),
                dryRun = !enableForkPr,
            ),
            verification = FixVerificationEvidence(
                reproFailingTestVerified = evidence.bool("reproFailingTestVerified"),
                reproTestCommand = evidence.text("reproTestCommand"),
                reproTestOutput = evidence.text("reproTestOutput"),
                postFixTestsPassed = evidence.bool("postFixTestsPassed"),
                postFixTestCommand = evidence.text("postFixTestCommand"),
                postFixTestOutput = evidence.text("postFixTestOutput"),
                arcadeNewSmells = evidence.int("arcadeNewSmells"),
                arcadeNewCycles = evidence.int("arcadeNewCycles"),
                arcadeDeltaSummary = evidence.text("arcadeDeltaSummary"),
                redteamDoctrineVerdict = evidence.text("redteamDoctrineVerdict"),
            ),
            changes = root.container("changes").asIterable().map { ForkFileChange(it.text("path"), it.text("content")) },
            enableForkPr = enableForkPr,
        )
    }

    private fun JsonNode.field(name: String, typeOk: (JsonNode) -> Boolean): JsonNode {
        val node = path(name)
        require(!node.isMissingNode && typeOk(node)) { "Fix request field '$name' is missing or has the wrong type" }
        return node
    }

    private fun JsonNode.container(name: String): JsonNode = field(name) { it.isObject || it.isArray }
    private fun JsonNode.text(name: String): String = field(name) { it.isString }.asString("")
    private fun JsonNode.int(name: String): Int = field(name) { it.isInt }.asInt()
    private fun JsonNode.bool(name: String): Boolean = field(name) { it.isBoolean }.asBoolean()
}
