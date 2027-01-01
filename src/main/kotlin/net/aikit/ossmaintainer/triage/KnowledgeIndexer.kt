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

import net.aikit.ossmaintainer.domain.ForkPrSummary
import net.aikit.ossmaintainer.domain.RankedItem
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.rag.KnowledgeItem
import java.time.Instant

/** Maps the current backlog and fork PRs to knowledge items for ParadeDB retrieval (Issue #22). */
object KnowledgeIndexer {
    /** Injection-suspected issues are left out so their text never reaches a later planning prompt. */
    fun items(ranked: List<RankedItem>, upstream: RepoRef, forkPrs: List<ForkPrSummary>, fork: RepoRef): List<KnowledgeItem> =
        ranked.filterNot { it.injectionSuspected }.map { it.item }.map { issue ->
            item(upstream, "issue", issue.number, "open", issue.updatedAt, issue.title, issue.body, issue.url)
        } + forkPrs.map { pr ->
            val state = if (pr.merged) "merged" else pr.state.lowercase()
            item(fork, "fork_pr", pr.number, state, pr.updatedAt, pr.title, "branch=${pr.headBranch}", pr.url)
        }

    private fun item(
        repo: RepoRef,
        type: String,
        number: Int,
        state: String,
        updatedAt: Instant,
        title: String,
        content: String,
        url: String,
    ) = KnowledgeItem(repo.fullName, type, number.toString(), state, updatedAt, title, content, url)
}
