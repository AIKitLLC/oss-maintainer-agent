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

import net.aikit.ossmaintainer.domain.FixPlan
import net.aikit.ossmaintainer.domain.ForkHealthSnapshot
import net.aikit.ossmaintainer.domain.ForkPrSummary
import net.aikit.ossmaintainer.domain.SyncLag
import net.aikit.ossmaintainer.domain.TriageRanking
import net.aikit.ossmaintainer.guard.Redactor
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
    }

    fun toCompactDigestComment(
        ranking: TriageRanking,
        forkHealth: ForkHealthSnapshot? = null,
        nextFixPlan: FixPlan? = null,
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
    }

    fun toJson(
        ranking: TriageRanking,
        syncLag: SyncLag? = null,
        forkHealth: ForkHealthSnapshot? = null,
        coveredByForkPr: Map<Int, ForkPrSummary> = emptyMap(),
        nextFixPlan: FixPlan? = null,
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
        )
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload)
    }

    private fun escapeCell(text: String): String =
        text.replace("|", "\\|").replace("\n", " ").replace("\r", " ")
}
