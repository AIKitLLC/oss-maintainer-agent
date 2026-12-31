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
import net.aikit.ossmaintainer.guard.KillSwitchEngaged
import net.aikit.ossmaintainer.rag.HybridKnowledgeSearchPort
import net.aikit.ossmaintainer.rag.KnowledgeSearchFilter
import net.aikit.ossmaintainer.rulite.RuliteKnowledgeEngine

/**
 * Matches ranked upstream issues against existing open or merged fork PRs so operators
 * and autonomous planners do not duplicate work already in progress or landed on the fork.
 */
object ForkWorkDeduplicator {

    /** Matches distinctive CamelCase symbols (e.g. `ThinkingBlockOrderingInterceptor`, `ParallelToolLoop`). */
    private val CAMEL_SYMBOL = Regex("\\b[A-Z][a-z0-9]+(?:[A-Z][a-z0-9]+)+\\b")

    fun matchForkPrs(
        ranked: List<RankedItem>,
        forkPrs: List<ForkPrSummary>,
        rulite: RuliteKnowledgeEngine? = null,
        docHandle: String? = null,
        hybridSearch: HybridKnowledgeSearchPort? = null,
    ): Map<Int, ForkPrSummary> {
        val activeOrMerged = forkPrs.filter { it.state.equals("open", ignoreCase = true) || it.merged }
        if (activeOrMerged.isEmpty()) return emptyMap()

        val prByDocId = activeOrMerged.associateBy { "pr:${it.number}" }
        val prByExternalId = activeOrMerged.associateBy { it.number.toString() }
        val matches = LinkedHashMap<Int, ForkPrSummary>()
        var hybridMatched = 0
        for (item in ranked) {
            val exact = findMatch(item, activeOrMerged)
            if (exact != null) {
                matches[item.item.number] = exact
                continue
            }
            if (rulite != null && docHandle != null && !item.injectionSuspected) {
                val semantic = findHybridMatch(item, prByDocId, rulite, docHandle)
                if (semantic != null) {
                    matches[item.item.number] = semantic
                    hybridMatched++
                    continue
                }
            }
            if (hybridSearch != null && !item.injectionSuspected) {
                val paradeMatch = findParadeDbMatch(item, prByExternalId, hybridSearch)
                if (paradeMatch != null) {
                    matches[item.item.number] = paradeMatch
                }
            }
        }
        if (rulite != null && hybridMatched > 0) {
            rulite.recordHybridDedupMatches(hybridMatched)
        }
        return matches
    }

    private fun findParadeDbMatch(
        ranked: RankedItem,
        prByExternalId: Map<String, ForkPrSummary>,
        hybridSearch: HybridKnowledgeSearchPort,
    ): ForkPrSummary? {
        val query = ranked.item.title.trim().ifBlank { ranked.item.body.take(240).trim() }
        if (query.isBlank()) return null
        val hits = try {
            hybridSearch.search(
                query = query,
                filter = KnowledgeSearchFilter(itemTypes = listOf("fork_pr")),
                limit = 5,
            )
        } catch (e: KillSwitchEngaged) {
            throw e
        } catch (_: Exception) {
            return null
        }
        return hits.firstOrNull { hit ->
            hit.externalId in prByExternalId && (hit.bm25Score >= 1.0 || hit.rrfScore > 0.0)
        }?.let { prByExternalId[it.externalId] }
    }

    private fun findHybridMatch(
        ranked: RankedItem,
        prByDocId: Map<String, ForkPrSummary>,
        rulite: RuliteKnowledgeEngine,
        docHandle: String,
    ): ForkPrSummary? {
        val query = ranked.item.title.trim().ifBlank { ranked.item.body.take(240).trim() }
        if (query.isBlank()) return null
        val hits = try {
            rulite.searchDocs(
                handle = docHandle,
                query = query,
                k = 5,
                mode = "hybrid",
                kinds = listOf("fork_pr"),
            )
        } catch (e: KillSwitchEngaged) {
            throw e
        } catch (_: Exception) {
            return null
        }
        // Precision firewall: scan top hits and pick the first valid open/merged PR passing
        // F9 inverted-index token match, strong Rul BM25 overlap, and close exact F2 cosine distance.
        return hits.firstOrNull { hit ->
            hit.id in prByDocId && hit.ftsMatched && hit.bm25Score >= 2.0 && hit.vectorDistance <= 0.60
        }?.let { prByDocId[it.id] }
    }

    private fun findMatch(ranked: RankedItem, prs: List<ForkPrSummary>): ForkPrSummary? {
        val number = ranked.item.number
        val numberRegex = Regex("(?:#|\\bissue[-_ ]?|\\bfix[-_ ]?)$number\\b", RegexOption.IGNORE_CASE)
        val byNumber = prs.firstOrNull { pr ->
            numberRegex.containsMatchIn(pr.title) || numberRegex.containsMatchIn(pr.headBranch)
        }
        if (byNumber != null) return byNumber

        val symbols = CAMEL_SYMBOL.findAll(ranked.item.title)
            .map { it.value }
            .filter { it.length >= 12 }
            .toList()
        if (symbols.isEmpty()) return null

        return prs.firstOrNull { pr ->
            val haystack = "${pr.title} ${pr.headBranch}"
            symbols.any { symbol -> haystack.contains(symbol, ignoreCase = true) }
        }
    }
}
