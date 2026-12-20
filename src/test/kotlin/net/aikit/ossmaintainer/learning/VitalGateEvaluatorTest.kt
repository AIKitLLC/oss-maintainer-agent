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

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VitalGateEvaluatorTest {

    @Test
    fun `100 percent passing fork auto arcade and auto fix branches are auto merge eligible`() {
        val arcadeRecord = samplePassingRecord(branch = "auto/arcade-embabel-20261220")
        val arcadeSummary = VitalGateEvaluator.evaluateRecord(arcadeRecord)

        assertTrue(arcadeSummary.allVitalGatesPassed)
        assertTrue(arcadeSummary.blockingExtendedAndCustomPassed)
        assertEquals(12, arcadeSummary.passedGateCount)
        assertEquals(12, arcadeSummary.totalGateCount)
        assertEquals(1.0, arcadeSummary.vitalGatesPassRate)
        assertEquals(9, arcadeSummary.vitalGateCategoriesPassed)
        assertTrue(arcadeSummary.forkAutoMergeEligible)
        assertFalse(arcadeSummary.requiresOwnerApproval)
        assertTrue(arcadeSummary.policyDiscrepancies.isEmpty())

        val fixRecord = samplePassingRecord(branch = "auto/fix-spring-ai-7661")
        val fixSummary = VitalGateEvaluator.evaluateRecord(fixRecord)
        assertTrue(fixSummary.forkAutoMergeEligible)
        assertFalse(fixSummary.requiresOwnerApproval)
    }

    @Test
    fun `single vital gate failure blocks fork auto merge and requires tuannx approval`() {
        val base = samplePassingRecord(branch = "auto/arcade-embabel-20261220")

        val buildFail = base.copy(
            vitalGates = base.vitalGates.copy(
                buildTest = base.vitalGates.buildTest.copy(after = "false", passed = false),
            ),
            allVitalGatesPassed = false,
            forkAutoMergeEligible = false,
        )
        assertBlockedOnFork(VitalGateEvaluator.evaluateRecord(buildFail), LearningConstants.GATE_BUILD_TEST)

        val cycleRegression = base.copy(
            vitalGates = base.vitalGates.copy(
                arcadeL1L2 = base.vitalGates.arcadeL1L2.copy(
                    after = ArcadeL1L2Metrics(l1SpecViolations = 0, l2Cycles = 1, highSmells = 0, balancedArchitectureScore = 0.42),
                    passed = true,
                ),
            ),
            allVitalGatesPassed = false,
            forkAutoMergeEligible = false,
        )
        assertBlockedOnFork(VitalGateEvaluator.evaluateRecord(cycleRegression), LearningConstants.GATE_ARCADE_L1_L2)

        val basRegression = base.copy(
            vitalGates = base.vitalGates.copy(
                arcadeL1L2 = base.vitalGates.arcadeL1L2.copy(
                    after = ArcadeL1L2Metrics(l1SpecViolations = 0, l2Cycles = 0, highSmells = 0, balancedArchitectureScore = 0.39),
                    passed = true,
                ),
            ),
            allVitalGatesPassed = false,
            forkAutoMergeEligible = false,
        )
        assertBlockedOnFork(VitalGateEvaluator.evaluateRecord(basRegression), LearningConstants.GATE_ARCADE_L1_L2)

        val attestWarn = base.copy(
            vitalGates = base.vitalGates.copy(
                arcadeAttest = base.vitalGates.arcadeAttest.copy(
                    after = ArcadeAttestMetrics(verdict = "warn", score = 0.85, decisionRecordPath = "decision-record.json"),
                    passed = false,
                ),
            ),
            allVitalGatesPassed = false,
            forkAutoMergeEligible = false,
        )
        assertBlockedOnFork(VitalGateEvaluator.evaluateRecord(attestWarn), LearningConstants.GATE_ARCADE_ATTEST)

        val redteamSecret = base.copy(
            vitalGates = base.vitalGates.copy(
                redteamDoctrine = base.vitalGates.redteamDoctrine.copy(
                    after = RedteamDoctrineMetrics(unresolvedSymbols = 0, secretsFound = 1, unmappedClaims = 0, newSmells = 0),
                    passed = true,
                ),
            ),
            allVitalGatesPassed = false,
            forkAutoMergeEligible = false,
        )
        assertBlockedOnFork(VitalGateEvaluator.evaluateRecord(redteamSecret), LearningConstants.GATE_REDTEAM_DOCTRINE)

        val defectFail = base.copy(
            vitalGates = base.vitalGates.copy(
                defectInvariants = base.vitalGates.defectInvariants.copy(
                    multiPassNPlus1Guard = SimpleVitalGate("true", "false", "regressed", passed = false),
                ),
            ),
            allVitalGatesPassed = false,
            forkAutoMergeEligible = false,
        )
        assertBlockedOnFork(VitalGateEvaluator.evaluateRecord(defectFail), LearningConstants.GATE_DEFECT_MULTIPASS_GUARD)

        val codegraphFail = base.copy(
            vitalGates = base.vitalGates.copy(
                rulCodegraph = SimpleVitalGate("true", "false", "calls=0", passed = false),
            ),
            allVitalGatesPassed = false,
            forkAutoMergeEligible = false,
        )
        assertBlockedOnFork(VitalGateEvaluator.evaluateRecord(codegraphFail), LearningConstants.GATE_RUL_CODEGRAPH)

        val dogfoodFail = base.copy(
            vitalGates = base.vitalGates.copy(
                dogfoodSelfhost = SimpleVitalGate("true", "false", "failed", passed = false),
            ),
            allVitalGatesPassed = false,
            forkAutoMergeEligible = false,
        )
        assertBlockedOnFork(VitalGateEvaluator.evaluateRecord(dogfoodFail), LearningConstants.GATE_DOGFOOD_SELFHOST)

        val rerunFail = base.copy(
            vitalGates = base.vitalGates.copy(
                selfRebuildRerun = SelfRebuildRerunGate(
                    generationBefore = 1,
                    generationAfter = 2,
                    rebuilt = true,
                    rerunPassed = false,
                    passed = true, // Fail-closed when rerun_passed=false
                ),
            ),
            allVitalGatesPassed = false,
            forkAutoMergeEligible = false,
        )
        assertBlockedOnFork(VitalGateEvaluator.evaluateRecord(rerunFail), LearningConstants.GATE_SELF_REBUILD_RERUN)

        val nonAdvancingGen = base.copy(
            vitalGates = base.vitalGates.copy(
                selfRebuildRerun = SelfRebuildRerunGate(
                    generationBefore = 2,
                    generationAfter = 2,
                    rebuilt = true,
                    rerunPassed = true,
                    passed = true, // Fail-closed when rebuilt=true but generation didn't advance
                ),
            ),
            allVitalGatesPassed = false,
            forkAutoMergeEligible = false,
        )
        assertBlockedOnFork(VitalGateEvaluator.evaluateRecord(nonAdvancingGen), LearningConstants.GATE_SELF_REBUILD_RERUN)
    }

    @Test
    fun `blocking extended and custom gates gate fork auto merge while advisory custom gates do not`() {
        val base = samplePassingRecord(branch = "auto/arcade-cf-agents")

        val extFail = base.copy(
            extendedGates = ExtendedGatesSnapshot(
                publicApiCompat = SimpleVitalGate("true", "false", "breaking", passed = false),
                supplychainHygiene = SimpleVitalGate("true", "true", "0", passed = true),
            ),
            forkAutoMergeEligible = false,
        )
        val extSummary = VitalGateEvaluator.evaluateRecord(extFail)
        assertTrue(extSummary.allVitalGatesPassed)
        assertFalse(extSummary.blockingExtendedAndCustomPassed)
        assertFalse(extSummary.forkAutoMergeEligible)
        assertTrue(extSummary.requiresOwnerApproval)

        val customBlockingFail = base.copy(
            customGates = listOf(
                CustomGateResult(
                    id = "GATE-CUSTOM-CF-HIBERNATION-SYMMETRY",
                    name = "Hibernation symmetry",
                    blocking = true,
                    before = "true",
                    after = "false",
                    delta = "regressed",
                    passed = false,
                ),
            ),
            forkAutoMergeEligible = false,
        )
        val customSummary = VitalGateEvaluator.evaluateRecord(customBlockingFail)
        assertTrue(customSummary.allVitalGatesPassed)
        assertFalse(customSummary.blockingExtendedAndCustomPassed)
        assertFalse(customSummary.forkAutoMergeEligible)

        val advisoryCustomFail = base.copy(
            customGates = listOf(
                CustomGateResult(
                    id = "GATE-CUSTOM-CF-INFO-HINT",
                    name = "Advisory hint",
                    blocking = false,
                    before = "0",
                    after = "1",
                    delta = "+1",
                    passed = false,
                ),
            ),
            forkAutoMergeEligible = true,
        )
        val advisorySummary = VitalGateEvaluator.evaluateRecord(advisoryCustomFail)
        assertTrue(advisorySummary.allVitalGatesPassed)
        assertTrue(advisorySummary.blockingExtendedAndCustomPassed)
        assertTrue(advisorySummary.forkAutoMergeEligible)
        assertFalse(advisorySummary.requiresOwnerApproval)

        val invalidCustomId = base.copy(
            customGates = listOf(
                CustomGateResult(id = "BAD_CUSTOM_ID", blocking = true, passed = true),
            ),
            forkAutoMergeEligible = false,
        )
        assertFalse(VitalGateEvaluator.evaluateRecord(invalidCustomId).forkAutoMergeEligible)
    }

    @Test
    fun `non auto branches and upstream targets always require tuannx approval`() {
        val nonAutoBranches = listOf("main", "sync/upstream-20261220-abc1234", "fix/issue-7661-system-msg", "auto/arcade-")
        for (branch in nonAutoBranches) {
            val decision = VitalGateEvaluator.evaluateMergePolicy(
                target = MergeTarget.FORK,
                branch = branch,
                vitalGatesPassRate = 1.0,
                allVitalGatesPassed = true,
            )
            assertFalse(decision.forkAutoMergeEligible, "Branch '$branch' must not auto-merge")
            assertTrue(decision.requiresOwnerApproval)
            assertEquals("tuannx", decision.owner)
        }

        val upstreamDecision = VitalGateEvaluator.evaluateMergePolicy(
            target = MergeTarget.UPSTREAM,
            branch = "auto/arcade-embabel-20261220",
            vitalGatesPassRate = 1.0,
            allVitalGatesPassed = true,
        )
        assertFalse(upstreamDecision.forkAutoMergeEligible)
        assertTrue(upstreamDecision.requiresOwnerApproval)
        assertEquals("tuannx", upstreamDecision.owner)

        val upstreamRecord = samplePassingRecord(
            branch = "auto/arcade-embabel-20261220",
            forkRepo = "embabel/embabel-agent",
        ).copy(forkAutoMergeEligible = true)
        val upstreamEval = VitalGateEvaluator.evaluateRecord(upstreamRecord)
        assertFalse(upstreamEval.forkAutoMergeEligible)
        assertTrue(upstreamEval.requiresOwnerApproval)
        assertEquals("tuannx", upstreamEval.approvalOwner)
        assertTrue(upstreamEval.policyDiscrepancies.isNotEmpty())
    }

    @Test
    fun `computes arcade before after deltas and M-SYNC-LAG deltas across runs`() {
        val run1 = samplePassingRecord(
            runId = "run-1",
            timestamp = "2026-12-19T10:00:00Z",
            branch = "auto/arcade-1",
            syncLagCommits = 12,
            syncLagHours = 24.5,
        )
        val run2 = samplePassingRecord(
            runId = "run-2",
            timestamp = "2026-12-20T10:00:00Z",
            branch = "auto/arcade-2",
            syncLagCommits = 2,
            syncLagHours = 3.25,
        )
        val summary = VitalGateEvaluator.evaluateMetricsSeries("embabel-agent", listOf(run2, run1))
        assertEquals(2, summary.runCount)
        assertEquals("run-2", summary.latestRunId)
        assertNotNull(summary.syncLag)
        assertEquals(2, summary.syncLag!!.currentCommits)
        assertEquals(-10, summary.syncLag!!.commitsDeltaFromPrevious)
        assertEquals(-21.25, summary.syncLag!!.hoursDeltaFromPrevious!!, 1e-6)
        assertNotNull(summary.arcadeDelta)
        assertEquals(-1, summary.arcadeDelta!!.highSmellsDelta)
        assertEquals(0.0122, summary.arcadeDelta!!.balancedArchitectureScoreDelta, 1e-6)
    }

    @Test
    fun `handles nullable before snapshots cleanly without inventing zero deltas`() {
        val base = samplePassingRecord(branch = "auto/arcade-baseline")
        val baseline = base.copy(
            vitalGates = base.vitalGates.copy(
                arcadeL1L2 = ArcadeL1L2Gate(
                    before = null,
                    after = ArcadeL1L2Metrics(l1SpecViolations = 0, l2Cycles = 0, highSmells = 2, balancedArchitectureScore = 0.41),
                    passed = true,
                ),
                arcadeAttest = ArcadeAttestGate(
                    before = null,
                    after = ArcadeAttestMetrics(verdict = "pass", score = 0.92, decisionRecordPath = "decision-record.json"),
                    passed = true,
                ),
                redteamDoctrine = RedteamDoctrineGate(
                    before = null,
                    after = RedteamDoctrineMetrics(0, 0, 0, 0),
                    passed = true,
                ),
            ),
        )
        val summary = VitalGateEvaluator.evaluateRecord(baseline)
        assertNull(summary.arcadeDelta)
        assertTrue(summary.allVitalGatesPassed)
        val arcadeGate = summary.gates.first { it.gateId == LearningConstants.GATE_ARCADE_L1_L2 }
        assertEquals("n/a", arcadeGate.beforeSummary)
        assertEquals("n/a", arcadeGate.deltaSummary)
    }

    private fun assertBlockedOnFork(summary: ProjectVitalGateSummary, expectedFailedGateId: String) {
        assertFalse(summary.allVitalGatesPassed, "Expected failure on $expectedFailedGateId")
        assertFalse(summary.forkAutoMergeEligible)
        assertTrue(summary.requiresOwnerApproval)
        assertEquals("tuannx", summary.approvalOwner)
        assertTrue(
            summary.gates.first { it.gateId == expectedFailedGateId }.passed.not(),
            "Expected gate $expectedFailedGateId to fail",
        )
    }

    private fun samplePassingRecord(
        runId: String = "run-100",
        timestamp: String = "2026-12-20T12:00:00Z",
        branch: String = "auto/arcade-embabel",
        forkRepo: String = "AIKitLLC/embabel-agent",
        syncLagCommits: Int = 0,
        syncLagHours: Double = 0.0,
    ): MetricsRecord = MetricsRecord(
        schemaVersion = "1.0",
        runId = runId,
        timestamp = timestamp,
        project = "embabel-agent",
        language = "jvm-kotlin",
        mode = "self-rebuild-rerun",
        branch = branch,
        upstreamRepo = "embabel/embabel-agent",
        forkRepo = forkRepo,
        syncLag = SyncLagMetric(
            mSyncLagCommits = syncLagCommits,
            mSyncLagHours = syncLagHours,
            upstreamHeadSha = "1111111111111111111111111111111111111111",
            forkHeadSha = "2222222222222222222222222222222222222222",
        ),
        vitalGates = VitalGatesSnapshot(
            buildTest = SimpleVitalGate("true", "true", "unchanged", passed = true),
            lintFormat = SimpleVitalGate("true", "true", "unchanged", passed = true),
            arcadeL1L2 = ArcadeL1L2Gate(
                before = ArcadeL1L2Metrics(l1SpecViolations = 0, l2Cycles = 0, highSmells = 3, balancedArchitectureScore = 0.4100),
                after = ArcadeL1L2Metrics(l1SpecViolations = 0, l2Cycles = 0, highSmells = 2, balancedArchitectureScore = 0.4222),
                passed = true,
            ),
            arcadeAttest = ArcadeAttestGate(
                before = ArcadeAttestMetrics(verdict = "pass", score = 0.90, decisionRecordPath = "decision-record.json"),
                after = ArcadeAttestMetrics(verdict = "pass", score = 0.95, decisionRecordPath = "decision-record.json"),
                passed = true,
            ),
            redteamDoctrine = RedteamDoctrineGate(
                before = RedteamDoctrineMetrics(0, 0, 0, 0),
                after = RedteamDoctrineMetrics(0, 0, 0, 0),
                passed = true,
            ),
            defectInvariants = DefectInvariants(
                persistenceRestoreSymmetry = SimpleVitalGate("true", "true", "0", passed = true),
                multiPassNPlus1Guard = SimpleVitalGate("true", "true", "0", passed = true),
                exceptionContractConsistency = SimpleVitalGate("true", "true", "0", passed = true),
                observabilityTrajectoryCapture = SimpleVitalGate("true", "true", "0", passed = true),
            ),
            rulCodegraph = SimpleVitalGate("true", "true", "calls=4", passed = true),
            dogfoodSelfhost = SimpleVitalGate("true", "true", "ok", passed = true),
            selfRebuildRerun = SelfRebuildRerunGate(
                generationBefore = 1,
                generationAfter = 2,
                rebuilt = true,
                rerunPassed = true,
                passed = true,
            ),
        ),
        allVitalGatesPassed = true,
        forkAutoMergeEligible = true,
        codegraphCalls = 4,
    )
}
