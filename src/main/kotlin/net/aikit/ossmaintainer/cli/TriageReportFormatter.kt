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

import net.aikit.ossmaintainer.domain.SyncLag
import net.aikit.ossmaintainer.domain.TriageRanking
import net.aikit.ossmaintainer.guard.Redactor
import tools.jackson.databind.json.JsonMapper
import java.util.Locale

/**
 * Formats [SyncLag] and [TriageRanking] into redacted local draft artifacts.
 * Untrusted titles/reasons pass through [Redactor] before being emitted.
 */
object TriageReportFormatter {

    private val mapper: JsonMapper = JsonMapper.builder().build()

    fun toMarkdown(ranking: TriageRanking, syncLag: SyncLag? = null): String = buildString {
        appendLine("# OSS Maintainer Agent — Upstream Triage Draft")
        appendLine()
        appendLine("> **AI-assisted draft** (`dryRun=${ranking.dryRun}`). Local artifact only; nothing was posted to GitHub.")
        appendLine()
        if (syncLag != null) {
            appendLine("## Fork Sync (`M-SYNC-LAG`)")
            appendLine()
            appendLine("- Ahead: `${syncLag.ahead}`")
            appendLine("- Behind: `${syncLag.behind}` (`inSync=${syncLag.inSync}`)")
            appendLine("- Checked at: `${syncLag.checkedAt}`")
            appendLine()
        }
        appendLine("## Ranked Upstream Issues (`M-TRIAGED`: ${ranking.items.size} in `${ranking.repo.fullName}`)")
        appendLine()
        if (ranking.items.isEmpty()) {
            appendLine("_No eligible open issues found._")
            return@buildString
        }
        appendLine("| Rank | Issue | Kind | Score | Flags | Title (redacted excerpt) | Reasons |")
        appendLine("|---:|---|---|---:|---|---|---|")
        ranking.items.forEachIndexed { idx, ranked ->
            val issueLink = "[#${ranked.item.number}](${ranked.item.url})"
            val scoreFmt = String.format(Locale.US, "%.3f", ranked.score)
            val flags = if (ranked.injectionSuspected) "HUMAN REVIEW REQUIRED" else "ok"
            val titleExcerpt = escapeCell(Redactor.excerpt(ranked.item.title, 100))
            val reasons = escapeCell(ranked.reasons.joinToString("; ") { Redactor.excerpt(it, 120) })
            appendLine("| ${idx + 1} | $issueLink | `${ranked.kind}` | $scoreFmt | $flags | $titleExcerpt | $reasons |")
        }
    }

    fun toJson(ranking: TriageRanking, syncLag: SyncLag? = null): String {
        val payload = linkedMapOf<String, Any?>(
            "draftNotice" to "AI-assisted draft (local artifact only; nothing posted to GitHub)",
            "repo" to ranking.repo.fullName,
            "dryRun" to ranking.dryRun,
            "syncLag" to syncLag?.let {
                linkedMapOf(
                    "ahead" to it.ahead,
                    "behind" to it.behind,
                    "inSync" to it.inSync,
                    "checkedAt" to it.checkedAt.toString(),
                )
            },
            "triagedCount" to ranking.items.size,
            "items" to ranking.items.mapIndexed { idx, ranked ->
                linkedMapOf(
                    "rank" to idx + 1,
                    "number" to ranked.item.number,
                    "url" to ranked.item.url,
                    "kind" to ranked.kind.name,
                    "score" to ranked.score,
                    "injectionSuspected" to ranked.injectionSuspected,
                    "titleExcerpt" to Redactor.excerpt(ranked.item.title, 120),
                    "reasons" to ranked.reasons.map { Redactor.excerpt(it, 160) },
                )
            },
        )
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload)
    }

    private fun escapeCell(text: String): String =
        text.replace("|", "\\|").replace("\n", " ").replace("\r", " ")
}
