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

import net.aikit.ossmaintainer.domain.FixPlan
import net.aikit.ossmaintainer.domain.ForkHealthSnapshot
import net.aikit.ossmaintainer.domain.RecentRunEntry
import net.aikit.ossmaintainer.domain.RollingOpsSummary
import net.aikit.ossmaintainer.domain.RunTelemetry
import net.aikit.ossmaintainer.domain.SyncLag
import net.aikit.ossmaintainer.domain.TriageRanking
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import kotlin.math.ceil

/**
 * Computes rolling 30-day `M-OPS-EFFICIENCY` & GCP Always Free budget guardrails directly from
 * `triage-state/history/runs.jsonl`, plus semantic snapshot fingerprinting to avoid redundant
 * `history/latest.json` commits on unchanged steady-state runs.
 */
object RollingOpsAggregator {
    const val DEFAULT_WINDOW_DAYS = 30
    const val DEFAULT_PROJECTED_RUNS_PER_MONTH = 1_440 // 30-minute cadence (48 runs/day * 30)
    const val FREE_TIER_VCPU_SECONDS = 180_000.0
    const val FREE_TIER_GIB_SECONDS = 360_000.0
    const val DEFAULT_CONTAINER_VCPU = 1.0
    const val DEFAULT_CONTAINER_GIB = 0.5
    const val BUDGET_WARNING_THRESHOLD_PERCENT = 80.0

    /** Empirically measured JVM boot + post-telemetry GitHub write overhead (~8.8s on Cloud Run). */
    const val ESTIMATED_CONTAINER_OVERHEAD_SECONDS = 9.0

    private val mapper: JsonMapper = JsonMapper.builder().build()

    private data class HistoricalSample(
        val completedAt: Instant,
        val durationMs: Long,
        val cacheHits: Int,
        val cacheMisses: Int,
        val llmCallsUsed: Int,
        val fixPlanCacheHit: Boolean,
    )

    fun summarize(
        runsJsonl: String?,
        currentRun: RunTelemetry,
        windowDays: Int = DEFAULT_WINDOW_DAYS,
        projectedRunsPerMonth: Int = DEFAULT_PROJECTED_RUNS_PER_MONTH,
    ): RollingOpsSummary {
        require(windowDays > 0) { "windowDays must be positive" }
        require(projectedRunsPerMonth > 0) { "projectedRunsPerMonth must be positive" }

        val cutoff = currentRun.completedAt.minus(Duration.ofDays(windowDays.toLong()))
        val samples = mutableListOf<HistoricalSample>()

        if (!runsJsonl.isNullOrBlank()) {
            for (line in runsJsonl.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val parsed = parseSample(trimmed) ?: continue
                if (!parsed.completedAt.isBefore(cutoff)) {
                    samples += parsed
                }
            }
        }
        samples += HistoricalSample(
            completedAt = currentRun.completedAt,
            durationMs = currentRun.durationMs,
            cacheHits = currentRun.cacheHits,
            cacheMisses = currentRun.cacheMisses,
            llmCallsUsed = currentRun.llmCallsUsed,
            fixPlanCacheHit = currentRun.fixPlanCacheHit,
        )

        val durations = samples.map { it.durationMs }.sorted()
        val p50 = percentile(durations, 0.50)
        val p95 = percentile(durations, 0.95)
        val totalHits = samples.sumOf { it.cacheHits }
        val totalMisses = samples.sumOf { it.cacheMisses }
        val avgHitRate = if (totalHits + totalMisses == 0) {
            0.0
        } else {
            totalHits.toDouble() / (totalHits + totalMisses)
        }
        val totalLlmUsed = samples.sumOf { it.llmCallsUsed }
        val totalLlmSaved = samples.sumOf { it.cacheHits + if (it.fixPlanCacheHit) 1 else 0 }

        // Project monthly Cloud Run compute from rolling median (p50) billed container duration
        // so one-time cold-seed spikes do not distort steady-state projections.
        val billedSecondsPerRun = (p50 / 1000.0) + ESTIMATED_CONTAINER_OVERHEAD_SECONDS
        val projectedVcpu = billedSecondsPerRun * DEFAULT_CONTAINER_VCPU * projectedRunsPerMonth
        val projectedGib = billedSecondsPerRun * DEFAULT_CONTAINER_GIB * projectedRunsPerMonth
        val vcpuPct = (projectedVcpu / FREE_TIER_VCPU_SECONDS) * 100.0
        val gibPct = (projectedGib / FREE_TIER_GIB_SECONDS) * 100.0

        return RollingOpsSummary(
            windowDays = windowDays,
            runCount = samples.size,
            p50DurationMs = p50,
            p95DurationMs = p95,
            avgCacheHitRate = avgHitRate,
            totalLlmCallsUsed = totalLlmUsed,
            totalLlmCallsSaved = totalLlmSaved,
            projectedRunsPerMonth = projectedRunsPerMonth,
            projectedMonthlyVcpuSeconds = projectedVcpu,
            projectedMonthlyGibSeconds = projectedGib,
            freeTierVcpuPercent = vcpuPct,
            freeTierGibPercent = gibPct,
            budgetWarning = vcpuPct >= BUDGET_WARNING_THRESHOLD_PERCENT || gibPct >= BUDGET_WARNING_THRESHOLD_PERCENT,
        )
    }

    /** Computes a deterministic state fingerprint from the current run (ignoring wall-clock timestamps). */
    fun snapshotFingerprint(
        ranking: TriageRanking,
        syncLag: SyncLag?,
        forkHealth: ForkHealthSnapshot?,
        nextFixPlan: FixPlan?,
    ): String {
        val effectiveSync = syncLag ?: forkHealth?.syncLag
        val latestCi = forkHealth?.recentCiRuns?.firstOrNull()
        val openPrs = forkHealth?.pullRequests?.count { it.state.equals("open", ignoreCase = true) } ?: 0
        val mergedPrs = forkHealth?.pullRequests?.count { it.merged } ?: 0
        val top3 = ranking.items.take(3).joinToString(",") { "${it.item.number}:${it.kind.name}" }
        return listOf(
            ranking.repo.fullName,
            effectiveSync?.ahead?.toString() ?: "null",
            effectiveSync?.behind?.toString() ?: "null",
            latestCi?.workflowName ?: "null",
            (latestCi?.conclusion ?: latestCi?.status) ?: "null",
            openPrs.toString(),
            mergedPrs.toString(),
            ranking.items.size.toString(),
            top3,
            nextFixPlan?.issueNumber?.toString() ?: "null",
            nextFixPlan?.generatedBy ?: "null",
        ).joinToString("|")
    }

    /** Extracts the matching state fingerprint from the most recent entry in `history/runs.jsonl`. */
    fun lastSnapshotFingerprint(runsJsonl: String?): String? {
        if (runsJsonl.isNullOrBlank()) return null
        val lastLine = runsJsonl.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.lastOrNull() ?: return null
        return try {
            val node = mapper.readTree(lastLine)
            val top3 = buildList {
                val arr = node.path("topIssues")
                if (arr.isArray) {
                    for (el in arr) {
                        add("${el.path("number").asInt()}:${el.path("kind").asString("")}")
                    }
                }
            }.joinToString(",")
            listOf(
                node.path("repo").asString(""),
                intOrNullString(node.path("syncAhead")),
                intOrNullString(node.path("syncBehind")),
                stringOrNullString(node.path("latestCiWorkflow")),
                stringOrNullString(node.path("latestCiConclusion")),
                node.path("openForkPrs").asInt(0).toString(),
                node.path("mergedForkPrs").asInt(0).toString(),
                node.path("triagedCount").asInt(0).toString(),
                top3,
                intOrNullString(node.path("nextFixIssue")),
                stringOrNullString(node.path("nextFixGenerator")),
            ).joinToString("|")
        } catch (_: Exception) {
            null
        }
    }

    /** Returns newest-first recent run records (current run + trailing entries from `runs.jsonl`). */
    fun recentRuns(
        runsJsonl: String?,
        currentRun: RunTelemetry,
        ranking: TriageRanking,
        syncLag: SyncLag?,
        limit: Int = 10,
    ): List<RecentRunEntry> {
        require(limit > 0) { "limit must be positive" }
        val historical = mutableListOf<RecentRunEntry>()
        if (!runsJsonl.isNullOrBlank()) {
            for (line in runsJsonl.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                parseRecentEntry(trimmed)?.let { historical += it }
            }
        }
        val current = RecentRunEntry(
            completedAt = currentRun.completedAt,
            durationMs = currentRun.durationMs,
            cacheHits = currentRun.cacheHits,
            cacheMisses = currentRun.cacheMisses,
            fixPlanCacheHit = currentRun.fixPlanCacheHit,
            llmCallsUsed = currentRun.llmCallsUsed,
            triagedCount = ranking.items.size,
            syncAhead = syncLag?.ahead,
            syncBehind = syncLag?.behind,
        )
        return (historical + current).takeLast(limit).asReversed()
    }

    private fun parseRecentEntry(line: String): RecentRunEntry? = try {
        val node = mapper.readTree(line)
        val completedAt = Instant.parse(node.path("completedAt").asString(""))
        RecentRunEntry(
            completedAt = completedAt,
            durationMs = node.path("durationMs").asLong(0L).coerceAtLeast(0L),
            cacheHits = node.path("cacheHits").asInt(0).coerceAtLeast(0),
            cacheMisses = node.path("cacheMisses").asInt(0).coerceAtLeast(0),
            fixPlanCacheHit = node.path("fixPlanCacheHit").asBoolean(false),
            llmCallsUsed = node.path("llmCallsUsed").asInt(0).coerceAtLeast(0),
            triagedCount = node.path("triagedCount").asInt(0).coerceAtLeast(0),
            syncAhead = if (node.path("syncAhead").isMissingNode || node.path("syncAhead").isNull) null else node.path("syncAhead").asInt(),
            syncBehind = if (node.path("syncBehind").isMissingNode || node.path("syncBehind").isNull) null else node.path("syncBehind").asInt(),
        )
    } catch (_: Exception) {
        null
    }

    private fun intOrNullString(node: JsonNode): String =
        if (node.isMissingNode || node.isNull) "null" else node.asInt().toString()

    private fun stringOrNullString(node: JsonNode): String =
        if (node.isMissingNode || node.isNull) "null" else node.asString("")

    private fun parseSample(line: String): HistoricalSample? = try {
        val node = mapper.readTree(line)
        val completedAt = Instant.parse(node.path("completedAt").asString(""))
        HistoricalSample(
            completedAt = completedAt,
            durationMs = node.path("durationMs").asLong(0L).coerceAtLeast(0L),
            cacheHits = node.path("cacheHits").asInt(0).coerceAtLeast(0),
            cacheMisses = node.path("cacheMisses").asInt(0).coerceAtLeast(0),
            llmCallsUsed = node.path("llmCallsUsed").asInt(0).coerceAtLeast(0),
            fixPlanCacheHit = node.path("fixPlanCacheHit").asBoolean(false),
        )
    } catch (_: Exception) {
        null
    }

    internal fun percentile(sortedValues: List<Long>, p: Double): Long {
        if (sortedValues.isEmpty()) return 0L
        val idx = (ceil(p * sortedValues.size).toInt() - 1).coerceIn(0, sortedValues.lastIndex)
        return sortedValues[idx]
    }
}
