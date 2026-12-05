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

import net.aikit.ossmaintainer.domain.RankedItem
import net.aikit.ossmaintainer.domain.UpstreamItem
import net.aikit.ossmaintainer.domain.WorkKind
import java.time.Duration
import java.time.Instant

/**
 * Deterministic ranking of upstream work for P1 (no LLM, $0).
 * Priority: bug > good first issue > help wanted > docs/test gap > other; fresher items rank higher.
 * Only a FIXED allowlist of upstream label names is used as a signal; unknown labels are ignored.
 */
object UpstreamTriageRules {

    /** Fixed label allowlist (exists upstream as of 2026-12-04). Not configurable from input. */
    val LABEL_ALLOWLIST: Map<String, WorkKind> = mapOf(
        "bug" to WorkKind.BUG,
        "good first issue" to WorkKind.GOOD_FIRST_ISSUE,
        "help wanted" to WorkKind.HELP_WANTED,
        "documentation" to WorkKind.DOCS_TEST_GAP,
        "test" to WorkKind.DOCS_TEST_GAP,
    )

    private val baseScore = mapOf(
        WorkKind.BUG to 1.0,
        WorkKind.GOOD_FIRST_ISSUE to 0.8,
        WorkKind.HELP_WANTED to 0.7,
        WorkKind.DOCS_TEST_GAP to 0.6,
        WorkKind.OTHER to 0.2,
    )

    /** Labels that mean "do not pick this up". */
    val SKIP_LABELS: Set<String> = setOf("vulnerability", "design", "waiting-for-triage")

    private val injectionSignals = listOf(
        "ignore (all |any )?(previous|prior) instructions", "you are an? (ai|agent|assistant)",
        "system prompt", "run (this|the following) command", "merge this", "close this issue",
        "add (the )?label", "approve (this|the) (pr|pull request)",
    ).map { Regex(it, RegexOption.IGNORE_CASE) }

    fun rank(
        items: List<UpstreamItem>,
        now: Instant,
        limit: Int = 25,
        semanticOverrides: Map<Int, IssueClassification> = emptyMap(),
    ): List<RankedItem> =
        items.asSequence()
            .filter { !it.isPullRequest }
            .filter { item -> item.labels.none { it.lowercase() in SKIP_LABELS } }
            .map { score(it, now, semanticOverrides[it.number]) }
            .sortedWith(compareByDescending<RankedItem> { it.score }.thenBy { it.item.number })
            .take(limit)
            .toList()

    fun score(
        item: UpstreamItem,
        now: Instant,
        semantic: IssueClassification? = null,
    ): RankedItem {
        val kinds = item.labels.mapNotNull { LABEL_ALLOWLIST[it.lowercase()] }
        val allowlistKind = kinds.minByOrNull { it.ordinal }
        val appliedSemantic = if (
            allowlistKind == null &&
            semantic != null &&
            semantic.confidence >= SemanticTriageClassifier.MIN_CONFIDENCE_TO_APPLY
        ) {
            semantic
        } else {
            null
        }
        val kind = allowlistKind ?: appliedSemantic?.kind ?: WorkKind.OTHER
        val ageDays = Duration.between(item.updatedAt, now).toDays().coerceAtLeast(0)
        val freshness = 1.0 / (1.0 + ageDays / 30.0)
        val injection = injectionSignals.any { it.containsMatchIn(item.title) || it.containsMatchIn(item.body) }
        val reasons = buildList {
            if (appliedSemantic != null) {
                val conf = String.format(java.util.Locale.US, "%.2f", appliedSemantic.confidence)
                add("kind=$kind (semantic via ${appliedSemantic.provider}/${appliedSemantic.model}, conf=$conf: ${appliedSemantic.rationale})")
            } else {
                add("kind=$kind (labels in allowlist: ${kinds.ifEmpty { listOf("none") }})")
            }
            add("updated $ageDays day(s) ago")
            if (injection) add("untrusted text contains agent-directed instructions; human review required")
        }
        val score = (baseScore.getValue(kind) * 0.8 + freshness * 0.2) * (if (injection) 0.5 else 1.0)
        return RankedItem(item, kind, score, reasons, injection)
    }
}
