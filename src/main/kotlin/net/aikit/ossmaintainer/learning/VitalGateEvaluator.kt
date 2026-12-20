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
package net.aikit.ossmaintainer.learning

import java.util.Locale

enum class MergeTarget {
    FORK,
    UPSTREAM,
}

data class MergePolicyDecision(
    val target: MergeTarget,
    val branch: String,
    val vitalGatesPassRate: Double,
    val allVitalGatesPassed: Boolean,
    val forkAutoMergeEligible: Boolean,
    val requiresOwnerApproval: Boolean,
    val owner: String,
    val reasons: List<String>,
)

/**
 * Deterministic evaluator for Vital Gate deltas across all 6 Vital Gate categories
 * (including the 4 Defect Invariants), `M-SYNC-LAG`, and fork vs upstream merge policy.
 *
 * Fail-closed rules:
 * - Fork auto-merge is eligible ONLY when target is [MergeTarget.FORK], branch matches
 *   `auto/arcade-*` or `auto/fix-*`, AND 100% of Vital Gates pass (`vitalGatesPassRate == 1.0`).
 * - Upstream actions ALWAYS require explicit owner approval (`owner = "tuannx"`).
 */
object VitalGateEvaluator {
    private const val TOTAL_GATE_CATEGORIES = 9

    fun evaluateMetricsSeries(
        project: String,
        records: List<MetricsRecord>,
        runtimeManifest: RuntimeManifestSummary? = null,
        codegraphReceipt: CodegraphReceiptSummary? = null,
    ): ProjectVitalGateSummary {
        if (records.isEmpty()) {
            return ProjectVitalGateSummary(
                project = project,
                runCount = 0,
                latestRunId = null,
                latestTimestamp = null,
                latestMode = null,
                latestBranch = null,
                syncLag = null,
                arcadeDelta = null,
                gates = emptyList(),
                extendedGates = emptyList(),
                customGates = emptyList(),
                passedGateCount = 0,
                totalGateCount = LearningConstants.ALL_CANONICAL_GATES.size,
                vitalGatesPassRate = 0.0,
                vitalGateCategoriesPassed = 0,
                allVitalGatesPassed = false,
                blockingExtendedAndCustomPassed = false,
                forkAutoMergeEligible = false,
                requiresOwnerApproval = true,
                approvalOwner = LearningConstants.UPSTREAM_OWNER,
                mergePolicyReasons = listOf("No metrics.jsonl records available for $project"),
                policyDiscrepancies = emptyList(),
                runtimeManifest = runtimeManifest,
                codegraphReceipt = codegraphReceipt,
            )
        }
        val ordered = records.sortedWith(compareBy<MetricsRecord>({ it.timestamp }, { it.runId }))
        val latest = ordered.last()
        val previous = if (ordered.size >= 2) ordered[ordered.size - 2] else null
        return evaluateRecord(
            record = latest,
            previous = previous,
            runCount = ordered.size,
            runtimeManifest = runtimeManifest,
            codegraphReceipt = codegraphReceipt,
        )
    }

    fun evaluateRecord(
        record: MetricsRecord,
        previous: MetricsRecord? = null,
        runCount: Int = 1,
        runtimeManifest: RuntimeManifestSummary? = null,
        codegraphReceipt: CodegraphReceiptSummary? = null,
    ): ProjectVitalGateSummary {
        val vg = record.vitalGates
        val arcadeDelta = vg.arcadeL1L2.before?.let { before ->
            ArcadeMetricsDelta(
                l1SpecViolationsDelta = vg.arcadeL1L2.after.l1SpecViolations - before.l1SpecViolations,
                l2CyclesDelta = vg.arcadeL1L2.after.l2Cycles - before.l2Cycles,
                highSmellsDelta = vg.arcadeL1L2.after.highSmells - before.highSmells,
                balancedArchitectureScoreDelta = LearningConstants.round6(
                    vg.arcadeL1L2.after.balancedArchitectureScore - before.balancedArchitectureScore,
                ),
            )
        }

        val gates = listOf(
            evaluateSimpleGate(LearningConstants.GATE_BUILD_TEST, "build_test", vg.buildTest),
            evaluateSimpleGate(LearningConstants.GATE_LINT_FORMAT, "lint_format", vg.lintFormat),
            evaluateArcadeGate(vg.arcadeL1L2, arcadeDelta),
            evaluateArcadeAttestGate(vg.arcadeAttest),
            evaluateRedteamGate(vg.redteamDoctrine),
            evaluateSimpleGate(
                LearningConstants.GATE_DEFECT_PERSISTENCE_SYMMETRY,
                "defect_invariants",
                vg.defectInvariants.persistenceRestoreSymmetry,
            ),
            evaluateSimpleGate(
                LearningConstants.GATE_DEFECT_MULTIPASS_GUARD,
                "defect_invariants",
                vg.defectInvariants.multiPassNPlus1Guard,
            ),
            evaluateSimpleGate(
                LearningConstants.GATE_DEFECT_EXCEPTION_CONTRACT,
                "defect_invariants",
                vg.defectInvariants.exceptionContractConsistency,
            ),
            evaluateSimpleGate(
                LearningConstants.GATE_DEFECT_OBSERVABILITY_TRAJECTORY,
                "defect_invariants",
                vg.defectInvariants.observabilityTrajectoryCapture,
            ),
            evaluateSimpleGate(LearningConstants.GATE_RUL_CODEGRAPH, "rul_codegraph", vg.rulCodegraph),
            evaluateSimpleGate(LearningConstants.GATE_DOGFOOD_SELFHOST, "dogfood_selfhost", vg.dogfoodSelfhost),
            evaluateSelfRebuildGate(vg.selfRebuildRerun),
        )

        val extendedEvals = evaluateExtendedGates(record.extendedGates)
        val customEvals = record.customGates
            .sortedBy { it.id }
            .map { evaluateCustomGate(it) }

        val failingBlockingExtended = extendedEvals.filterNot { it.passed }.map { it.gateId }
        val failingBlockingCustom = record.customGates
            .filter { it.blocking && (!it.passed || !LearningConstants.CUSTOM_GATE_ID_REGEX.matches(it.id)) }
            .map { it.id.ifBlank { "<blank-custom-gate>" } }
            .sorted()
        val failingBlockingExtra = (failingBlockingExtended + failingBlockingCustom).distinct().sorted()
        val blockingExtraPassed = failingBlockingExtra.isEmpty()

        val passedCount = gates.count { it.passed }
        val totalCount = gates.size
        val passRate = LearningConstants.round6(passedCount.toDouble() / totalCount.toDouble())
        val allPassed = passedCount == totalCount && passRate == 1.0

        val categoriesPassed = countPassedCategories(gates)
        val target = resolveMergeTarget(record)
        val policy = evaluateMergePolicy(
            target = target,
            branch = record.branch,
            vitalGatesPassRate = passRate,
            allVitalGatesPassed = allPassed,
            failingGateIds = gates.filterNot { it.passed }.map { it.gateId },
            blockingExtraGatesPassed = blockingExtraPassed,
            failingExtraGateIds = failingBlockingExtra,
        )

        val discrepancies = mutableListOf<String>()
        if (record.allVitalGatesPassed != allPassed) {
            discrepancies += "Recorded all_vital_gates_passed=${record.allVitalGatesPassed} disagrees with evaluated $allPassed"
        }
        if (record.forkAutoMergeEligible != policy.forkAutoMergeEligible) {
            discrepancies += "Recorded fork_auto_merge_eligible=${record.forkAutoMergeEligible} disagrees with evaluated ${policy.forkAutoMergeEligible}"
        }

        val syncLagDelta = SyncLagDelta(
            currentCommits = record.syncLag.mSyncLagCommits,
            currentHours = LearningConstants.round6(record.syncLag.mSyncLagHours),
            commitsDeltaFromPrevious = previous?.let { record.syncLag.mSyncLagCommits - it.syncLag.mSyncLagCommits },
            hoursDeltaFromPrevious = previous?.let {
                LearningConstants.round6(record.syncLag.mSyncLagHours - it.syncLag.mSyncLagHours)
            },
            upstreamHeadSha = record.syncLag.upstreamHeadSha,
            forkHeadSha = record.syncLag.forkHeadSha,
        )

        return ProjectVitalGateSummary(
            project = record.project,
            runCount = runCount,
            latestRunId = record.runId,
            latestTimestamp = record.timestamp,
            latestMode = record.mode,
            latestBranch = record.branch,
            syncLag = syncLagDelta,
            arcadeDelta = arcadeDelta,
            gates = gates,
            extendedGates = extendedEvals,
            customGates = customEvals,
            passedGateCount = passedCount,
            totalGateCount = totalCount,
            vitalGatesPassRate = passRate,
            vitalGateCategoriesPassed = categoriesPassed,
            allVitalGatesPassed = allPassed,
            blockingExtendedAndCustomPassed = blockingExtraPassed,
            forkAutoMergeEligible = policy.forkAutoMergeEligible,
            requiresOwnerApproval = policy.requiresOwnerApproval,
            approvalOwner = policy.owner,
            mergePolicyReasons = policy.reasons,
            policyDiscrepancies = discrepancies.sorted(),
            runtimeManifest = runtimeManifest,
            codegraphReceipt = codegraphReceipt,
        )
    }

    fun evaluateMergePolicy(
        target: MergeTarget,
        branch: String,
        summary: ProjectVitalGateSummary,
    ): MergePolicyDecision = evaluateMergePolicy(
        target = target,
        branch = branch,
        vitalGatesPassRate = summary.vitalGatesPassRate,
        allVitalGatesPassed = summary.allVitalGatesPassed,
        failingGateIds = summary.gates.filterNot { it.passed }.map { it.gateId },
        blockingExtraGatesPassed = summary.blockingExtendedAndCustomPassed,
        failingExtraGateIds = (
            summary.extendedGates.filterNot { it.passed }.map { it.gateId } +
                summary.customGates.filter { it.category == "custom_blocking" && !it.passed }.map { it.gateId }
            ).distinct().sorted(),
    )

    fun evaluateMergePolicy(
        target: MergeTarget,
        branch: String,
        vitalGatesPassRate: Double,
        allVitalGatesPassed: Boolean,
        failingGateIds: List<String> = emptyList(),
        blockingExtraGatesPassed: Boolean = true,
        failingExtraGateIds: List<String> = emptyList(),
    ): MergePolicyDecision {
        val normalizedBranch = branch.trim()
        val normalizedRate = LearningConstants.round6(vitalGatesPassRate.coerceIn(0.0, 1.0))
        val fullyPassed = allVitalGatesPassed && normalizedRate == 1.0 && failingGateIds.isEmpty()
        val extraPassed = blockingExtraGatesPassed && failingExtraGateIds.isEmpty()

        if (target == MergeTarget.UPSTREAM) {
            return MergePolicyDecision(
                target = MergeTarget.UPSTREAM,
                branch = normalizedBranch,
                vitalGatesPassRate = normalizedRate,
                allVitalGatesPassed = fullyPassed,
                forkAutoMergeEligible = false,
                requiresOwnerApproval = true,
                owner = LearningConstants.UPSTREAM_OWNER,
                reasons = listOf(
                    "Upstream target is never eligible for automated merge; explicit approval from ${LearningConstants.UPSTREAM_OWNER} is required",
                ),
            )
        }

        val reasons = mutableListOf<String>()
        if (!LearningConstants.AUTO_MERGE_BRANCH_REGEX.matches(normalizedBranch)) {
            reasons += "Branch '$normalizedBranch' does not match required auto-merge patterns (auto/arcade-* or auto/fix-*)"
        }
        if (!fullyPassed) {
            val detail = if (failingGateIds.isNotEmpty()) {
                " (${failingGateIds.sorted().joinToString(", ")})"
            } else {
                ""
            }
            reasons += "Vital Gates pass rate is ${formatDouble(normalizedRate)} (requires 1.0)$detail"
        }
        if (!extraPassed) {
            val detail = if (failingExtraGateIds.isNotEmpty()) {
                " (${failingExtraGateIds.sorted().joinToString(", ")})"
            } else {
                ""
            }
            reasons += "Blocking extended/custom gate(s) failed$detail"
        }

        val eligible = reasons.isEmpty()
        return MergePolicyDecision(
            target = MergeTarget.FORK,
            branch = normalizedBranch,
            vitalGatesPassRate = normalizedRate,
            allVitalGatesPassed = fullyPassed,
            forkAutoMergeEligible = eligible,
            requiresOwnerApproval = !eligible,
            owner = LearningConstants.UPSTREAM_OWNER,
            reasons = if (eligible) {
                listOf("Fork target with auto-merge branch '$normalizedBranch' and 100% Vital + blocking Custom/Extended Gates pass (1.0)")
            } else {
                reasons.sorted()
            },
        )
    }

    private fun resolveMergeTarget(record: MetricsRecord): MergeTarget {
        val pair = LearningConstants.PAIRS_BY_ID[record.project]
        return if (pair != null && record.forkRepo.equals(pair.upstreamRepo, ignoreCase = true)) {
            MergeTarget.UPSTREAM
        } else if (record.forkRepo.equals(record.upstreamRepo, ignoreCase = true)) {
            MergeTarget.UPSTREAM
        } else {
            MergeTarget.FORK
        }
    }

    private fun evaluateSimpleGate(
        gateId: String,
        category: String,
        gate: SimpleVitalGate,
    ): GateEvaluation {
        val computedDelta = gate.delta.ifBlank { "${gate.before} -> ${gate.after}" }
        val reasons = if (gate.passed) emptyList() else listOf("$gateId reported passed=false")
        return GateEvaluation(
            gateId = gateId,
            category = category,
            beforeSummary = gate.before,
            afterSummary = gate.after,
            deltaSummary = computedDelta,
            passed = gate.passed,
            failureReasons = reasons,
        )
    }

    private fun evaluateArcadeGate(
        gate: ArcadeL1L2Gate,
        delta: ArcadeMetricsDelta?,
    ): GateEvaluation {
        val reasons = mutableListOf<String>()
        if (delta != null) {
            if (delta.l1SpecViolationsDelta > 0) {
                reasons += "L1 spec violations increased (${formatSignedInt(delta.l1SpecViolationsDelta)})"
            }
            if (delta.l2CyclesDelta > 0) {
                reasons += "L2 cycles increased (${formatSignedInt(delta.l2CyclesDelta)})"
            }
            if (delta.highSmellsDelta > 0) {
                reasons += "High smells increased (${formatSignedInt(delta.highSmellsDelta)})"
            }
            if (delta.balancedArchitectureScoreDelta < 0.0) {
                reasons += "BalancedArchitectureScore regressed (${formatSignedDouble(delta.balancedArchitectureScoreDelta)})"
            }
        }
        if (!gate.passed && reasons.isEmpty()) {
            reasons += "${LearningConstants.GATE_ARCADE_L1_L2} reported passed=false"
        }

        val before = gate.before?.let {
            "l1=${it.l1SpecViolations},cycles=${it.l2Cycles},high=${it.highSmells},bas=${formatDouble(it.balancedArchitectureScore)}"
        } ?: "n/a"
        val after = "l1=${gate.after.l1SpecViolations},cycles=${gate.after.l2Cycles},high=${gate.after.highSmells},bas=${formatDouble(gate.after.balancedArchitectureScore)}"
        val deltaSummary = delta?.let {
            "l1=${formatSignedInt(it.l1SpecViolationsDelta)},cycles=${formatSignedInt(it.l2CyclesDelta)},high=${formatSignedInt(it.highSmellsDelta)},bas=${formatSignedDouble(it.balancedArchitectureScoreDelta)}"
        } ?: "n/a"

        return GateEvaluation(
            gateId = LearningConstants.GATE_ARCADE_L1_L2,
            category = "arcade_l1_l2",
            beforeSummary = before,
            afterSummary = after,
            deltaSummary = deltaSummary,
            passed = gate.passed && reasons.isEmpty(),
            failureReasons = reasons.sorted(),
        )
    }

    private fun evaluateArcadeAttestGate(gate: ArcadeAttestGate): GateEvaluation {
        val afterVerdict = gate.after.verdict.lowercase(Locale.ROOT)
        val reasons = mutableListOf<String>()
        if (afterVerdict != "pass") {
            reasons += "ArcadeAttest verdict is '$afterVerdict' (must be 'pass')"
        }
        if (!gate.passed && reasons.isEmpty()) {
            reasons += "${LearningConstants.GATE_ARCADE_ATTEST} reported passed=false"
        }
        val before = gate.before?.let {
            "verdict=${it.verdict.lowercase(Locale.ROOT)},score=${formatDouble(it.score)}"
        } ?: "n/a"
        val deltaSummary = gate.before?.let { b ->
            val scoreDelta = LearningConstants.round6(gate.after.score - b.score)
            "verdict=${b.verdict.lowercase(Locale.ROOT)}->$afterVerdict,score=${formatSignedDouble(scoreDelta)}"
        } ?: "n/a"
        return GateEvaluation(
            gateId = LearningConstants.GATE_ARCADE_ATTEST,
            category = "arcade_attest",
            beforeSummary = before,
            afterSummary = "verdict=$afterVerdict,score=${formatDouble(gate.after.score)}",
            deltaSummary = deltaSummary,
            passed = gate.passed && reasons.isEmpty(),
            failureReasons = reasons.sorted(),
        )
    }

    private fun evaluateRedteamGate(gate: RedteamDoctrineGate): GateEvaluation {
        val a = gate.after
        val b = gate.before
        val reasons = mutableListOf<String>()
        if (a.unresolvedSymbols != 0) reasons += "unresolvedSymbols=${a.unresolvedSymbols} (must be 0)"
        if (a.secretsFound != 0) reasons += "secretsFound=${a.secretsFound} (must be 0)"
        if (a.unmappedClaims != 0) reasons += "unmappedClaims=${a.unmappedClaims} (must be 0)"
        if (a.newSmells != 0) reasons += "newSmells=${a.newSmells} (must be 0)"
        if (!gate.passed && reasons.isEmpty()) {
            reasons += "${LearningConstants.GATE_REDTEAM_DOCTRINE} reported passed=false"
        }

        val before = b?.let {
            "sym=${it.unresolvedSymbols},sec=${it.secretsFound},claims=${it.unmappedClaims},smells=${it.newSmells}"
        } ?: "n/a"
        val after = "sym=${a.unresolvedSymbols},sec=${a.secretsFound},claims=${a.unmappedClaims},smells=${a.newSmells}"
        val delta = b?.let {
            "sym=${formatSignedInt(a.unresolvedSymbols - it.unresolvedSymbols)},sec=${formatSignedInt(a.secretsFound - it.secretsFound)},claims=${formatSignedInt(a.unmappedClaims - it.unmappedClaims)},smells=${formatSignedInt(a.newSmells - it.newSmells)}"
        } ?: "n/a"

        return GateEvaluation(
            gateId = LearningConstants.GATE_REDTEAM_DOCTRINE,
            category = "redteam_doctrine",
            beforeSummary = before,
            afterSummary = after,
            deltaSummary = delta,
            passed = gate.passed && reasons.isEmpty(),
            failureReasons = reasons.sorted(),
        )
    }

    private fun evaluateSelfRebuildGate(gate: SelfRebuildRerunGate): GateEvaluation {
        val reasons = mutableListOf<String>()
        if (!gate.rerunPassed) {
            reasons += "Self-rebuild rerun_passed is false"
        }
        if (gate.rebuilt && gate.generationBefore != null && gate.generationAfter <= gate.generationBefore) {
            reasons += "Self-rebuild reported rebuilt=true but generation did not advance (${gate.generationBefore} -> ${gate.generationAfter})"
        }
        if (!gate.passed && reasons.isEmpty()) {
            reasons += "${LearningConstants.GATE_SELF_REBUILD_RERUN} reported passed=false"
        }
        val before = gate.generationBefore?.let { "gen=$it" } ?: "n/a"
        val after = "gen=${gate.generationAfter},rebuilt=${gate.rebuilt},rerun=${gate.rerunPassed}"
        val delta = gate.generationBefore?.let { "gen=${formatSignedInt(gate.generationAfter - it)}" } ?: "gen=${gate.generationAfter}"
        return GateEvaluation(
            gateId = LearningConstants.GATE_SELF_REBUILD_RERUN,
            category = "self_rebuild_rerun",
            beforeSummary = before,
            afterSummary = after,
            deltaSummary = delta,
            passed = gate.passed && reasons.isEmpty(),
            failureReasons = reasons.sorted(),
        )
    }

    private fun evaluateExtendedGates(extended: ExtendedGatesSnapshot?): List<GateEvaluation> {
        if (extended == null) return emptyList()
        val result = mutableListOf<GateEvaluation>()
        extended.publicApiCompat?.let {
            result += evaluateSimpleGate(LearningConstants.GATE_PUBLIC_API_COMPAT, "extended_blocking", it)
        }
        extended.supplychainHygiene?.let {
            result += evaluateSimpleGate(LearningConstants.GATE_SUPPLYCHAIN_HYGIENE, "extended_blocking", it)
        }
        return result.sortedBy { it.gateId }
    }

    private fun evaluateCustomGate(gate: CustomGateResult): GateEvaluation {
        val reasons = mutableListOf<String>()
        if (!LearningConstants.CUSTOM_GATE_ID_REGEX.matches(gate.id)) {
            reasons += "Custom gate id '${gate.id}' does not match ${LearningConstants.CUSTOM_GATE_ID_REGEX.pattern}"
        }
        if (!gate.passed) {
            reasons += "${gate.id} reported passed=false"
        }
        return GateEvaluation(
            gateId = gate.id,
            category = if (gate.blocking) "custom_blocking" else "custom_advisory",
            beforeSummary = gate.before,
            afterSummary = gate.after,
            deltaSummary = gate.delta.ifBlank { "${gate.before} -> ${gate.after}" },
            passed = gate.passed && LearningConstants.CUSTOM_GATE_ID_REGEX.matches(gate.id),
            failureReasons = reasons.sorted(),
        )
    }

    private fun countPassedCategories(gates: List<GateEvaluation>): Int {
        val byCategory = gates.groupBy { it.category }
        val passed = byCategory.count { (_, group) -> group.all { it.passed } }
        return passed.coerceIn(0, TOTAL_GATE_CATEGORIES)
    }

    private fun formatSignedInt(value: Int): String = if (value >= 0) "+$value" else "$value"

    private fun formatDouble(value: Double): String {
        val rounded = LearningConstants.round6(value)
        return String.format(Locale.ROOT, "%.4f", rounded).trimEnd('0').trimEnd('.').ifEmpty { "0" }
    }

    private fun formatSignedDouble(value: Double): String {
        val rounded = LearningConstants.round6(value)
        val formatted = formatDouble(rounded)
        return if (rounded >= 0.0) "+$formatted" else formatted
    }
}
