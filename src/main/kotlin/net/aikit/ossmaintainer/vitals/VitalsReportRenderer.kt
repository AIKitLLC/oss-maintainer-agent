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

import tools.jackson.databind.json.JsonMapper
import java.util.Locale

object VitalsReportRenderer {
    private val mapper: JsonMapper = JsonMapper.builder().build()

    fun toJson(scorecard: VitalsScorecard, ratchet: RatchetVerdict? = null): String {
        val root = linkedMapOf<String, Any?>(
            "schema_version" to scorecard.schemaVersion,
            "run_label" to scorecard.runLabel,
            "commit_sha" to scorecard.commitSha,
            "timestamp" to scorecard.timestamp,
            "composite_score" to scorecard.compositeScore,
            "kv_prefix_cache_hit_rate_pct" to scorecard.kvPrefixCacheHitRatePct,
            "axis_scores" to scorecard.axisScores.map {
                linkedMapOf(
                    "key" to it.key,
                    "label" to it.label,
                    "weight" to it.weight,
                    "score" to it.score,
                    "weighted_contribution" to it.weightedContribution,
                )
            },
            "level_scores" to scorecard.levelScores.map {
                linkedMapOf(
                    "key" to it.key,
                    "label" to it.label,
                    "weight" to it.weight,
                    "score" to it.score,
                    "weighted_contribution" to it.weightedContribution,
                )
            },
            "vitals" to scorecard.vitals.map {
                linkedMapOf(
                    "id" to it.id,
                    "name" to it.name,
                    "level" to it.level.name,
                    "axis" to it.axis.name,
                    "weight" to it.weight,
                    "raw" to it.raw,
                    "score" to it.score,
                    "weighted_contribution" to it.weightedContribution,
                    "source" to it.source,
                )
            },
        )
        if (ratchet != null) {
            root["ratchet"] = linkedMapOf(
                "passed" to ratchet.passed,
                "baseline_composite" to ratchet.baselineComposite,
                "candidate_composite" to ratchet.candidateComposite,
                "delta" to ratchet.delta,
                "violations" to ratchet.violations,
            )
        }
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n"
    }

    fun fromJson(json: String): VitalsScorecard {
        val root = mapper.readTree(json)
        val measurements = linkedMapOf<String, Triple<String, Double, String>>()
        for (node in root.path("vitals")) {
            val id = node.path("id").asString("")
            val raw = node.path("raw").asString("")
            val score = node.path("score").asDouble(0.0)
            val source = node.path("source").asString("")
            if (id.isNotBlank()) {
                measurements[id] = Triple(raw, score, source)
            }
        }
        return VitalsCalculator.buildScorecard(
            runLabel = root.path("run_label").asString("baseline"),
            commitSha = root.path("commit_sha").asString("unknown"),
            timestamp = root.path("timestamp").asString(""),
            measurementsById = measurements,
            kvPrefixCacheHitRatePct = root.path("kv_prefix_cache_hit_rate_pct").asDouble(0.0),
        )
    }

    fun renderIssueBody(
        baseline: VitalsScorecard,
        candidate: VitalsScorecard,
        ratchet: RatchetVerdict,
    ): String = buildString {
        appendLine(VitalsScorecard.TRACKER_MARKER)
        appendLine("## Why")
        appendLine("Every run of `oss-maintainer-agent` (CI, PR simulation, Optimizer, Speed Loop, and 7-Repo Fleet) is measured against a single deterministic **20-Vital Multi-Level Weighted Axis Scorecard** and tracked run-over-run on this living issue.")
        appendLine()
        appendLine("- **Latest Run:** `${candidate.runLabel}` (`${candidate.commitSha.take(12)}`, `${candidate.timestamp}`)")
        appendLine(fmt("- **Composite Weighted Score:** **`%.2f` → `%.2f` (`%+.2f`)**", baseline.compositeScore, candidate.compositeScore, ratchet.delta))
        appendLine(fmt("- **KV-Prefix Cache Hit Rate (40-turn `buildTurnPrompt` sim):** **`%.2f%%`**", candidate.kvPrefixCacheHitRatePct))
        appendLine("- **Monotonic Ratchet Gate:** **${if (ratchet.passed) "PASS" else "BLOCK"}**")
        if (ratchet.violations.isNotEmpty()) {
            appendLine()
            ratchet.violations.forEach { appendLine("- Violation: `$it`") }
        }
        appendLine()
        appendLine("## 4-Level Weighted Summary")
        appendLine("| Level | Weight | Before | After | Delta | Contribution |")
        appendLine("| --- | ---: | ---: | ---: | ---: | ---: |")
        for (after in candidate.levelScores) {
            val before = baseline.levelScores.firstOrNull { it.key == after.key }
            val bScore = before?.score ?: 0.0
            appendLine(fmt("| %s | `%.2f` | `%.2f` | `%.2f` | `%+.2f` | `%.2f` |", after.label, after.weight, bScore, after.score, after.score - bScore, after.weightedContribution))
        }
        appendLine()
        appendLine("## 7-Axis Weighted Summary (`sum = 1.00`)")
        appendLine("| Axis | Weight | Before | After | Delta | Contribution |")
        appendLine("| --- | ---: | ---: | ---: | ---: | ---: |")
        for (after in candidate.axisScores) {
            val before = baseline.axisScores.firstOrNull { it.key == after.key }
            val bScore = before?.score ?: 0.0
            appendLine(fmt("| **%s** | `%.2f` | `%.2f` | `%.2f` | `%+.2f` | `%.2f` |", after.label, after.weight, bScore, after.score, after.score - bScore, after.weightedContribution))
        }
        appendLine()
        appendLine("## 20-Vital Scorecard (Before → After → Delta)")
        appendLine("| ID | Vital Metric | Level | Axis | Weight | Before | After | Delta | Raw Evidence | Source |")
        appendLine("| --- | --- | --- | --- | ---: | ---: | ---: | ---: | --- | --- |")
        for (after in candidate.vitals) {
            val before = baseline.vitalById(after.id)
            val bScore = before?.score ?: 0.0
            appendLine(
                fmt(
                    "| `%s` | %s | %s | %s | `%.2f` | `%.2f` | `%.2f` | `%+.2f` | %s | %s |",
                    after.id,
                    after.name,
                    after.level.name.substringBefore('_'),
                    after.axis.label,
                    after.weight,
                    bScore,
                    after.score,
                    after.score - bScore,
                    after.raw.replace("|", "/"),
                    after.source,
                ),
            )
        }
        appendLine()
        appendLine("_Auto-updated by `scripts/update-vitals-issue.sh` (strictly locked to `AIKitLLC/oss-maintainer-agent`)._")
    }

    fun renderDeltaComment(
        baseline: VitalsScorecard,
        candidate: VitalsScorecard,
        ratchet: RatchetVerdict,
    ): String = buildString {
        appendLine("### Vitals Run Delta — `${candidate.runLabel}` (`${candidate.commitSha.take(12)}`)")
        appendLine(fmt("- **Composite:** `%.2f` → **`%.2f`** (`%+.2f`) · **Ratchet:** `%s`", baseline.compositeScore, candidate.compositeScore, ratchet.delta, if (ratchet.passed) "PASS" else "BLOCK"))
        appendLine(fmt("- **40-Turn KV-Prefix Cache Hit Rate (`V05`):** `%.2f%%`", candidate.kvPrefixCacheHitRatePct))
        val moved = candidate.vitals.mapNotNull { after ->
            val before = baseline.vitalById(after.id)?.score ?: after.score
            val diff = round2(after.score - before)
            if (kotlin.math.abs(diff) >= 0.01) "`${after.id}`: `%.2f -> %.2f` (`%+.2f`)".format(Locale.US, before, after.score, diff) else null
        }
        if (moved.isNotEmpty()) {
            appendLine("- **Changed Vitals:** ${moved.joinToString(", ")}")
        }
        if (ratchet.violations.isNotEmpty()) {
            appendLine("- **Violations:** ${ratchet.violations.joinToString("; ")}")
        }
    }

    private fun fmt(pattern: String, vararg args: Any): String = String.format(Locale.US, pattern, *args)
}
