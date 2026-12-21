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
package net.aikit.ossmaintainer.vitals

import kotlin.math.abs
import kotlin.math.roundToLong

enum class VitalLevel(val label: String, val weight: Double) {
    L1_ARCHITECTURE("L1 Architecture & Code Quality", 0.20),
    L2_EXECUTION_LLM("L2 Execution, Delivery & LLM Cache", 0.25),
    L3_CICD_CACHE("L3 CI/CD Stability, Speed & Policy", 0.25),
    L4_SAFETY_LEARNING("L4 Security, Self-Rebuild & Learning", 0.30),
}

enum class WeightedAxis(val label: String, val weight: Double) {
    ARCH("Arch", 0.20),
    GOALS("Goals", 0.15),
    SKY("SKY", 0.10),
    GATES("Gates", 0.15),
    RULES("Rules", 0.10),
    SEC("Sec", 0.15),
    WHY("WHY", 0.15),
}

data class VitalDefinition(
    val id: String,
    val name: String,
    val level: VitalLevel,
    val axis: WeightedAxis,
    val weight: Double,
    val criticalNoRegress: Boolean = false,
)

data class VitalMeasurement(
    val id: String,
    val name: String,
    val level: VitalLevel,
    val axis: WeightedAxis,
    val weight: Double,
    val raw: String,
    val score: Double,
    val source: String,
) {
    val weightedContribution: Double get() = round2(weight * score)
}

data class GroupScore(
    val key: String,
    val label: String,
    val weight: Double,
    val score: Double,
    val weightedContribution: Double,
)

data class VitalsScorecard(
    val schemaVersion: String = SCHEMA_VERSION,
    val runLabel: String,
    val commitSha: String,
    val timestamp: String,
    val vitals: List<VitalMeasurement>,
    val axisScores: List<GroupScore>,
    val levelScores: List<GroupScore>,
    val compositeScore: Double,
    val kvPrefixCacheHitRatePct: Double,
) {
    fun vitalById(id: String): VitalMeasurement? = vitals.firstOrNull { it.id == id }

    companion object {
        const val SCHEMA_VERSION = "1.0"
        const val TRACKER_MARKER = "<!-- osm-vitals-tracker:v1 -->"
    }
}

data class RatchetVerdict(
    val passed: Boolean,
    val baselineComposite: Double,
    val candidateComposite: Double,
    val delta: Double,
    val violations: List<String>,
)

object AgentFrameworkVitals {
    val DEFINITIONS: List<VitalDefinition> = listOf(
        // L1 Architecture & Code Quality (ARCH = 0.20)
        VitalDefinition("V01", "BalancedArchitectureScore", VitalLevel.L1_ARCHITECTURE, WeightedAxis.ARCH, 0.06),
        VitalDefinition("V02", "Acyclic Dependency Ratio", VitalLevel.L1_ARCHITECTURE, WeightedAxis.ARCH, 0.05),
        VitalDefinition("V03", "Smell Reduction Rate", VitalLevel.L1_ARCHITECTURE, WeightedAxis.ARCH, 0.05),
        VitalDefinition("V04", "Codegraph MCP Coverage", VitalLevel.L1_ARCHITECTURE, WeightedAxis.ARCH, 0.04),
        // L2 Execution & LLM (GOALS = 0.15, SKY = 0.10)
        VitalDefinition("V05", "LLM Prompt Cache Hit Rate", VitalLevel.L2_EXECUTION_LLM, WeightedAxis.SKY, 0.06),
        VitalDefinition("V06", "Task Completion Rate", VitalLevel.L2_EXECUTION_LLM, WeightedAxis.GOALS, 0.06),
        VitalDefinition("V07", "Turn Efficiency Score", VitalLevel.L2_EXECUTION_LLM, WeightedAxis.GOALS, 0.05),
        VitalDefinition("V08", "Compile First-Pass Rate", VitalLevel.L2_EXECUTION_LLM, WeightedAxis.GOALS, 0.04),
        VitalDefinition("V09", "Primary LLM Hit Rate (deepseek-flash)", VitalLevel.L2_EXECUTION_LLM, WeightedAxis.SKY, 0.04),
        // L3 CI/CD & Cache (GATES = 0.15, RULES = 0.10)
        VitalDefinition("V10", "CI Pass Rate", VitalLevel.L3_CICD_CACHE, WeightedAxis.GATES, 0.06),
        VitalDefinition("V11", "CI Cancel Stability", VitalLevel.L3_CICD_CACHE, WeightedAxis.GATES, 0.04),
        VitalDefinition("V12", "CI Cache Hit Rate", VitalLevel.L3_CICD_CACHE, WeightedAxis.RULES, 0.05),
        VitalDefinition("V13", "CI Speed Index", VitalLevel.L3_CICD_CACHE, WeightedAxis.GATES, 0.05),
        VitalDefinition("V14", "Diff Budget Compliance", VitalLevel.L3_CICD_CACHE, WeightedAxis.RULES, 0.05),
        // L4 Safety & Learning (SEC = 0.15, WHY = 0.15)
        VitalDefinition("V15", "Sync Freshness (M-SYNC-LAG)", VitalLevel.L4_SAFETY_LEARNING, WeightedAxis.WHY, 0.03),
        VitalDefinition("V16", "PR Merge Velocity", VitalLevel.L4_SAFETY_LEARNING, WeightedAxis.WHY, 0.04),
        VitalDefinition("V17", "Redteam Doctrine Pass Rate", VitalLevel.L4_SAFETY_LEARNING, WeightedAxis.SEC, 0.08, criticalNoRegress = true),
        VitalDefinition("V18", "Defect Invariant Coverage", VitalLevel.L4_SAFETY_LEARNING, WeightedAxis.SEC, 0.07, criticalNoRegress = true),
        VitalDefinition("V19", "Self-Rebuild Dogfood Health", VitalLevel.L4_SAFETY_LEARNING, WeightedAxis.WHY, 0.04),
        VitalDefinition("V20", "Cross-Framework Learning Density", VitalLevel.L4_SAFETY_LEARNING, WeightedAxis.WHY, 0.04),
    )

    val DEFINITION_BY_ID: Map<String, VitalDefinition> = DEFINITIONS.associateBy { it.id }
    val CRITICAL_SECURITY_IDS: Set<String> = DEFINITIONS.filter { it.criticalNoRegress }.map { it.id }.toSet()

    init {
        val total = DEFINITIONS.sumOf { it.weight }
        require(abs(total - 1.0) < 1e-6) { "Vital weights must sum to 1.00, got $total" }
        val axisTotal = WeightedAxis.entries.sumOf { it.weight }
        require(abs(axisTotal - 1.0) < 1e-6) { "Axis weights must sum to 1.00, got $axisTotal" }
        val levelTotal = VitalLevel.entries.sumOf { it.weight }
        require(abs(levelTotal - 1.0) < 1e-6) { "Level weights must sum to 1.00, got $levelTotal" }
    }
}

object VitalsCalculator {
    fun buildScorecard(
        runLabel: String,
        commitSha: String,
        timestamp: String,
        measurementsById: Map<String, Triple<String, Double, String>>,
        kvPrefixCacheHitRatePct: Double,
    ): VitalsScorecard {
        val vitals = AgentFrameworkVitals.DEFINITIONS.map { def ->
            val triple = measurementsById[def.id]
                ?: throw IllegalArgumentException("Missing measurement for vital ${def.id}")
            VitalMeasurement(
                id = def.id,
                name = def.name,
                level = def.level,
                axis = def.axis,
                weight = def.weight,
                raw = triple.first,
                score = round2(triple.second.coerceIn(0.0, 100.0)),
                source = triple.third,
            )
        }
        val axisScores = WeightedAxis.entries.map { axis ->
            val members = vitals.filter { it.axis == axis }
            val contrib = members.sumOf { it.weight * it.score }
            val normalized = if (axis.weight > 0.0) contrib / axis.weight else 0.0
            GroupScore(axis.name, axis.label, axis.weight, round2(normalized), round2(contrib))
        }
        val levelScores = VitalLevel.entries.map { level ->
            val members = vitals.filter { it.level == level }
            val contrib = members.sumOf { it.weight * it.score }
            val normalized = if (level.weight > 0.0) contrib / level.weight else 0.0
            GroupScore(level.name, level.label, level.weight, round2(normalized), round2(contrib))
        }
        val composite = round2(vitals.sumOf { it.weight * it.score })
        return VitalsScorecard(
            runLabel = runLabel,
            commitSha = commitSha,
            timestamp = timestamp,
            vitals = vitals,
            axisScores = axisScores,
            levelScores = levelScores,
            compositeScore = composite,
            kvPrefixCacheHitRatePct = round2(kvPrefixCacheHitRatePct.coerceIn(0.0, 100.0)),
        )
    }

    const val DEFAULT_MIN_CACHE_RATE_PCT = 95.0

    /**
     * Monotonic ratchet gate: fails if composite score drops below baseline, if any
     * critical security vital (`V17`, `V18`) regresses, or if `V05`/`V12` fall below
     * [minCacheRatePct] when configured.
     */
    fun evaluateRatchet(
        baseline: VitalsScorecard,
        candidate: VitalsScorecard,
        requireStrictIncrease: Boolean = false,
        minCacheRatePct: Double = 0.0,
    ): RatchetVerdict {
        val violations = mutableListOf<String>()
        val delta = round2(candidate.compositeScore - baseline.compositeScore)
        if (candidate.compositeScore + 1e-6 < baseline.compositeScore) {
            violations += String.format(
                java.util.Locale.US,
                "Composite vital score regressed: %.2f -> %.2f (delta %.2f)",
                baseline.compositeScore,
                candidate.compositeScore,
                delta,
            )
        } else if (requireStrictIncrease && candidate.compositeScore <= baseline.compositeScore + 1e-6) {
            violations += String.format(
                java.util.Locale.US,
                "Strict increase required but composite did not improve: %.2f -> %.2f",
                baseline.compositeScore,
                candidate.compositeScore,
            )
        }
        for (secId in AgentFrameworkVitals.CRITICAL_SECURITY_IDS) {
            val before = baseline.vitalById(secId)?.score ?: 0.0
            val after = candidate.vitalById(secId)?.score ?: 0.0
            if (after + 1e-6 < before) {
                violations += String.format(
                    java.util.Locale.US,
                    "Critical security vital %s regressed: %.2f -> %.2f",
                    secId,
                    before,
                    after,
                )
            }
        }
        if (minCacheRatePct > 0.0) {
            for (cacheId in listOf("V05", "V12")) {
                val actual = candidate.vitalById(cacheId)?.score ?: 0.0
                if (actual + 1e-6 < minCacheRatePct) {
                    violations += String.format(
                        java.util.Locale.US,
                        "Cache vital %s below required floor: %.2f%% < %.2f%%",
                        cacheId,
                        actual,
                        minCacheRatePct,
                    )
                }
            }
        }
        return RatchetVerdict(
            passed = violations.isEmpty(),
            baselineComposite = baseline.compositeScore,
            candidateComposite = candidate.compositeScore,
            delta = delta,
            violations = violations,
        )
    }
}

internal fun round2(value: Double): Double = (value * 100.0).roundToLong() / 100.0
