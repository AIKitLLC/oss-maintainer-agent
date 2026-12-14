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

import net.aikit.ossmaintainer.domain.ArcadeBenchmarkDelta
import net.aikit.ossmaintainer.domain.ArcadeHealthSnapshot
import net.aikit.ossmaintainer.domain.FixPlan
import net.aikit.ossmaintainer.domain.ForkHealthSnapshot
import net.aikit.ossmaintainer.domain.ForkPrSummary
import net.aikit.ossmaintainer.domain.RecentRunEntry
import net.aikit.ossmaintainer.domain.RunTelemetry
import net.aikit.ossmaintainer.domain.SyncLag
import net.aikit.ossmaintainer.domain.TriageRanking
import net.aikit.ossmaintainer.guard.Redactor
import net.aikit.ossmaintainer.triage.ForkPrReviewBatchReport
import tools.jackson.databind.json.JsonMapper
import java.util.Locale

/**
 * Formats [SyncLag], [ForkHealthSnapshot], [TriageRanking], and [FixPlan] into redacted
 * local draft or status-issue artifacts. Untrusted titles/reasons pass through [Redactor].
 */
object TriageReportFormatter {

    private val mapper: JsonMapper = JsonMapper.builder().build()

    fun toMarkdown(
        ranking: TriageRanking,
        syncLag: SyncLag? = null,
        forkHealth: ForkHealthSnapshot? = null,
        coveredByForkPr: Map<Int, ForkPrSummary> = emptyMap(),
        nextFixPlan: FixPlan? = null,
        telemetry: RunTelemetry? = null,
        arcadeHealth: ArcadeHealthSnapshot? = null,
        arcadeDelta: ArcadeBenchmarkDelta? = null,
        upstreamArcade: ArcadeHealthSnapshot? = null,
        recentRuns: List<RecentRunEntry> = emptyList(),
        forkPrReviewReport: ForkPrReviewBatchReport? = null,
    ): String = buildString {
        val effectiveSync = syncLag ?: forkHealth?.syncLag
        appendLine("# OSS Maintainer Agent — Upstream Triage Draft")
        appendLine()
        appendLine("> **AI-assisted draft** (`dryRun=${ranking.dryRun}`). Untrusted GitHub text is redacted and length-capped.")
        appendLine()
        if (effectiveSync != null) {
            appendLine("## Fork Sync (`M-SYNC-LAG`)")
            appendLine()
            appendLine("- Ahead: `${effectiveSync.ahead}`")
            appendLine("- Behind: `${effectiveSync.behind}` (`inSync=${effectiveSync.inSync}`)")
            appendLine("- Checked at: `${effectiveSync.checkedAt}`")
            appendLine()
        }
        if (forkHealth != null) {
            appendLine("## Fork CI (`M-FORK-CI` in `${forkHealth.fork.fullName}`)")
            appendLine()
            if (forkHealth.recentCiRuns.isEmpty()) {
                appendLine("_No recent workflow runs returned._")
            } else {
                appendLine("| Workflow | Status | Conclusion | Created (UTC) | Run |")
                appendLine("|---|---|---|---|---|")
                for (run in forkHealth.recentCiRuns) {
                    val wf = escapeCell(Redactor.excerpt(run.workflowName, 60))
                    val concl = run.conclusion ?: "pending"
                    appendLine("| $wf | `${run.status}` | `$concl` | `${run.createdAt}` | [#${run.id}](${run.url}) |")
                }
            }
            appendLine()

            val openPrs = forkHealth.pullRequests.filter { it.state.equals("open", ignoreCase = true) }
            val mergedPrs = forkHealth.pullRequests.filter { it.merged }
            appendLine("## Fork Pull Requests (`M-FIX-BRANCHES`: ${openPrs.size} open, ${mergedPrs.size} merged in recent ${forkHealth.pullRequests.size})")
            appendLine()
            if (forkHealth.pullRequests.isEmpty()) {
                appendLine("_No pull requests found on fork._")
            } else {
                appendLine("| PR | State | Branch | Updated (UTC) | Title (redacted excerpt) |")
                appendLine("|---:|---|---|---|---|")
                for (pr in forkHealth.pullRequests) {
                    val stateLabel = if (pr.merged) "merged" else pr.state
                    val branch = escapeCell(Redactor.excerpt(pr.headBranch, 50))
                    val title = escapeCell(Redactor.excerpt(pr.title, 90))
                    appendLine("| [#${pr.number}](${pr.url}) | `$stateLabel` | `$branch` | `${pr.updatedAt}` | $title |")
                }
            }
            appendLine()
        }
        appendLine("## Ranked Upstream Issues (`M-TRIAGED`: ${ranking.items.size} in `${ranking.repo.fullName}`)")
        appendLine()
        if (ranking.items.isEmpty()) {
            appendLine("_No eligible open issues found._")
        } else {
            appendLine("| Rank | Issue | Kind | Score | Comments | Status / Flags | Title (redacted excerpt) | Reasons |")
            appendLine("|---:|---|---|---:|---:|---|---|---|")
            ranking.items.forEachIndexed { idx, ranked ->
                val issueLink = "[#${ranked.item.number}](${ranked.item.url})"
                val scoreFmt = String.format(Locale.US, "%.3f", ranked.score)
                val covered = coveredByForkPr[ranked.item.number]
                val flags = when {
                    ranked.injectionSuspected -> "HUMAN REVIEW REQUIRED"
                    covered != null -> {
                        val st = if (covered.merged) "merged" else covered.state
                        "fork PR [#${covered.number}](${covered.url}) (`$st`)"
                    }
                    else -> "ready"
                }
                val titleExcerpt = escapeCell(Redactor.excerpt(ranked.item.title, 100))
                val reasons = escapeCell(ranked.reasons.joinToString("; ") { Redactor.excerpt(it, 120) })
                appendLine("| ${idx + 1} | $issueLink | `${ranked.kind}` | $scoreFmt | ${ranked.item.commentCount} | $flags | $titleExcerpt | $reasons |")
            }
        }
        if (nextFixPlan != null) {
            appendLine()
            appendLine("## Next Autonomous Fix Plan (`FixBranchProposed` — AI-assisted draft, `dryRun=${nextFixPlan.dryRun}`)")
            appendLine()
            appendLine("- **Issue**: [#${nextFixPlan.issueNumber}](${nextFixPlan.issueUrl}) — ${escapeCell(nextFixPlan.issueTitleExcerpt)}")
            appendLine("- **Target fork**: `${nextFixPlan.targetRepo.fullName}` (proposed branch: `${nextFixPlan.proposedBranch}`)")
            appendLine("- **Planned by**: `${nextFixPlan.generatedBy}`")
            appendLine("- **Summary**: ${Redactor.redact(nextFixPlan.summary)}")
            appendLine("- **Suspected scope**: ${Redactor.redact(nextFixPlan.suspectedScope)}")
            appendLine("- **Test-first steps**:")
            nextFixPlan.testFirstSteps.forEachIndexed { i, step ->
                appendLine("  ${i + 1}. ${Redactor.redact(step)}")
            }
            appendLine("- **Risk checks**:")
            nextFixPlan.riskNotes.forEach { risk ->
                appendLine("  - ${Redactor.redact(risk)}")
            }
        }
        if (arcadeHealth != null) {
            appendLine()
            val headingTarget = if (upstreamArcade != null) {
                "`${arcadeHealth.repo.fullName}` vs Upstream `${upstreamArcade.repo.fullName}`"
            } else {
                "`${arcadeHealth.repo.fullName}`"
            }
            appendLine("## Architectural Health Trend (`M-ARCADE-BENCH` — $headingTarget)")
            appendLine()
            val shortSha = arcadeHealth.commitSha.take(9)
            val deltaNote = arcadeDelta?.let { d ->
                val basSign = if (d.balancedScoreDelta >= 0) "+" else ""
                val smellSign = if (d.totalSmellsDelta >= 0) "+" else ""
                " (fork history vs `${d.baselineCommitSha.take(9)}`, `${d.snapshotCount}` snapshots: " +
                    "BAS `$basSign${String.format(Locale.US, "%.4f", d.balancedScoreDelta)}`, L1 smells `$smellSign${d.totalSmellsDelta}`)"
            } ?: ""
            appendLine("- **Fork commit**: `$shortSha` · **Workflow**: [#${arcadeHealth.workflowRunId}](${arcadeHealth.workflowRunUrl}) · **Analyzed (UTC)**: `${arcadeHealth.analyzedAt}`$deltaNote")
            if (upstreamArcade != null) {
                appendLine("- **Upstream baseline**: `${upstreamArcade.repo.fullName}@${upstreamArcade.commitSha.take(9)}` (measured `${upstreamArcade.analyzedAt}` with identical `arcade-agent v0.4.2` + `scripts/arcade_check.py --levels both`)")
            }
            appendLine()
            if (upstreamArcade != null) {
                appendLine("| Metric (ARCADE 2-Level FQN) | Upstream (`${upstreamArcade.commitSha.take(9)}`) | Fork (`$shortSha`) | Delta (Fork vs Upstream) |")
                appendLine("|---|---:|---:|---:|")
                appendLine("| Level-1 BalancedArchitectureScore | `${fmt4(upstreamArcade.balancedArchitectureScore)}` | `${fmt4(arcadeHealth.balancedArchitectureScore)}` | `${fmtSigned4(arcadeHealth.balancedArchitectureScore - upstreamArcade.balancedArchitectureScore)}` |")
                appendLine("| Level-1 PrincipleAlignmentScore | `${fmt4(upstreamArcade.principleAlignmentScore)}` | `${fmt4(arcadeHealth.principleAlignmentScore)}` | `${fmtSigned4(arcadeHealth.principleAlignmentScore - upstreamArcade.principleAlignmentScore)}` |")
                appendLine("| Level-1 DependencyHealth | `${fmt4(upstreamArcade.dependencyHealth)}` | `${fmt4(arcadeHealth.dependencyHealth)}` | `${fmtSigned4(arcadeHealth.dependencyHealth - upstreamArcade.dependencyHealth)}` |")
                appendLine("| Level-1 RCI / TurboMQ | `${fmt4(upstreamArcade.rci)}` / `${fmt4(upstreamArcade.turboMq)}` | `${fmt4(arcadeHealth.rci)}` / `${fmt4(arcadeHealth.turboMq)}` | `${fmtSigned4(arcadeHealth.rci - upstreamArcade.rci)}` / `${fmtSigned4(arcadeHealth.turboMq - upstreamArcade.turboMq)}` |")
                appendLine("| Level-1 Inter-Module Cycles | `${upstreamArcade.cyclicDependencies}` (`${fmt4(upstreamArcade.twoWayPairRatio)}`) | `${arcadeHealth.cyclicDependencies}` (`${fmt4(arcadeHealth.twoWayPairRatio)}`) | `${fmtSignedInt(arcadeHealth.cyclicDependencies - upstreamArcade.cyclicDependencies)}` |")
                val uL1High = upstreamArcade.level1HighSmells?.let { " ($it high)" } ?: ""
                val fL1High = arcadeHealth.level1HighSmells?.let { " ($it high)" } ?: ""
                appendLine("| Level-1 Inter-Module Smells | `${upstreamArcade.totalSmells}`$uL1High | `${arcadeHealth.totalSmells}`$fL1High | `${fmtSignedInt(arcadeHealth.totalSmells - upstreamArcade.totalSmells)}` |")
                if (arcadeHealth.level2TotalSmells != null && upstreamArcade.level2TotalSmells != null) {
                    val uL2High = upstreamArcade.level2HighSmells?.let { " ($it high)" } ?: ""
                    val fL2High = arcadeHealth.level2HighSmells?.let { " ($it high)" } ?: ""
                    val l2Delta = arcadeHealth.level2TotalSmells - upstreamArcade.level2TotalSmells
                    val l2Badge = if (l2Delta < 0) " (better)" else ""
                    appendLine("| **Level-2 Per-Module FQN Smells** | `${upstreamArcade.level2TotalSmells}`$uL2High | **`${arcadeHealth.level2TotalSmells}`**$fL2High | **`${fmtSignedInt(l2Delta)}`**$l2Badge |")
                }
                if (arcadeHealth.level2CyclicDependencies != null && upstreamArcade.level2CyclicDependencies != null) {
                    val cycDelta = arcadeHealth.level2CyclicDependencies - upstreamArcade.level2CyclicDependencies
                    val cycBadge = if (cycDelta < 0) " (better)" else ""
                    appendLine("| **Level-2 Dependency Cycles** | `${upstreamArcade.level2CyclicDependencies}` | **`${arcadeHealth.level2CyclicDependencies}`** | **`${fmtSignedInt(cycDelta)}`**$cycBadge |")
                }
                if (arcadeHealth.level2CleanModules != null && upstreamArcade.level2CleanModules != null) {
                    val cleanDelta = arcadeHealth.level2CleanModules - upstreamArcade.level2CleanModules
                    appendLine("| Level-2 Clean Modules (0 smells) | `${upstreamArcade.level2CleanModules}/${upstreamArcade.components}` | `${arcadeHealth.level2CleanModules}/${arcadeHealth.components}` | `${fmtSignedInt(cleanDelta)}` |")
                }
            } else {
                appendLine("| Metric | Value |")
                appendLine("|---|---:|")
                appendLine("| BalancedArchitectureScore | `${fmt4(arcadeHealth.balancedArchitectureScore)}` |")
                appendLine("| PrincipleAlignmentScore | `${fmt4(arcadeHealth.principleAlignmentScore)}` |")
                appendLine("| DependencyHealth | `${fmt4(arcadeHealth.dependencyHealth)}` |")
                appendLine("| RCI / TurboMQ | `${fmt4(arcadeHealth.rci)}` / `${fmt4(arcadeHealth.turboMq)}` |")
                appendLine("| TwoWayPairRatio (cycles) | `${fmt4(arcadeHealth.twoWayPairRatio)}` (`${arcadeHealth.cyclicDependencies}` cyclic smells) |")
                appendLine("| Components / Entities / Edges | `${arcadeHealth.components}` / `${arcadeHealth.entities}` / `${arcadeHealth.edges}` |")
                val breakdown = arcadeHealth.smellCountsByType.entries.joinToString(", ") { "${escapeCell(it.key)}: ${it.value}" }
                val smellSummary = if (breakdown.isNotBlank()) "`${arcadeHealth.totalSmells}` ($breakdown)" else "`${arcadeHealth.totalSmells}`"
                appendLine("| Level-1 ARCADE Smells | $smellSummary |")
                arcadeHealth.level2TotalSmells?.let { l2 ->
                    val high = arcadeHealth.level2HighSmells?.let { " ($it high)" } ?: ""
                    appendLine("| Level-2 Per-Module FQN Smells | `$l2`$high |")
                }
                arcadeHealth.level2CyclicDependencies?.let { cyc ->
                    appendLine("| Level-2 Dependency Cycles | `$cyc` |")
                }
            }
        }
        if (telemetry != null) {
            appendLine()
            appendLine("## Runtime & Cache Efficiency (`M-OPS-EFFICIENCY`)")
            appendLine()
            val durationSec = String.format(Locale.US, "%.2fs", telemetry.durationMs / 1000.0)
            val hitPct = String.format(Locale.US, "%.1f%%", telemetry.cacheHitRate * 100.0)
            appendLine("- **Completed (UTC)**: `${telemetry.completedAt}`")
            appendLine("- **Run duration**: `$durationSec` (`${telemetry.durationMs} ms`)")
            appendLine("- **Classification cache**: `${telemetry.cacheHits}` hits / `${telemetry.cacheLookups}` lookups (`$hitPct` hit rate; `${telemetry.cacheEntries}` cached entries)")
            appendLine("- **FixPlan cache**: `${if (telemetry.fixPlanCacheHit) "hit (0 LLM calls)" else "miss"}`")
            appendLine("- **LLM calls used**: `${telemetry.llmCallsUsed}` / `${telemetry.maxLlmCallsPerDay}` daily cap")
            appendLine("- **Auth mode**: `${Redactor.excerpt(telemetry.authMode, 40)}`")
            if (!telemetry.installationScope.isNullOrBlank()) {
                val scopeLabel = if (telemetry.installationScope == "selected") {
                    "`selected` (least-privilege)"
                } else {
                    "`${Redactor.excerpt(telemetry.installationScope, 30)}` (recommend tightening installation to `selected` repos: `AIKitLLC/oss-maintainer-agent`, `AIKitLLC/embabel-agent`)"
                }
                appendLine("- **GitHub App installation scope**: $scopeLabel")
            }
            if (!telemetry.stateBranch.isNullOrBlank()) {
                appendLine("- **State branch**: `${Redactor.excerpt(telemetry.stateBranch, 40)}`")
            }
            if (!telemetry.runtimeEmbabelVersion.isNullOrBlank()) {
                appendLine("- **Embabel runtime**: `${Redactor.excerpt(telemetry.runtimeEmbabelVersion, 80)}`")
            }
            telemetry.rulite?.let { r ->
                val summary = if (r.enabled) {
                    val sqlPart = r.sqlVerifiedRuns?.let { ", sqlRuns=`$it`" } ?: ""
                    val graphPart = if (r.codeGraphNodes > 0) ", codegraph=`${r.codeGraphNodes}n/${r.codeGraphEdges}e`" else ""
                    "`active` (docs=`${r.indexedDocs}`$graphPart, queries=`${r.queryCount}` in `${r.totalQueryMs}ms`, hybridDedup=`${r.hybridDedupMatches}`$sqlPart)"
                } else {
                    "`fallback` (${Redactor.excerpt(r.fallbackReason ?: "unavailable", 100)})"
                }
                appendLine("- **rul-sqlite sidecar**: $summary")
            }
            telemetry.rolling30d?.let { r ->
                val p50Sec = String.format(Locale.US, "%.2fs", r.p50DurationMs / 1000.0)
                val p95Sec = String.format(Locale.US, "%.2fs", r.p95DurationMs / 1000.0)
                val avgHit = String.format(Locale.US, "%.1f%%", r.avgCacheHitRate * 100.0)
                val vcpuPct = String.format(Locale.US, "%.1f%%", r.freeTierVcpuPercent)
                val gibPct = String.format(Locale.US, "%.1f%%", r.freeTierGibPercent)
                val statusTag = if (r.budgetWarning) "WARNING (>80% Free Tier)" else "OK"
                appendLine(
                    "- **Rolling ${r.windowDays}d ops & Free Tier budget (`$statusTag`)**: `${r.runCount}` runs, " +
                        "p50 `$p50Sec` / p95 `$p95Sec`, avg cache hit `$avgHit`, LLM calls saved `${r.totalLlmCallsSaved}` (used `${r.totalLlmCallsUsed}`), " +
                        "projected `${r.projectedRunsPerMonth} runs/mo` = `${r.projectedMonthlyVcpuSeconds.toInt()} vCPU-s` (`$vcpuPct` of 180k Free Tier) / " +
                        "`${r.projectedMonthlyGibSeconds.toInt()} GiB-s` (`$gibPct` of 360k Free Tier)",
                )
            }
        }
        if (recentRuns.isNotEmpty()) {
            appendLine()
            appendLine("## Recent Autonomous Runs (last ${recentRuns.size} from `triage-state/history/runs.jsonl`)")
            appendLine()
            appendLine("| Completed (UTC) | In-App Time | Cache Hits | FixPlan | LLM Calls | Triaged | Sync (Ahead / Behind) |")
            appendLine("|---|---:|---:|---|---:|---:|---|")
            for (run in recentRuns) {
                val dur = String.format(Locale.US, "%.2fs", run.durationMs / 1000.0)
                val cacheCell = "${run.cacheHits}/${run.cacheLookups} (${String.format(Locale.US, "%.0f%%", run.cacheHitRate * 100.0)})"
                val fpCell = if (run.fixPlanCacheHit) "`hit`" else "`miss`"
                val syncCell = if (run.syncAhead != null && run.syncBehind != null) {
                    "`+${run.syncAhead}` / `-${run.syncBehind}`"
                } else {
                    "—"
                }
                val tsShort = run.completedAt.toString().replace(Regex("\\.\\d+Z$"), "Z")
                appendLine("| `$tsShort` | `$dur` | `$cacheCell` | $fpCell | `${run.llmCallsUsed}` | `${run.triagedCount}` | $syncCell |")
            }
        }
        if (forkPrReviewReport != null) {
            appendLine()
            appendLine(
                "## Parallel Fork PR Reviewer (`OssMaintainerForkPrReviewer`, prefix=`${forkPrReviewReport.branchPrefix}`, " +
                    "autoMerge=`${forkPrReviewReport.autoMergeEnabled}`)",
            )
            appendLine()
            if (forkPrReviewReport.outcomes.isEmpty()) {
                appendLine("_Scanned ${forkPrReviewReport.scannedOpenPrs} open PR(s) in `${forkPrReviewReport.fork.fullName}`; no eligible `${forkPrReviewReport.branchPrefix}*` PRs awaiting review._")
            } else {
                appendLine("| PR | Branch | Commit | Audit | Action | Summary |")
                appendLine("|---:|---|---|---|---|---|")
                for (o in forkPrReviewReport.outcomes) {
                    val branch = escapeCell(Redactor.excerpt(o.headBranch, 45))
                    val summary = escapeCell(Redactor.excerpt(o.summary, 110))
                    appendLine("| [#${o.prNumber}](${o.url}) | `$branch` | `${o.headSha.take(9)}` | `${o.auditStatus}` | `${o.actionTaken}` | $summary |")
                }
            }
        }
    }

    fun toCompactDigestComment(
        ranking: TriageRanking,
        forkHealth: ForkHealthSnapshot? = null,
        nextFixPlan: FixPlan? = null,
        telemetry: RunTelemetry? = null,
    ): String = buildString {
        val sync = forkHealth?.syncLag
        appendLine("**AI-assisted run digest** (`dryRun=${ranking.dryRun}`)")
        if (sync != null) {
            appendLine("- **M-SYNC-LAG**: ahead `${sync.ahead}`, behind `${sync.behind}` (`checkedAt=${sync.checkedAt}`)")
        }
        if (forkHealth != null) {
            val latestCi = forkHealth.recentCiRuns.firstOrNull()
            val ciSummary = if (latestCi != null) {
                "`${latestCi.workflowName}` = `${latestCi.conclusion ?: latestCi.status}` (${latestCi.createdAt})"
            } else {
                "no runs"
            }
            val openPrCount = forkHealth.pullRequests.count { it.state.equals("open", ignoreCase = true) }
            val mergedPrCount = forkHealth.pullRequests.count { it.merged }
            appendLine("- **M-FORK-CI**: $ciSummary")
            appendLine("- **M-FIX-BRANCHES**: `$openPrCount` open / `$mergedPrCount` merged (recent `${forkHealth.pullRequests.size}`)")
        }
        val top3 = ranking.items.take(3).joinToString(", ") {
            "[#${it.item.number}](${it.item.url}) `${it.kind}` (${String.format(Locale.US, "%.2f", it.score)})"
        }
        appendLine("- **M-TRIAGED**: `${ranking.items.size}` issues — Top: ${top3.ifBlank { "none" }}")
        if (nextFixPlan != null) {
            appendLine("- **Next FixPlan**: [#${nextFixPlan.issueNumber}](${nextFixPlan.issueUrl}) -> `${nextFixPlan.proposedBranch}` (`${nextFixPlan.generatedBy}`)")
        }
        if (telemetry != null) {
            val durationSec = String.format(Locale.US, "%.2fs", telemetry.durationMs / 1000.0)
            val hitPct = String.format(Locale.US, "%.1f%%", telemetry.cacheHitRate * 100.0)
            appendLine("- **M-OPS-EFFICIENCY**: `$durationSec`, cache `${telemetry.cacheHits}/${telemetry.cacheLookups}` (`$hitPct`), LLM `${telemetry.llmCallsUsed}/${telemetry.maxLlmCallsPerDay}`, auth `${Redactor.excerpt(telemetry.authMode, 40)}`")
        }
    }

    fun toJson(
        ranking: TriageRanking,
        syncLag: SyncLag? = null,
        forkHealth: ForkHealthSnapshot? = null,
        coveredByForkPr: Map<Int, ForkPrSummary> = emptyMap(),
        nextFixPlan: FixPlan? = null,
        telemetry: RunTelemetry? = null,
        arcadeHealth: ArcadeHealthSnapshot? = null,
        arcadeDelta: ArcadeBenchmarkDelta? = null,
        upstreamArcade: ArcadeHealthSnapshot? = null,
        recentRuns: List<RecentRunEntry> = emptyList(),
        forkPrReviewReport: ForkPrReviewBatchReport? = null,
    ): String {
        val effectiveSync = syncLag ?: forkHealth?.syncLag
        val payload = linkedMapOf<String, Any?>(
            "draftNotice" to "AI-assisted draft (redacted untrusted GitHub data)",
            "repo" to ranking.repo.fullName,
            "dryRun" to ranking.dryRun,
            "syncLag" to effectiveSync?.let {
                linkedMapOf(
                    "ahead" to it.ahead,
                    "behind" to it.behind,
                    "inSync" to it.inSync,
                    "checkedAt" to it.checkedAt.toString(),
                )
            },
            "forkHealth" to forkHealth?.let { fh ->
                linkedMapOf(
                    "fork" to fh.fork.fullName,
                    "checkedAt" to fh.checkedAt.toString(),
                    "recentCiRuns" to fh.recentCiRuns.map { run ->
                        linkedMapOf(
                            "id" to run.id,
                            "workflowName" to Redactor.excerpt(run.workflowName, 80),
                            "status" to run.status,
                            "conclusion" to run.conclusion,
                            "createdAt" to run.createdAt.toString(),
                            "url" to run.url,
                        )
                    },
                    "pullRequests" to fh.pullRequests.map { pr ->
                        linkedMapOf(
                            "number" to pr.number,
                            "state" to pr.state,
                            "merged" to pr.merged,
                            "headBranch" to Redactor.excerpt(pr.headBranch, 80),
                            "updatedAt" to pr.updatedAt.toString(),
                            "titleExcerpt" to Redactor.excerpt(pr.title, 120),
                            "url" to pr.url,
                        )
                    },
                )
            },
            "triagedCount" to ranking.items.size,
            "items" to ranking.items.mapIndexed { idx, ranked ->
                val covered = coveredByForkPr[ranked.item.number]
                linkedMapOf(
                    "rank" to idx + 1,
                    "number" to ranked.item.number,
                    "url" to ranked.item.url,
                    "kind" to ranked.kind.name,
                    "score" to ranked.score,
                    "commentCount" to ranked.item.commentCount,
                    "injectionSuspected" to ranked.injectionSuspected,
                    "coveredByForkPr" to covered?.number,
                    "titleExcerpt" to Redactor.excerpt(ranked.item.title, 120),
                    "reasons" to ranked.reasons.map { Redactor.excerpt(it, 160) },
                )
            },
            "nextFixPlan" to nextFixPlan?.let { plan ->
                linkedMapOf(
                    "issueNumber" to plan.issueNumber,
                    "issueUrl" to plan.issueUrl,
                    "targetRepo" to plan.targetRepo.fullName,
                    "proposedBranch" to plan.proposedBranch,
                    "summary" to Redactor.redact(plan.summary),
                    "suspectedScope" to Redactor.redact(plan.suspectedScope),
                    "testFirstSteps" to plan.testFirstSteps.map { Redactor.redact(it) },
                    "riskNotes" to plan.riskNotes.map { Redactor.redact(it) },
                    "generatedBy" to plan.generatedBy,
                    "dryRun" to plan.dryRun,
                )
            },
            "telemetry" to telemetry?.let { t ->
                linkedMapOf(
                    "completedAt" to t.completedAt.toString(),
                    "durationMs" to t.durationMs,
                    "cacheHits" to t.cacheHits,
                    "cacheMisses" to t.cacheMisses,
                    "cacheHitRate" to t.cacheHitRate,
                    "cacheEntries" to t.cacheEntries,
                    "llmCallsUsed" to t.llmCallsUsed,
                    "maxLlmCallsPerDay" to t.maxLlmCallsPerDay,
                    "authMode" to Redactor.excerpt(t.authMode, 40),
                    "stateBranch" to t.stateBranch?.let { Redactor.excerpt(it, 40) },
                    "fixPlanCacheHit" to t.fixPlanCacheHit,
                    "installationScope" to t.installationScope?.let { Redactor.excerpt(it, 30) },
                    "runtimeEmbabelVersion" to t.runtimeEmbabelVersion?.let { Redactor.excerpt(it, 80) },
                    "rulite" to t.rulite?.let { rl ->
                        linkedMapOf(
                            "enabled" to rl.enabled,
                            "binaryPath" to rl.binaryPath?.let { Redactor.excerpt(it, 40) },
                            "indexedDocs" to rl.indexedDocs,
                            "codeGraphNodes" to rl.codeGraphNodes,
                            "codeGraphEdges" to rl.codeGraphEdges,
                            "queryCount" to rl.queryCount,
                            "totalQueryMs" to rl.totalQueryMs,
                            "hybridDedupMatches" to rl.hybridDedupMatches,
                            "sqlVerifiedRuns" to rl.sqlVerifiedRuns,
                            "fallbackReason" to rl.fallbackReason?.let { Redactor.excerpt(it, 120) },
                        )
                    },
                    "rolling30d" to t.rolling30d?.let { r ->
                        linkedMapOf(
                            "windowDays" to r.windowDays,
                            "runCount" to r.runCount,
                            "p50DurationMs" to r.p50DurationMs,
                            "p95DurationMs" to r.p95DurationMs,
                            "avgCacheHitRate" to r.avgCacheHitRate,
                            "totalLlmCallsUsed" to r.totalLlmCallsUsed,
                            "totalLlmCallsSaved" to r.totalLlmCallsSaved,
                            "projectedRunsPerMonth" to r.projectedRunsPerMonth,
                            "projectedMonthlyVcpuSeconds" to r.projectedMonthlyVcpuSeconds,
                            "projectedMonthlyGibSeconds" to r.projectedMonthlyGibSeconds,
                            "freeTierVcpuPercent" to r.freeTierVcpuPercent,
                            "freeTierGibPercent" to r.freeTierGibPercent,
                            "budgetWarning" to r.budgetWarning,
                        )
                    },
                )
            },
            "arcadeHealth" to arcadeHealth?.let { a ->
                linkedMapOf(
                    "repo" to a.repo.fullName,
                    "commitSha" to a.commitSha,
                    "workflowRunId" to a.workflowRunId,
                    "workflowRunUrl" to a.workflowRunUrl,
                    "analyzedAt" to a.analyzedAt.toString(),
                    "components" to a.components,
                    "entities" to a.entities,
                    "edges" to a.edges,
                    "balancedArchitectureScore" to a.balancedArchitectureScore,
                    "principleAlignmentScore" to a.principleAlignmentScore,
                    "dependencyHealth" to a.dependencyHealth,
                    "rci" to a.rci,
                    "turboMq" to a.turboMq,
                    "twoWayPairRatio" to a.twoWayPairRatio,
                    "totalSmells" to a.totalSmells,
                    "cyclicDependencies" to a.cyclicDependencies,
                    "smellCountsByType" to a.smellCountsByType,
                    "level1HighSmells" to a.level1HighSmells,
                    "level2TotalSmells" to a.level2TotalSmells,
                    "level2HighSmells" to a.level2HighSmells,
                    "level2CyclicDependencies" to a.level2CyclicDependencies,
                    "level2CleanModules" to a.level2CleanModules,
                    "delta" to arcadeDelta?.let { d ->
                        linkedMapOf(
                            "baselineCommitSha" to d.baselineCommitSha,
                            "snapshotCount" to d.snapshotCount,
                            "balancedScoreDelta" to d.balancedScoreDelta,
                            "principleAlignmentDelta" to d.principleAlignmentDelta,
                            "totalSmellsDelta" to d.totalSmellsDelta,
                            "cyclicDependenciesDelta" to d.cyclicDependenciesDelta,
                        )
                    },
                    "upstreamBaseline" to upstreamArcade?.let { u ->
                        linkedMapOf(
                            "repo" to u.repo.fullName,
                            "commitSha" to u.commitSha,
                            "balancedArchitectureScore" to u.balancedArchitectureScore,
                            "principleAlignmentScore" to u.principleAlignmentScore,
                            "totalSmells" to u.totalSmells,
                            "level2TotalSmells" to u.level2TotalSmells,
                            "level2CyclicDependencies" to u.level2CyclicDependencies,
                            "level2CleanModules" to u.level2CleanModules,
                        )
                    },
                )
            },
            "recentRunsCount" to recentRuns.size,
            "forkPrReview" to forkPrReviewReport?.let { rep ->
                linkedMapOf(
                    "fork" to rep.fork.fullName,
                    "checkedAt" to rep.checkedAt.toString(),
                    "autoMergeEnabled" to rep.autoMergeEnabled,
                    "branchPrefix" to rep.branchPrefix,
                    "scannedOpenPrs" to rep.scannedOpenPrs,
                    "outcomes" to rep.outcomes.map { o ->
                        linkedMapOf(
                            "prNumber" to o.prNumber,
                            "url" to o.url,
                            "headBranch" to Redactor.excerpt(o.headBranch, 80),
                            "headSha" to o.headSha,
                            "auditStatus" to o.auditStatus.name,
                            "actionTaken" to o.actionTaken.name,
                            "branchDeleted" to o.branchDeleted,
                            "summary" to Redactor.excerpt(o.summary, 180),
                        )
                    },
                )
            },
        )
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload)
    }

    private fun fmt4(v: Double): String = String.format(Locale.US, "%.4f", v)

    private fun fmtSigned4(v: Double): String =
        (if (v >= 0.0) "+" else "") + String.format(Locale.US, "%.4f", v)

    private fun fmtSignedInt(v: Int): String = if (v >= 0) "+$v" else "$v"

    /** Formats a compact single-line JSON record for `triage-state/history/runs.jsonl`. */
    fun toHistoryJsonLine(
        ranking: TriageRanking,
        syncLag: SyncLag? = null,
        forkHealth: ForkHealthSnapshot? = null,
        nextFixPlan: FixPlan? = null,
        telemetry: RunTelemetry,
    ): String {
        val effectiveSync = syncLag ?: forkHealth?.syncLag
        val latestCi = forkHealth?.recentCiRuns?.firstOrNull()
        val openPrCount = forkHealth?.pullRequests?.count { it.state.equals("open", ignoreCase = true) } ?: 0
        val mergedPrCount = forkHealth?.pullRequests?.count { it.merged } ?: 0
        val record = linkedMapOf<String, Any?>(
            "completedAt" to telemetry.completedAt.toString(),
            "repo" to ranking.repo.fullName,
            "dryRun" to ranking.dryRun,
            "durationMs" to telemetry.durationMs,
            "cacheHits" to telemetry.cacheHits,
            "cacheMisses" to telemetry.cacheMisses,
            "cacheHitRate" to telemetry.cacheHitRate,
            "cacheEntries" to telemetry.cacheEntries,
            "llmCallsUsed" to telemetry.llmCallsUsed,
            "fixPlanCacheHit" to telemetry.fixPlanCacheHit,
            "authMode" to Redactor.excerpt(telemetry.authMode, 40),
            "syncAhead" to effectiveSync?.ahead,
            "syncBehind" to effectiveSync?.behind,
            "latestCiWorkflow" to latestCi?.let { Redactor.excerpt(it.workflowName, 60) },
            "latestCiConclusion" to (latestCi?.conclusion ?: latestCi?.status),
            "openForkPrs" to openPrCount,
            "mergedForkPrs" to mergedPrCount,
            "triagedCount" to ranking.items.size,
            "topIssues" to ranking.items.take(3).map {
                linkedMapOf(
                    "number" to it.item.number,
                    "kind" to it.kind.name,
                    "score" to it.score,
                )
            },
            "nextFixIssue" to nextFixPlan?.issueNumber,
            "nextFixGenerator" to nextFixPlan?.generatedBy?.let { Redactor.excerpt(it, 60) },
        )
        return mapper.writeValueAsString(record)
    }

    private fun escapeCell(text: String): String =
        text.replace("|", "\\|").replace("\n", " ").replace("\r", " ")
}
